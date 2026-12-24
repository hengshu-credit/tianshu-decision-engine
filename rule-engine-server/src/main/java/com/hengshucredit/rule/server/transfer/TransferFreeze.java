package com.hengshucredit.rule.server.transfer;

import com.alibaba.fastjson.JSON;
import com.alibaba.qlexpress4.aparser.QLParser;
import com.alibaba.qlexpress4.aparser.QLParserBaseVisitor;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.core.engine.QLExpressEngineFactory;
import com.hengshucredit.rule.model.entity.GovernedResource;
import com.hengshucredit.rule.model.entity.GovernedResourceVersion;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.governance.ResourceVersionLines;
import com.hengshucredit.rule.server.mapper.GovernedResourceMapper;
import com.hengshucredit.rule.server.mapper.GovernedResourceVersionMapper;
import com.hengshucredit.rule.server.mapper.RuleDataObjectFieldMapper;
import com.hengshucredit.rule.server.mapper.RuleModelOutputFieldMapper;
import com.hengshucredit.rule.server.security.ConsoleResourceAccess;
import com.hengshucredit.rule.server.service.RuleVersionBindingService;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;

import java.util.*;

import static com.hengshucredit.rule.server.transfer.TransferVersionReferences.positive;

/** 单次导出内按实际治理快照去重。别名只能作为包内键，读源库始终使用真实资源 ID。 */
@Service
final class TransferFreeze {
    static final String META = "_transferVersion";
    @Resource private GovernedResourceMapper owners;
    @Resource private com.hengshucredit.rule.server.governance.GovernanceResourceBootstrapService bootstrap;
    @Resource private GovernedResourceVersionMapper versions;
    @Resource private ConsoleResourceAccess access;
    @Resource private RuleVersionBindingService rules;
    @Resource private RuleModelOutputFieldMapper outputs;
    @Resource private RuleDataObjectFieldMapper fields;

    static void strip(Map<String,Object> config) {
        config.remove(META);
        config.remove(TransferEnvironment.META);
        config.remove("_transferSourceGovernedSnapshot");
        config.remove("_transferSourceRuleBinding");
    }

    static void describe(Map<String,Object> config, Map<String,Object> row) {
        if (!(config.get(META) instanceof Map<?,?> meta)) return;
        row.put("sourceVersion",meta.get("businessVersion"));
        row.put("sourceBusinessVersion",meta.get("businessVersion"));
        row.put("sourceSnapshotId",meta.get("snapshotId"));
        row.put("sourceDigest",meta.get("digest"));
        row.put("sourceVersionMode",meta.get("mode"));
        row.put("sourceLatest","LATEST".equals(meta.get("mode")));
    }

    static void validate(TransferBundle bundle) {
        var index = TransferSelection.index(bundle.resources());
        for (var row : bundle.resources()) {
            if (row.key().startsWith("RULE_VERSION:")) continue;
            if (!(row.configuration().get(META) instanceof Map<?,?> meta)
                    || !Set.of("LATEST","FIXED").contains(String.valueOf(meta.get("mode")))
                    || !String.valueOf(meta.get("digest")).matches("[a-f0-9]{64}")
                    || !positive(meta.get("snapshotId")).equals(positive(row.configuration().get("_transferSourceGovernedSnapshot"))))
                throw new IllegalArgumentException("迁移版本清单缺失或无效：" + row.key());
            positive(meta.get("businessVersion"));
            long owner = positive(meta.get("resourceId"));
            if (row.configuration().get("id")!=null && owner!=positive(row.configuration().get("id")))
                throw new IllegalArgumentException("冻结版本不属于源资源：" + row.key());
            for (var ref : TransferVersionReferences.descriptors(row)) {
                if ("LATEST".equals(ref.get("versionSource")) || ref.get("sourceGovernedSnapshotId")==null)
                    throw new IllegalArgumentException("迁移包存在未冻结的版本引用：" + row.key() + ref.get("path"));
                if (ref.containsKey("packedResourceKey") && TransferVersionService.includedVersion(ref,index)==null)
                    throw new IllegalArgumentException("冻结引用缺少随包版本：" + ref.get("path"));
            }
        }
    }

