package com.hengshucredit.rule.server.billing;

import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.model.PlatformException;
import com.hengshucredit.rule.model.entity.RulePublished;
import com.hengshucredit.rule.server.artifact.PublishedRuleFieldSnapshotResolver;
import com.hengshucredit.rule.server.mapper.DecisionArtifactMapper;
import com.hengshucredit.rule.server.mapper.RuleRevisionMapper;
import com.hengshucredit.rule.server.openapi.OpenRequestMapper;
import com.hengshucredit.rule.server.service.RuleFieldAnalyzer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 目录和执行端以同一发布快照解析字段；外部请求中的任意键不能冒充字段 ID。 */
@Component
public class BillingProducts {
    @jakarta.annotation.Resource @org.springframework.context.annotation.Lazy
    private com.hengshucredit.rule.server.service.ResourceVersionService versions;
    private final JdbcTemplate jdbc;
    private final PublishedRuleFieldSnapshotResolver resolver;
    private final RuleRevisionMapper revisions;
    private final DecisionArtifactMapper artifacts;

    public BillingProducts(JdbcTemplate jdbc, @org.springframework.context.annotation.Lazy PublishedRuleFieldSnapshotResolver resolver,
                           RuleRevisionMapper revisions, DecisionArtifactMapper artifacts) {
        this.jdbc = jdbc;
        this.resolver = resolver;
        this.revisions = revisions;
        this.artifacts = artifacts;
    }

    public record Field(Long id, String refType, String name, String scriptName) {
        public String key() { return OpenRequestMapper.referenceKey(refType, id); }
    }
    public record Fields(List<Field> fields, List<Field> outputs) { }
    public record Product(long id, String productType, long projectId, String code, String name,
                          List<Field> fields, List<Field> outputs, boolean linked, boolean openEnabled) { }

    private static final String PRODUCTS = """
        SELECT d.id,'RULE' product_type,COALESCE(d.project_id,0) project_id,CONVERT(p.rule_code USING utf8mb4) COLLATE utf8mb4_bin code,
                CONVERT(d.rule_name USING utf8mb4) COLLATE utf8mb4_bin name,0 linked,p.open_api_config_json open_config
          FROM rule_definition d JOIN rule_published p ON p.definition_id=d.id AND p.status=1
          WHERE (d.scope='GLOBAL' AND COALESCE(d.project_id,0)=0) OR (d.scope='PROJECT' AND d.project_id>0)
        UNION ALL
        SELECT d.id,'RULE',r.project_id,CONVERT(p.rule_code USING utf8mb4) COLLATE utf8mb4_bin,
                 CONVERT(d.rule_name USING utf8mb4) COLLATE utf8mb4_bin,1,p.open_api_config_json
          FROM rule_definition_ref r JOIN rule_definition d ON r.definition_id=d.id AND d.scope='GLOBAL' AND COALESCE(d.project_id,0)=0
          JOIN rule_published p ON p.definition_id=d.id AND p.status=1
        UNION ALL
        SELECT id,'EXPERIMENT',COALESCE(project_id,0),CONVERT(experiment_code USING utf8mb4) COLLATE utf8mb4_bin,
                 CONVERT(experiment_name USING utf8mb4) COLLATE utf8mb4_bin,0,NULL FROM rule_experiment WHERE status=1
        """;

    public boolean valid(long project, String type, long id) {
        return !jdbc.queryForList("SELECT 1 FROM (" + PRODUCTS
                + ") x WHERE project_id=? AND product_type=? AND id=? LIMIT 1", Integer.class, project, type, id).isEmpty();
    }

    record Target(long project, String type, long id) {}

    /** 审批时使用实际执行项目和长期凭据范围，不能依赖浏览器中可见的局部目录。 */
    List<Target> targets(long project, Long auth, boolean accountDefault) {
        var caller = auth == null ? null : ProductAccess.credential(jdbc,auth);
        if (auth != null && caller == null) return List.of();
        List<Target> result = new ArrayList<>();
        jdbc.query("SELECT x.project_id,x.product_type,x.id,x.linked FROM (" + PRODUCTS
                + ") x WHERE (? OR x.project_id=?)", rs -> {
            long owner = rs.getLong(1);
            if (caller == null || caller.covers(owner,rs.getBoolean(4)))
                result.add(new Target(owner,rs.getString(2),rs.getLong(3)));
        }, accountDefault,project);
        return result;
    }

    public List<Product> catalog(BillingAccess access) {
        var index = jdbc.query(PRODUCTS, (r,n) -> new Product(r.getLong(1), r.getString(2), r.getLong(3),
                r.getString(4), r.getString(5), List.of(), List.of(),r.getBoolean(6),ProductAccess.openEnabled(r.getString(7))));
        List<Product> products = new ArrayList<>();
        Map<String, Fields> cache = new LinkedHashMap<>();
        for (var p : index) {
            if (!access.can("billing:view", p.projectId()) ||
                    !access.can("RULE".equals(p.productType()) ? "rule:view" : "experiment:view", p.projectId())) continue;
            var fields = cache.computeIfAbsent(p.productType()+p.id(), k -> resolve(p.productType(), p.id()));
            products.add(new Product(p.id(), p.productType(), p.projectId(), p.code(), p.name(),
                    fields.fields(), fields.outputs(),p.linked(),p.openEnabled()));
        }
        return products;
    }

    public Fields resolve(String type, long id) {
        if ("RULE".equals(type)) return ruleFields(id, null);
        var groups = jdbc.query("""
                SELECT rule_id,version_binding_id,version_mode FROM rule_experiment_group
                WHERE experiment_id=? AND status=1 AND group_type<>'TEST' AND rule_id IS NOT NULL
                """, (rs,n) -> new Long[]{rs.getLong(1),"FIXED".equals(rs.getString(3)) ? rs.getObject(2,Long.class) : null}, id);
        return groupFields(groups);
    }

