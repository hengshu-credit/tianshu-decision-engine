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

    /**
     * 初始化计费产品所需的协作组件。
     *
     * @param jdbc 在指定数据源上执行SQL的模板
     * @param resolver 发布记录规则字段快照解析器
     * @param revisions 规则修订数据访问接口
     * @param artifacts 决策制品数据访问接口
     */
    public BillingProducts(JdbcTemplate jdbc, @org.springframework.context.annotation.Lazy PublishedRuleFieldSnapshotResolver resolver,
                           RuleRevisionMapper revisions, DecisionArtifactMapper artifacts) {
        this.jdbc = jdbc;
        this.resolver = resolver;
        this.revisions = revisions;
        this.artifacts = artifacts;
    }

    /**
     * 封装计费产品使用的字段定义。
     *
     * @param id 目标记录主键
     * @param refType 与引用主键配套的资源类型
     * @param name 配置名称
     * @param scriptName 规则脚本中的字段名
     */
    public record Field(Long id, String refType, String name, String scriptName) {
        /**
         * 生成区分项目、产品类型和资源的键。
         *
         * @return 区分项目、产品类型和资源的键
         */
        public String key() { return OpenRequestMapper.referenceKey(refType, id); }
    }
    /**
     * 封装计费产品使用的字段列表。
     *
     * @param fields 字段集合
     * @param outputs 字段集合
     */
    public record Fields(List<Field> fields, List<Field> outputs) { }
    /**
     * 计费产品目录中的一项可用资源。字段和输出均来自所选发布内容，供调用授权与计价配置选择。
     *
     * @param id 产品对应的规则或实验主键
     * @param productType 区分规则与实验的产品类型
     * @param projectId 本次使用该产品的项目主键
     * @param code 业务编码
     * @param name 产品展示名称
     * @param fields 可用于计费条件的输入字段
     * @param outputs 可用于判断计费结果的输出字段
     * @param linked 是否通过全局规则的项目关联取得该产品
     * @param openEnabled 该发布版本是否启用开放接口
     */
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

    /**
     * 检查目标产品是否可用于计费。调用入口见 {@code BillingControlController.preview}。
     *
     * @param project 当前项目记录
     * @param type 用于选择处理分支的类型
     * @param id 目标记录主键
     * @return 目标产品是否可用于计费
     */
    public boolean valid(long project, String type, long id) {
        return !jdbc.queryForList("SELECT 1 FROM (" + PRODUCTS
                + ") x WHERE project_id=? AND product_type=? AND id=? LIMIT 1", Integer.class, project, type, id).isEmpty();
    }

    /**
     * 封装计费产品使用的目标。
     *
     * @param project 当前项目记录
     * @param type 用于选择处理分支的类型
     * @param id 目标记录主键
     */
    record Target(long project, String type, long id) {}

    /**
     * 审批时使用实际执行项目和长期凭据范围，不能依赖浏览器中可见的局部目录。
     *
     * @param project 当前项目记录
     * @param auth 调用身份或鉴权配置
     * @param accountDefault 是否账户默认
     * @return 目标列表
     */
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

    /**
     * 建立本次可引用的计费产品目录。
     *
     * @param access 访问
     * @return 产品列表
     */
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

    /**
     * 按发布内容解析计费产品及可用字段。调用入口见 {@code catalog}。
     *
     * @param type 用于选择处理分支的类型，分支判断包括{@code RULE}
     * @param id 目标记录主键
     * @return 字段列表
     */
    public Fields resolve(String type, long id) {
        if ("RULE".equals(type)) return ruleFields(id, null);
        var groups = jdbc.query("""
                SELECT rule_id,version_binding_id,version_mode FROM rule_experiment_group
                WHERE experiment_id=? AND status=1 AND group_type<>'TEST' AND rule_id IS NOT NULL
                """, (rs,n) -> new Long[]{rs.getLong(1),"FIXED".equals(rs.getString(3)) ? rs.getObject(2,Long.class) : null}, id);
        return groupFields(groups);
    }

    /**
     * 读取实验固定版本使用的产品信息。调用入口见 {@code BillingExecution.admitExperiment}。
     *
     * @param id 分流实验主键
     * @param versionId 版本记录主键
     * @return 字段列表
     */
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

    /**
     * 收集实验组关联的规则字段。供 {@code resolve} 使用。
     *
     * @param groups 分组配置集合
     * @return 字段列表
     */
    private Fields groupFields(List<Long[]> groups) {
        List<Field> inputs = null, outputs = null;
        for (Long[] group : groups) {
            Fields f = group[1] == null ? ruleFields(group[0], null) : fields(resolver.resolve(group[0],group[1]));
            inputs = common(inputs, f.fields());
            outputs = common(outputs, f.outputs());
        }
        return inputs == null ? new Fields(List.of(),List.of()) : new Fields(inputs, outputs);
    }

    /**
     * 提取实验组之间共用的字段。供 {@code groupFields} 使用。
     *
     * @param first 优先使用的值
     * @param next 下一个
     * @return 字段列表
     */
    private List<Field> common(List<Field> first, List<Field> next) {
        if (first == null) return next;
        return first.stream().filter(f -> next.stream().anyMatch(n -> n.key().equals(f.key())
                && Objects.equals(n.scriptName(),f.scriptName()))).toList();
    }

    /**
     * 读取生产规则的输入字段。调用入口见 {@code resolve}。
     *
     * @param id 目标记录主键
     * @param revisionId 规则修订主键
     * @return 字段列表
     * @throws IllegalStateException 计费字段缺少对应的发布修订
     */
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

    /**
     * 定位当前用于执行的发布快照。调用入口见 {@code ruleFields}。
     *
     * @param published 选中的规则发布记录
     * @return 字段列表
     */
    public Fields published(RulePublished published) {
        if (published.getRevisionId()!=null || published.getArtifactId()!=null) return fields(resolver.resolve(published));
        return new Fields(legacy("rule_definition_input_field",published.getDefinitionId()),
                legacy("rule_definition_output_field",published.getDefinitionId()));
    }

    /**
     * 读取历史配置保留的字段信息。供 {@code published} 使用。
     *
     * @param table 目标表
     * @param id 目标记录主键
     * @return 字段列表
     */
    private List<Field> legacy(String table, long id) {
        return jdbc.query("SELECT var_id,ref_type,COALESCE(field_label,field_name),script_name FROM "+table
                        +" WHERE definition_id=? AND status=1 AND var_id IS NOT NULL AND ref_type IS NOT NULL AND script_name IS NOT NULL",
                (r,n) -> new Field(r.getLong(1),r.getString(2),r.getString(3),r.getString(4)), id);
    }

    /**
     * 生成计价条件可使用的字段列表。供 {@code published} 使用。
     *
     * @param fields 本次操作涉及的字段集合
     * @return 字段列表
     */
    private Fields fields(RuleFieldAnalyzer.ResolvedFields fields) {
        return new Fields(fields.getInputFields().stream().map(f->new Field(f.getVarId(),f.getRefType(),f.getFieldLabel(),f.getScriptName()))
                .filter(BillingProducts::validField).toList(),
                fields.getOutputFields().stream().map(f->new Field(f.getVarId(),f.getRefType(),f.getFieldLabel(),f.getScriptName()))
                .filter(BillingProducts::validField).toList());
    }

    /**
     * 检查字段是否满足计价要求。供 {@code values} 使用。
     *
     * @param f 字段
     * @return 字段是否满足计价要求
     */
    private static boolean validField(Field f) {
        return f.id()!=null && f.refType()!=null && f.key()!=null && f.scriptName()!=null && !f.scriptName().isBlank();
    }

    /**
     * 校验各版本字段约定的兼容性。调用入口见 {@code BillingBindings.validate}。
     *
     * @param fields 本次操作涉及的字段集合
     * @param plan 本次采用的处理方案
     * @param rules 规则
     */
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

    /**
     * 按字段的稳定标识查找对应配置。供 {@code requireCompatible} 使用。
     *
     * @param fields 字段集合
     * @param key 查找或写入时使用的键
     * @param purpose 用途
     * @throws PlatformException 发布版本缺少
     */
    private static void requireField(List<Field> fields, String key, String purpose) {
        if (key == null || fields.stream().noneMatch(f -> key.equals(f.key())))
            throw new PlatformException(PlatformCode.PRODUCT_UNAUTHORIZED,
                    "发布版本缺少" + purpose + "字段，请核对计价方案和策略的适用范围");
    }

    /**
     * 依据已核实的字段定义读取本次输入。调用入口见 {@code BillingEngine.admitResolved}。
     *
     * @param fields 字段集合
     * @param object 对象
     * @param result 是否读取返回结果中的字段
     * @return 包含{@code RESULT}字段的映射
     */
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