    Graph graph() { return new Graph(); }

    final class Graph {
        private final Map<TransferKey,GovernedResourceVersion> current = new HashMap<>();
        private final Map<TransferKey,TransferKey> ownersByKey = new HashMap<>();
        private final Map<Long,TransferKey> keys = new HashMap<>();
        private final Map<TransferKey,GovernedResourceVersion> pinned = new HashMap<>();
        private final Set<TransferKey> reserved = new HashSet<>();
        private long handle = Long.MAX_VALUE;
        private final Set<String> localOutputs = new HashSet<>();
        private final Set<String> declaredPins = new HashSet<>();

        void markOriginalPins(Object config) {
            declaredPins.clear();
            for (var ref : TransferVersionReferences.scan(config))
                if (!"LATEST".equals(ref.versionSource())) declaredPins.add(ref.path());
        }

        boolean wasFixed(Object path) { return declaredPins.contains(path); }

        void reserve(Collection<TransferKey> initial) { reserved.addAll(initial); }
        TransferKey original(TransferKey key) { return ownersByKey.getOrDefault(key,key); }
        GovernedResourceVersion selected(TransferKey key) { return pinned.get(key); }

        private GovernedResourceVersion latest(TransferKey key) {
            return current.computeIfAbsent(key, k -> {
                access.requireExport(k.type().name(), k.id());
                var row = owners.selectOne(new LambdaQueryWrapper<GovernedResource>()
                        .eq(GovernedResource::getResourceType,k.type().name()).eq(GovernedResource::getResourceId,k.id()));
                if (row==null && k.type()==TransferResourceType.BILLING_CONFIG && bootstrap!=null)
                    row = bootstrap.ensure(k.type().name(),k.id());
                if (row == null || row.getEffectiveVersionId()==null)
                    throw new IllegalArgumentException("依赖没有已发布的生产版本：" + k.value());
                return checked(k,versions.selectById(row.getEffectiveVersionId()));
            });
        }

        private GovernedResourceVersion checked(TransferKey key, GovernedResourceVersion v) {
            if (!ResourceVersionLines.published(v) || !key.type().name().equals(v.getResourceType())
                    || !Objects.equals(key.id(),v.getResourceId()) || v.getDisplayVersion()==null
                    || !Objects.equals(v.getSnapshotDigest(),com.hengshucredit.rule.server.artifact.Sha256Digests.text(v.getSnapshotJson())))
                throw new IllegalArgumentException("缺少可校验的已发布快照：" + key.value());
            return v;
        }

        GovernedResourceVersion resolve(TransferKey key, TransferRootRequest choice, GovernedResourceVersion batch) {
            var v = pinned.get(key);
            if (v != null) return v;
            boolean fixed = choice!=null && "FIXED".equals(choice.versionMode());
            v = checked(key, batch != null ? batch : fixed ? versions.selectById(choice.versionId()) : latest(key));
            if (!fixed) current.put(key,v);
            pinned.put(key,v);
            keys.put(v.getId(),key);
            return v;
        }

        void stamp(TransferKey packed, Map<String,Object> config, boolean fixed) {
            localOutputs.clear();
            // 目标环境按重绑后的设计重编译，旧编译结果中仍含源端 ID，不能作为可执行内容交付。
            if (packed.type()==TransferResourceType.RULE && config.get("content") instanceof Map<?,?> content) {
                content.remove("compiledScript");
                content.remove("compileStatus");
                content.remove("compileMessage");
                content.remove("compileTime");
            }
            if (packed.type()==TransferResourceType.MODEL && config.get("outputFields") instanceof List<?> outputs)
                for (var raw : outputs) if (raw instanceof Map<?,?> field) {
                    if (field.get("id")!=null) localOutputs.add("MODEL_OUTPUT:"+field.get("id"));
                    if (field.get("varId")!=null) localOutputs.add(field.get("refType")+":"+field.get("varId"));
                }
            var v = pinned.get(packed);
            var key = original(packed);
            if (current.containsKey(key) && !Objects.equals(current.get(key).getId(),v.getId())) fixed = true;
            config.put(META,Map.of("resourceId",key.id(),"snapshotId",v.getId(),"businessVersion",v.getDisplayVersion(),
                    "revision",v.getVersionNo(),"mode",fixed ? "FIXED" : "LATEST","digest",v.getSnapshotDigest()));
            config.put("_transferSourceGovernedSnapshot",v.getId());
            if (key.type()==TransferResourceType.RULE)
                config.put("_transferSourceRuleBinding",rules.requireBusinessVersion(key.id(),v.getDisplayVersion()).getId());
        }