    public Fields fixedExperiment(long id, Long versionId) {
        var version = versions.configurationVersion("EXPERIMENT", id, versionId);
        var snapshot = com.alibaba.fastjson.JSON.parseObject(version.getSnapshotJson(),
                com.hengshucredit.rule.model.entity.RuleExperiment.class);
        if (snapshot.getGroups() == null) return new Fields(List.of(), List.of());
        return groupFields(snapshot.getGroups().stream()
                .filter(g -> Integer.valueOf(1).equals(g.getStatus()) && !"TEST".equals(g.getGroupType()) && g.getRuleId() != null)
                .map(g -> new Long[]{g.getRuleId(), "FIXED".equals(g.getVersionMode()) ? g.getVersionBindingId() : null})
                .toList());
    }

    private Fields groupFields(List<Long[]> groups) {
        List<Field> inputs = null, outputs = null;
        for (Long[] group : groups) {
            Fields f = group[1] == null ? ruleFields(group[0], null) : fields(resolver.resolve(group[0],group[1]));
            inputs = common(inputs, f.fields());
            outputs = common(outputs, f.outputs());
        }
        return inputs == null ? new Fields(List.of(),List.of()) : new Fields(inputs, outputs);
    }

    private List<Field> common(List<Field> first, List<Field> next) {
        if (first == null) return next;
        return first.stream().filter(f -> next.stream().anyMatch(n -> n.key().equals(f.key())
                && Objects.equals(n.scriptName(),f.scriptName()))).toList();
    }

    public Fields ruleFields(long id, Long revisionId) {
        if (revisionId != null) {
            var revision = revisions.selectById(revisionId);
            if (revision == null || !Objects.equals(revision.getDefinitionId(),id) || revision.getArtifactId()==null)
                throw new IllegalStateException("计费字段缺少对应的发布修订");
            return fields(resolver.resolveRevision(revision, artifacts.selectById(revision.getArtifactId())));
        }
        var rows = jdbc.query("SELECT revision_id,artifact_id,artifact_digest FROM rule_published WHERE definition_id=? AND status=1",
                (r,n) -> {
                    var p = new RulePublished();
                    p.setDefinitionId(id);
                    p.setRevisionId(r.getObject(1,Long.class));
                    p.setArtifactId(r.getObject(2,Long.class));
                    p.setArtifactDigest(r.getString(3));
                    return p;
                },id);
        return rows.isEmpty() ? new Fields(List.of(),List.of()) : published(rows.get(0));
    }

    public Fields published(RulePublished published) {
        if (published.getRevisionId()!=null || published.getArtifactId()!=null) return fields(resolver.resolve(published));
        return new Fields(legacy("rule_definition_input_field",published.getDefinitionId()),
                legacy("rule_definition_output_field",published.getDefinitionId()));
    }

    private List<Field> legacy(String table, long id) {
        return jdbc.query("SELECT var_id,ref_type,COALESCE(field_label,field_name),script_name FROM "+table
                        +" WHERE definition_id=? AND status=1 AND var_id IS NOT NULL AND ref_type IS NOT NULL AND script_name IS NOT NULL",
                (r,n) -> new Field(r.getLong(1),r.getString(2),r.getString(3),r.getString(4)), id);
    }

    private Fields fields(RuleFieldAnalyzer.ResolvedFields fields) {
        return new Fields(fields.getInputFields().stream().map(f->new Field(f.getVarId(),f.getRefType(),f.getFieldLabel(),f.getScriptName()))
                .filter(BillingProducts::validField).toList(),
                fields.getOutputFields().stream().map(f->new Field(f.getVarId(),f.getRefType(),f.getFieldLabel(),f.getScriptName()))
                .filter(BillingProducts::validField).toList());
    }

    private static boolean validField(Field f) {
        return f.id()!=null && f.refType()!=null && f.key()!=null && f.scriptName()!=null && !f.scriptName().isBlank();
    }

    public static void requireCompatible(Fields fields, JSONObject plan, List<JSONObject> rules) {
        for (var rule : rules) {
            if (rule.get("people") != null) requireField(fields.fields(), rule.getString("personKey"), "限额人数");
        }
        if (plan == null) return;
        if ("people".equals(plan.getString("first"))) requireField(fields.fields(), plan.getString("identity"), "折扣人数");
        String hit = plan.getString("hitKey");
        if (hit != null && !hit.isBlank()) requireField(fields.outputs(), hit, "查得标记");
        if ("api".equals(plan.getString("standard"))) requireField(fields.outputs(), plan.getString("apiKey"), "接口计费条件");
    }

    private static void requireField(List<Field> fields, String key, String purpose) {
        if (key == null || fields.stream().noneMatch(f -> key.equals(f.key())))
            throw new PlatformException(PlatformCode.PRODUCT_UNAUTHORIZED,
                    "发布版本缺少" + purpose + "字段，请核对计价方案和策略的适用范围");
    }

    public static Map<String,Object> values(List<Field> fields, Object object, boolean result) {
        Map<String,Object> values = new LinkedHashMap<>();
        if (object instanceof Map<?,?> source) {
            for (var field : fields) if (validField(field) && source.containsKey(field.scriptName()))
                values.put(field.key(), source.get(field.scriptName()));
        } else if (result && object != null && fields.size()==1) values.put(fields.get(0).key(),object);
        if (result && fields.isEmpty() && object!=null) values.put("RESULT",object);
        return values;
    }
}