        /** 同一上游同时被不同业务版本引用时，各自携带完整的历史设计及其依赖。 */
        void enqueue(Map<String,Object> ref, Deque<TransferKey> queue, boolean include) {
            var owner = TransferKey.parse(TransferVersionService.ownerType(String.valueOf(ref.get("refType")))
                    + ":" + ref.get("ownerId"));
            access.requireExport(owner.type().name(), owner.id());
            GovernedResourceVersion v;
            if ("RULE_BINDING".equals(ref.get("versionSource"))) {
                int number = Math.toIntExact(positive(ref.get("version")));
                v = ResourceVersionLines.heads(versions.selectList(new LambdaQueryWrapper<GovernedResourceVersion>()
                        .eq(GovernedResourceVersion::getResourceType,"RULE").eq(GovernedResourceVersion::getResourceId,owner.id())))
                        .stream().filter(row -> row.getDisplayVersion()==number).findFirst().orElse(null);
            } else {
                if (ref.get("sourceGovernedSnapshotId")==null)
                    throw new IllegalArgumentException("历史引用缺少治理快照，请先绑定业务版本：" + ref.get("path"));
                v = versions.selectById(positive(ref.get("sourceGovernedSnapshotId")));
            }
            checked(owner,v);
            ref.put("sourceGovernedSnapshotId",v.getId());
            ref.put("sourceGovernedDigest",v.getSnapshotDigest());
            if (!include) return;
            var packed = keys.get(v.getId());
            if (packed == null) {
                // 即使历史依赖先于生产版被发现，也要保留原资源键供生产版引用。
                var live = latest(owner);
                packed = owner;
                if (pinned.containsKey(owner) || !live.getId().equals(v.getId())) {
                    do { packed = new TransferKey(owner.type(),handle--); }
                    while (reserved.contains(packed) || pinned.containsKey(packed));
                    ownersByKey.put(packed,owner);
                }
                keys.put(v.getId(),packed);
                pinned.put(packed,v);
                queue.addLast(packed);
            }
            ref.put("packedResourceKey",packed.value());
        }

        private long version(String type, long id) {
            long owner = id;
            if ("MODEL_OUTPUT".equals(type)) {
                var field = outputs.selectById(id);
                if (field==null) throw new IllegalArgumentException("缺少模型输出字段 #" + id);
                owner = field.getModelId();
            } else if ("DATA_OBJECT".equals(type)) {
                var field = fields.selectById(id);
                if (field==null) throw new IllegalArgumentException("缺少数据对象字段 #" + id);
                owner = field.getObjectId();
            }
            var v = latest(new TransferKey(TransferResourceType.valueOf(TransferVersionService.ownerType(type)),owner));
            return "RULE".equals(type) ? rules.requireBusinessVersion(owner,v.getDisplayVersion()).getId() : v.getId();
        }

        private Map<String,Object> operand(String type, long id) {
            var value = new LinkedHashMap<String,Object>();
            value.put("kind","REFERENCE");
            value.put("refType",type);
            value.put("refId",id);
            fix(value,type,id);
            return value;
        }

        private void fix(Map<String,Object> map, String type, long id) {
            map.put("versionMode","FIXED");
            if ("RULE".equals(type)) map.put("versionBindingId",version(type,id));
            else {
                map.put("versionSource","BUSINESS_VERSION");
                map.put("versionId",version(type,id));
            }
        }

        private void source(Map<String,Object> config, String type, Object id) {
            if (id==null || "0".equals(id.toString())) return;
            long ref = positive(id);
            var selected = new ArrayList<>(config.get("sourceVersions") instanceof List<?> list ? list : List.of());
            for (var item : selected)
                if (item instanceof Map<?,?> row && type.equals(row.get("refType")) && id.toString().equals(String.valueOf(row.get("refId")))) return;
            var value = operand(type,ref);
            value.remove("kind");
            List<Object> values = new ArrayList<>(selected);
            values.add(value);
            config.put("sourceVersions",values);
        }

        /** 只转换运行时识别的操作数、来源及脚本位置。字段契约和字面量不作为表达式处理。 */
        @SuppressWarnings("unchecked")
        Object freeze(Object node, String property, String path) {
            if (node instanceof String text && (text.stripLeading().startsWith("{") || text.stripLeading().startsWith("["))) {
                Object doc;
                try { doc = JSON.parse(text); } catch (com.alibaba.fastjson.JSONException notJson) { return text; }
                String before = CanonicalJson.write(doc);
                freeze(doc,property,path+"/@json");
                String after = CanonicalJson.write(doc);
                return before.equals(after) ? text : after;
            }
            if (node instanceof List<?> items) {
                for (int index=0; index<items.size(); index++) freeze(items.get(index),property,path+"/"+index);
            }
            if (!(node instanceof Map<?,?>)) return node;
            var map = (Map<String,Object>)node;
            var kind = Objects.toString(map.get("kind"),"");
            if ("LITERAL".equals(kind)) return node;
            // 写入端只重绑字段身份，把它变成取值函数会产生不可赋值的左值。
            if ("targetOperand".equals(property) || "resultVar".equals(property)) return node;
            if (map.get("callOperand")==null) {
                if ("api-call".equals(map.get("type")) && map.get("apiId")!=null) {
                    var call=operand("EXTERNAL_API",positive(map.get("apiId")));
                    call.put("relativePath","$");
                    map.put("callOperand",call);
                } else if ("func-call".equals(map.get("type")) && map.get("functionId")!=null) {
                    long id=positive(map.get("functionId"));
                    var call=new LinkedHashMap<String,Object>();
                    call.put("kind","FUNCTION");
                    call.put("functionId",id);
                    fix(call,"FUNCTION",id);
                    map.put("callOperand",call);
                }
            }
            if (!"FIXED".equals(map.get("versionMode"))) {
                if (map.get("ruleId") != null && !"0".equals(String.valueOf(map.get("ruleId"))))
                    fix(map,"RULE",positive(map.get("ruleId")));
                else if (("FUNCTION".equals(kind) || "transformOperand".equals(property)) && map.get("functionId")!=null)
                {
                    map.put("kind","FUNCTION");
                    fix(map,"FUNCTION",positive(map.get("functionId")));
                }
                else if (map.get("refId")!=null && (Set.of("REFERENCE","PATH").contains(kind)
                        || "externalApiVersion".equals(property))) {
                    String type = Objects.toString(map.get("refType"),"VARIABLE");
                    if (!path.contains("/transformOperand/") || !localOutputs.contains(type+":"+map.get("refId")))
                        fix(map,type,positive(map.get("refId")));
                }
            }
            if ("sourceConfig".equals(property) || "sourceContent".equals(property)) {
                source(map,"EXTERNAL_API",map.get("apiConfigId"));
                source(map,"DATABASE",map.getOrDefault("dbDatasourceId",map.containsKey("sql") ? map.get("datasourceId") : null));
                source(map,"SFTP",map.get("sftpDatasourceId"));
                if (map.get("listIds") instanceof List<?> ids) for (var id : ids) source(map,"LIST_LIBRARY",id);
            }
            if (map.get("validationRuleIds")!=null)
                map.put("validationRuleIds",validations(map.get("validationRuleIds")));
            if ("inputValidationConfig".equals(property))
                map.replaceAll((key,value) -> validations(value));
            if ("EXTERNAL_API".equals(property) && map.get("datasourceId")!=null) {
                Object raw = map.get("executionConfig");
                var config = raw==null || raw.toString().isBlank() ? new LinkedHashMap<String,Object>()
                        : raw instanceof Map<?,?> m ? (Map<String,Object>)m : CanonicalJson.readMap(raw.toString());
                source(config,"EXTERNAL_DATASOURCE",map.get("datasourceId"));
                map.put("executionConfig",raw instanceof Map<?,?> ? config : CanonicalJson.write(config));
            }
            if (path.startsWith("/content/modelJson") && !path.contains("/scriptVarRefs")) {
                for (var pair : MIRRORS.entrySet()) {
                    var id = map.get(pair.getKey());
                    if (id==null || !id.toString().matches("[1-9][0-9]*") || map.get(pair.getValue())!=null) continue;
                    if ("_varId".equals(pair.getKey()) && (map.containsKey("leftOperand") || map.containsKey("targetOperand")
                            || map.containsKey("target") || map.containsKey("actionData") || map.containsKey("_targetVarId"))) continue;
                    String refKey = pair.getKey().replace("VarId","RefType").replace("_varId","_refType");
                    String type = Objects.toString(map.getOrDefault(refKey,map.get("refType")),"VARIABLE");
                    if (Set.of("VARIABLE","CONSTANT","MODEL_OUTPUT","DATA_OBJECT","MODEL").contains(type))
                        map.put(pair.getValue(),operand(type,positive(id)));
                }
            }
            if ("inputFields".equals(property) && map.get("varId")!=null && map.get("sourceOperand")==null) {
                var type=Objects.toString(map.get("refType"),"VARIABLE");
                if (Set.of("VARIABLE","CONSTANT","MODEL_OUTPUT","DATA_OBJECT").contains(type))
                    map.put("sourceOperand",CanonicalJson.write(operand(type,positive(map.get("varId")))));
            }
            for (var entry : map.entrySet()) {
                String field = entry.getKey();
                Object value = entry.getValue();
                if (TransferVersionReferences.script(field,map) && value instanceof String text && !text.isBlank())
                    entry.setValue(script(text,map,TransferJsonPath.child(path,field)));
                else if (com.hengshucredit.rule.server.service.ExternalApiExecutionConfig.isRequestFieldDefault(field,path,map))
                    com.hengshucredit.rule.server.service.ExternalApiExecutionConfig.visitDefaultOperands(value,path+"/"+field,
                            TransferJsonPath::child,(at,operand) -> freeze(operand,field,at));
                else if (!TransferVersionReferences.VALUES.contains(field) && !field.startsWith("_transfer")
                        && !"modelContent".equals(field) && !"compiledScript".equals(field))
                {
                    Object frozen = freeze(value,field,path+"/"+field);
                    if (frozen != value) entry.setValue(frozen);
                }
            }
            return node;
        }

        private Object validations(Object raw) {
            var list = new ArrayList<>();
            for (var entry : com.hengshucredit.rule.server.service.ValidationBindings.read(raw)) {
                if (entry instanceof Map<?,?>) list.add(entry);
                else {
                    var value = operand("FIELD_VALIDATION",positive(entry));
                    value.remove("kind");
                    list.add(value);
                }
            }
            return raw instanceof String ? CanonicalJson.write(list) : list;
        }

        private boolean writeAt(String script,int end) {
            return script.substring(end).stripLeading().matches("(?s)^(?:[+*/%-]?=(?!=)|[+][+]|--).*");
        }

        private String read(String type,long id) {
            return "resourceVersionValue('"+type+"','"+id+"','BUSINESS_VERSION:"+version(type,id)+"','')";
        }

        private String script(String text, Map<String,Object> model, String scriptPath) {
            Map<String,Map<?,?>> refs = new HashMap<>();
            if (model.get("scriptVarRefs") instanceof List<?> list)
                for (Object ref : list) if (ref instanceof Map<?,?> row && row.get("varId")!=null && row.get("refCode")!=null)
                    refs.put(row.get("refCode").toString(),row);
            if (refs.isEmpty() && !text.contains("executeRule") && !text.contains("invokeFunctionById")) return text;
            var edits = new TreeMap<Integer,Edit>(Comparator.reverseOrder());
            QLExpressEngineFactory.getInstance().parseToSyntaxTree(text).accept(new QLParserBaseVisitor<Void>() {
                @Override public Void visitPrimary(QLParser.PrimaryContext expression) {
                    if (!(expression.primaryNoFixPathable() instanceof QLParser.VarIdExprContext root)
                            || root.LPAREN()!=null || expression.pathPart().isEmpty()) return super.visitPrimary(expression);
                    String path=root.getText();
                    int matched=-1;
                    Map<?,?> row=null;
                    for (int index=0; index<expression.pathPart().size(); index++) {
                        if (!(expression.pathPart().get(index) instanceof QLParser.FieldAccessContext field)) break;
                        path+=field.getText();
                        if (refs.containsKey(path)) {
                            row=refs.get(path);
                            matched=index;
                        }
                    }
                    if (row==null) return super.visitPrimary(expression);
                    int end=expression.pathPart().get(matched).getStop().getStopIndex()+1;
                    String type=Objects.toString(row.get("refType"),"");
                    if (!writeAt(text,end) && Set.of("MODEL_OUTPUT","DATA_OBJECT").contains(type))
                        edits.put(root.getStart().getStartIndex(),new Edit(end,read(type,positive(row.get("varId")))));
                    for (int i=matched+1; i<expression.pathPart().size(); i++) expression.pathPart().get(i).accept(this);
                    return null;
                }

                @Override public Void visitVarIdExpr(QLParser.VarIdExprContext call) {
                    var name = call.varId().getText();
                    int begin = call.varId().getStart().getStartIndex();
                    int end = call.varId().getStop().getStopIndex()+1;
                    if (Set.of("executeRuleById","executeRuleFieldById","invokeFunctionById").contains(name) && call.argumentList()!=null) {
                        var id = call.argumentList().expression().get(0);
                        boolean function = "invokeFunctionById".equals(name);
                        long binding = version(function ? "FUNCTION" : "RULE",positive(TransferVersionReferences.literal(id.getText())));
                        int pos = id.getStop().getStopIndex()+1;
                        String token = (function ? "BUSINESS_VERSION:" : "") + binding;
                        edits.put(pos,new Edit(pos,", '"+token+"'"));
                        edits.put(begin,new Edit(end,function ? "invokeFunctionVersionById" : name.replace("executeRule","executeRuleVersion")));
                    } else if (refs.containsKey(name)) {
                        var row = refs.get(name);
                        String type = Objects.toString(row.get("refType"),"VARIABLE");
                        long id = positive(row.get("varId"));
                        if (call.LPAREN()!=null && "FUNCTION".equals(type)) {
                            int next = call.LPAREN().getSymbol().getStopIndex()+1;
                            edits.put(begin,new Edit(next,"invokeFunctionVersionById('"+id+"','BUSINESS_VERSION:"
                                    + version(type,id)+"'"+(call.argumentList()==null ? "" : ",")));
                        } else if (call.LPAREN()==null && !writeAt(text,end)
                                && Set.of("CONSTANT","VARIABLE","MODEL_OUTPUT","DATA_OBJECT","DATA_OBJECT_ROOT","MODEL").contains(type))
                            edits.put(begin,new Edit(end,read(type,id)));
                    }
                    return super.visitVarIdExpr(call);
                }
            });
            // 冻结前面一个引用会移动后续调用的语法树位置，按全部原始偏移同时重定位。
            String prefix = scriptPath + "/@call:";
            var fixed = declaredPins.stream().filter(pin -> pin.startsWith(prefix)).toList();
            declaredPins.removeAll(fixed);
            for (var pin : fixed) {
                int start = Integer.parseInt(pin.substring(prefix.length()));
                int shift = 0;
                for (var e : edits.entrySet()) if (e.getKey()<start)
                    shift += e.getValue().value().length() - (e.getValue().end()-e.getKey());
                declaredPins.add(prefix+(start+shift));
            }
            var out = new StringBuilder(text);
            edits.forEach((at,edit) -> out.replace(at,edit.end(),edit.value()));
            return out.toString();
        }
    }

    private record Edit(int end,String value) {}
    private static final Map<String,String> MIRRORS = Map.of("leftVarId","leftOperand","rightVarId","rightOperand",
            "_varId","operand","_matchVarId","matchOperand",
            "_checkVarId","checkOperand","_condVarId","leftOperand","_rightVarId","rightOperand");
}
