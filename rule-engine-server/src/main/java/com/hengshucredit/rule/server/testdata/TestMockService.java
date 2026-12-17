package com.hengshucredit.rule.server.testdata;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import com.hengshucredit.rule.model.dto.*;
import com.hengshucredit.rule.model.entity.*;
import com.hengshucredit.rule.server.mapper.*;
import com.hengshucredit.rule.server.security.ConsoleResourceAccess;
import com.hengshucredit.rule.server.service.RuleTestTargetResolver;
import com.hengshucredit.rule.server.service.RuleTestSchemaService;
import com.hengshucredit.rule.server.service.RuleFieldAnalyzer;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Function;
import java.util.stream.Collectors;

/** 根据规则的执行来源和字段契约生成测试输入，综合对象级示例、子字段覆盖、枚举和用例引用。 */
@Service
@RequiredArgsConstructor
public class TestMockService {
    private final RuleTestTargetResolver targets;
    private final RuleTestSchemaService schemas;
    private final ConsoleResourceAccess access;
    private final TestDataCatalog catalog;
    private final MockFieldBindings methodBindings;
    private final RuleVariableMapper variables;
    private final RuleDataObjectMapper objects;
    private final RuleDataObjectFieldMapper fields;
    private final RuleVariableOptionMapper variableOptions;
    private final RuleDataObjectFieldOptionMapper fieldOptions;
    /**
     * 绑定示例与本次解析时选定的执行目标，便于页面检查版本。
     *
     * @param paramsJson 生成的测试输入JSON
     * @param executionIdentity 匹配的执行来源与版本标识
     */
    public record Sample(String paramsJson, RuleTestExecutionIdentity executionIdentity) { }

    /**
     * 核验规则查看权限并解析执行目标，从该目标的真实字段生成输入。
     *
     * @param id 规则定义主键
     * @param request 包含执行来源和项目的测试请求
     * @return 参数文本和本次执行身份
     */
    @Transactional(readOnly = true)
    public Sample generate(long id, RuleTestSchemaRequest request) {
        access.require("RULE",id,"view");
        var target = targets.resolve(id,request.getExecutionSource(),null,null,request.getProjectId());
        return new Sample(examples(schemas.build(target).getInputs(), target.snapshot(), target.projectId()).toString(), target.identity());
    }

    /**
     * 按资源类型与主键组装示例。冻结版本提供字段结构，导入制品不使用本地同号字段的测试配置。
     *
     * @param inputs 选定执行来源解析出的输入字段
     * @param snapshot 可选的冻结执行快照
     * @param projectId 所属项目主键，全局资源为空
     * @return 可直接提交的测试输入对象
     */
    public ObjectNode examples(List<ResolvedField> inputs, com.hengshucredit.rule.server.artifact.ArtifactRuntimeSnapshotService.RuntimeSnapshot snapshot, Long projectId) {
        if (inputs.isEmpty()) return MockRule.JSON.createObjectNode();
        var varIds = ids(inputs,"VARIABLE");
        var rootIds = ids(inputs,"DATA_OBJECT_ROOT");
        var fieldIds = ids(inputs,"DATA_OBJECT");
        List<RuleDataObjectField> members;
        List<RuleDataObject> roots;
        if (snapshot != null) {
            members = snapshot.getDataObjectFields();
            roots = snapshot.getDataObjects();
        } else {
            if (!fieldIds.isEmpty()) fields.selectByIds(fieldIds).forEach(f -> rootIds.add(f.getObjectId()));
            roots = rootIds.isEmpty() ? List.of() : objects.selectByIds(rootIds);
            members = rootIds.isEmpty() ? List.of() : fields.selectList(new LambdaQueryWrapper<RuleDataObjectField>()
                    .in(RuleDataObjectField::getObjectId,rootIds).eq(RuleDataObjectField::getStatus,1));
        }
        var rootMap = byId(roots,RuleDataObject::getId);
        var fieldMap = byId(members,RuleDataObjectField::getId);
        members.stream().map(RuleDataObjectField::getRefVariableId).filter(Objects::nonNull).forEach(varIds::add);
        // 冻结版本提供字段结构。本机资源使用当前获准的测试配置，外部制品中的 ID 属于另一命名空间。
        boolean local = snapshot == null || !snapshot.isImported();
        var boundVars = local && !varIds.isEmpty() ? variables.selectByIds(varIds) : List.<RuleVariable>of();
        var boundRoots = snapshot == null ? roots : local && !rootMap.isEmpty() ? objects.selectByIds(rootMap.keySet()) : List.<RuleDataObject>of();
        var boundFields = snapshot == null ? members : local && !fieldMap.isEmpty() ? fields.selectByIds(fieldMap.keySet()) : List.<RuleDataObjectField>of();
        Map<Long,String> varEnums = Map.of(), fieldEnums = Map.of();
        if (snapshot == null) {
            var enumVars = inputs.stream().filter(f -> "ENUM".equals(f.getValueType()) && "VARIABLE".equals(f.getRefType()))
                    .map(ResolvedField::getRefId).filter(Objects::nonNull).toList();
            if (!enumVars.isEmpty()) varEnums = optionsByOwner(variableOptions.selectList(new LambdaQueryWrapper<RuleVariableOption>()
                    .in(RuleVariableOption::getVariableId,enumVars)),RuleVariableOption::getVariableId,RuleVariableOption::getOptionValue);
            var enumFields = members.stream().filter(f -> "ENUM".equals(f.getVarType())).map(RuleDataObjectField::getId).toList();
            if (!enumFields.isEmpty()) fieldEnums = optionsByOwner(fieldOptions.selectList(new LambdaQueryWrapper<RuleDataObjectFieldOption>()
                    .in(RuleDataObjectFieldOption::getFieldId,enumFields)),RuleDataObjectFieldOption::getFieldId,RuleDataObjectFieldOption::getOptionValue);
        }
        var bindings = new Bindings(settings(MockFieldBindings.Target.VARIABLE,boundVars,RuleVariable::getId,RuleVariable::getExampleMode,RuleVariable::getExampleValue,RuleVariable::getMockRuleId,
                        row -> catalog.caseValue(row.getExampleCaseBinding(),row.getVarType(),row.getProjectId())),
                settings(MockFieldBindings.Target.DATA_OBJECT_ROOT,boundRoots,RuleDataObject::getId,RuleDataObject::getExampleMode,RuleDataObject::getExampleValue,RuleDataObject::getMockRuleId,
                        row -> catalog.caseValue(row.getExampleCaseBinding(),"OBJECT",row.getProjectId())),
                settings(MockFieldBindings.Target.DATA_OBJECT,boundFields,RuleDataObjectField::getId,RuleDataObjectField::getExampleMode,RuleDataObjectField::getExampleValue,RuleDataObjectField::getMockRuleId,
                        row -> catalog.caseValue(row.getExampleCaseBinding(),row.getVarType(),row.getProjectId())),fieldEnums);
        var rules = catalog.rulesForProject(projectId);
        var result = MockRule.JSON.createObjectNode();
        Map<Long,JsonNode> samples = new HashMap<>();
        for (ResolvedField input : inputs) {
            String path = input.getScriptName();
            if (path == null || path.isBlank()) continue;
            Long ref = input.getRefId();
            RuleDataObjectField member = "DATA_OBJECT".equals(input.getRefType()) ? fieldMap.get(ref) : null;
            RuleDataObject root = member != null ? rootMap.get(member.getObjectId())
                    : "DATA_OBJECT_ROOT".equals(input.getRefType()) ? rootMap.get(ref) : null;
            JsonNode value;
            if (root != null) {
                JsonNode object = samples.computeIfAbsent(root.getId(), ignored ->
                        objectSample(root,members,rootMap,fieldMap,snapshot == null ? Map.of() : snapshot.getReferencePaths(),rules,bindings));
                if (object.isMissingNode()) continue;
                if (member == null) value = object;
                else {
                    String relative = relativePath(root,member,rootMap,fieldMap,snapshot == null ? Map.of() : snapshot.getReferencePaths());
                    if (bindings.roots().getOrDefault(root.getId(),ExampleSetting.AUTO).configured() && path.endsWith("."+relative)) {
                        writePath(result,path.substring(0,path.length()-relative.length()-1),object,true);
                        continue;
                    }
                    value = object;
                    StringBuilder prefix = new StringBuilder(path.endsWith(relative) ? path.substring(0,path.length()-relative.length()) : "");
                    for (String part : relative.split("\\.")) {
                        if (value == null || value.isArray()) break;
                        value = value.get(part);
                        prefix.append(part).append('.');
                    }
                    if (value != null && value.isArray() && !prefix.isEmpty()) path = prefix.substring(0,prefix.length()-1);
                    if (value == null) continue;
                }
            } else {
                ExampleSetting binding = ref == null ? null : switch (Objects.toString(input.getRefType(),"")) {
                    case "VARIABLE" -> bindings.variables().get(ref);
                    case "DATA_OBJECT" -> bindings.fields().get(ref);
                    default -> null;
                };
                String options = input.getValidValues();
                if ((options == null || options.isBlank() || "[]".equals(options)) && ref != null && "VARIABLE".equals(input.getRefType()))
                    options = varEnums.get(ref);
                if (binding == null) binding = ExampleSetting.resolve(null,input.getExampleValue(),null,null);
                value = binding.value(input.getValueType(),path,input.getLabel(),options,rules,input.getDefaultValue());
            }
            if (!value.isMissingNode()) writePath(result,path,value,true);
        }
        return result;
    }
    /**
     * 为一次输入生成分开缓存变量、对象与成员的示例设置，避免不同类别的同号主键互相覆盖。
     *
     * @param variables 变量示例设置
     * @param roots 对象根示例设置
     * @param fields 对象字段示例设置
     * @param fieldEnums 字段主键到枚举选项JSON的映射
     */
    record Bindings(Map<Long,ExampleSetting> variables, Map<Long,ExampleSetting> roots, Map<Long,ExampleSetting> fields, Map<Long,String> fieldEnums) { }
    /**
     * 将同一字段的多个枚举选项合并为可供生成的列表。
     *
     * @param <T> 用于提取属性的资源记录类型
     * @param rows 枚举记录列表
     * @param owner 读取所属字段主键的函数
     * @param value 读取选项值的函数
     * @return 所属字段主键到枚举值 JSON 数组的映射
     */
    private static <T> Map<Long,String> optionsByOwner(List<T> rows,Function<T,Long> owner,Function<T,String> value) {
        return rows.stream().collect(Collectors.groupingBy(owner,Collectors.mapping(value,Collectors.collectingAndThen(
                Collectors.toList(),list -> MockRule.JSON.valueToTree(list).toString()))));
    }
    /**
     * 将资源字段的示例模式与当前生成方法绑定合并，固定用例推迟到取值时读取。
     *
     * @param <T> 用于提取属性的资源记录类型
     * @param target 绑定目标类别
     * @param rows 当前可用的目标资源
     * @param id 读取资源主键的函数
     * @param mode 读取示例模式的函数
     * @param fixed 取得配置固定值的函数
     * @param method 读取显式方法主键的函数
     * @param caseValue 实时提取用例字段值的函数
     * @return 按资源主键索引的示例设置
     */
    private <T> Map<Long,ExampleSetting> settings(MockFieldBindings.Target target,List<T> rows,Function<T,Long> id,
            Function<T,String> mode,Function<T,String> fixed,Function<T,Long> method,Function<T,JsonNode> caseValue) {
        var matches = methodBindings.matches(target,rows.stream().map(id).toList());
        Map<Long,ExampleSetting> settings = new HashMap<>();
        for (T row : rows) {
            Long key = id.apply(row);
            String selectedMode = mode.apply(row);
            if (target == MockFieldBindings.Target.DATA_OBJECT_ROOT && "FIXED".equals(selectedMode)
                    && (fixed.apply(row) == null || fixed.apply(row).isBlank())) selectedMode = "AUTO";
            var setting = "CASE".equals(selectedMode) ? new ExampleSetting("CASE",null,null,() -> caseValue.apply(row))
                    : ExampleSetting.resolve(selectedMode,fixed.apply(row),method.apply(row),matches.get(key));
            if (setting.configured() || mode.apply(row) != null) settings.put(key,setting);
        }
        return settings;
    }
    /**
     * 按引用类别收集待批量加载的主键，跳过没有引用身份的输入。
     *
     * @param inputs 选定执行来源解析出的输入字段
     * @param type 目标引用类型
     * @return 去重后的资源主键集合
     */
    private static Set<Long> ids(List<ResolvedField> inputs,String type) {
        return inputs.stream().filter(f -> type.equals(f.getRefType())).map(ResolvedField::getRefId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
    }
    /**
     * 按稳定主键建立查找表，重复主键保留首个对象。
     *
     * @param <T> 用于提取属性的资源记录类型
     * @param rows 待建立索引的记录
     * @param key 主键提取函数
     * @return 资源主键到原始记录的映射
     */
    private static <T> Map<Long,T> byId(List<T> rows,Function<T,Long> key) {
        return rows.stream().collect(Collectors.toMap(key,Function.identity(),(a,b)->a));
    }
    /**
     * 从冻结或当前脚本路径剥离所属对象前缀，不匹配时报告配置错误。
     *
     * @param root 当前示例所属数据对象
     * @param member 待生成的对象字段
     * @param roots 按主键索引的数据对象
     * @param fields 按主键索引的对象字段
     * @param paths 制品中保存的字段读取路径
     * @return 成员在对象内部的相对路径
     */
    private static String relativePath(RuleDataObject root,RuleDataObjectField member,Map<Long,RuleDataObject> roots,
            Map<Long,RuleDataObjectField> fields,Map<String,String> paths) {
        String full = paths.get("DATA_OBJECT:"+member.getId());
        if (full == null) full = RuleFieldAnalyzer.buildObjectFieldScriptName(member,roots,fields);
        String prefix = paths.getOrDefault("DATA_OBJECT_ROOT:"+root.getId(),
                root.getScriptName()==null || root.getScriptName().isBlank() ? root.getObjectCode() : root.getScriptName())+".";
        if (full == null || !full.startsWith(prefix)) throw new IllegalArgumentException("对象字段路径与所属对象不匹配");
        return full.substring(prefix.length());
    }
    /**
     * 先生成完整对象，再按路径深度应用成员和引用变量的明确选择，保留其他已生成字段。
     *
     * @param root 当前示例所属数据对象
     * @param members 所有候选成员字段
     * @param roots 按主键索引的数据对象
     * @param fields 按主键索引的对象字段
     * @param paths 制品中保存的字段读取路径
     * @param rules 当前范围内可用的生成规则
     * @param bindings 本次生成汇集的示例绑定
     * @return 组合后的对象示例或显式省略标记
     */
    static JsonNode objectSample(RuleDataObject root,List<RuleDataObjectField> members,Map<Long,RuleDataObject> roots,
            Map<Long,RuleDataObjectField> fields,Map<String,String> paths,List<MockRule> rules,Bindings bindings) {
        var rootSetting = bindings.roots().getOrDefault(root.getId(),ExampleSetting.AUTO);
        JsonNode result = rootSetting.value("OBJECT",root.getObjectCode(),root.getObjectLabel(),null,rules);
        if (result.isMissingNode()) return result;
        if (!result.isObject()) throw new IllegalArgumentException("整体对象示例必须是 JSON 对象");
        var children = members.stream().filter(f -> root.getId().equals(f.getObjectId()))
                .sorted(Comparator.comparingInt(f -> relativePath(root,f,roots,fields,paths).split("\\.").length)).toList();
        Set<String> boundParents = new HashSet<>();
        if (rootSetting.configured()) boundParents.add("");
        for (var child : children) {
            String path = relativePath(root,child,roots,fields,paths);
            ExampleSetting binding = bindings.fields().get(child.getId());
            if ((binding == null || !binding.configured()) && child.referencesValue()) binding = bindings.variables().get(child.getRefVariableId());
            if ((binding == null || !binding.configured()) && boundParents.stream().anyMatch(path::startsWith)) continue;
            if (binding != null && binding.configured()) boundParents.add(path+".");
            var setting = binding == null ? ExampleSetting.AUTO : binding;
            String rootPath = paths.getOrDefault("DATA_OBJECT_ROOT:"+root.getId(), root.getScriptName() == null || root.getScriptName().isBlank() ? root.getObjectCode() : root.getScriptName());
            writePath(result,path,setting.value(child.getVarType(),rootPath+"."+path,child.getVarLabel(),bindings.fieldEnums().get(child.getId()),rules),setting.configured());
        }
        return result;
    }
    /**
     * 无显式默认值时按字段类型、枚举及匹配规则生成单项。
     *
     * @param type 目标字段声明类型
     * @param path 目标字段在测试输入中的路径
     * @param label 字段显示名称
     * @param binding 可选的生成规则主键
     * @param options 可选枚举项的JSON文本
     * @param rules 当前范围内可用的生成规则
     * @return 适合写入当前字段的 JSON 值
     */
    static JsonNode sample(String type,String path,String label,Long binding,String options,List<MockRule> rules) {
        return sample(type,path,label,binding,options,rules,null);
    }
    /**
     * 优先校验显式生成方法和枚举范围，再匹配字段路径或名称，最后尝试配置默认值与类型后备值。
     *
     * @param type 目标字段声明类型
     * @param path 目标字段在测试输入中的路径
     * @param label 字段显示名称
     * @param binding 可选的生成规则主键
     * @param options 可选枚举项的JSON文本
     * @param rules 当前范围内可用的生成规则
     * @param defaultValue 字段未命中规则时采用的默认值
     * @return 通过字段类型要求的示例节点
     */
    static JsonNode sample(String type,String path,String label,Long binding,String options,List<MockRule> rules,String defaultValue) {
        String group = MockRule.group(type);
        MockRule rule = null;
        if (binding != null) {
            rule = rules.stream().filter(r -> binding.equals(r.id()) && group.equals(r.valueType())).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("请检查 "+path+" 绑定的 Mock 规则和数据类型"));
        }
        if (options != null && !options.isBlank()) {
            var values = MockRule.parse(options);
            if (values.isArray() && !values.isEmpty()) {
                List<JsonNode> choices = new ArrayList<>();
                for (var v : values) choices.add(v.isObject() && v.has("optionValue") ? v.get("optionValue") : v);
                if (rule == null) return choices.get(ThreadLocalRandom.current().nextInt(choices.size()));
                JsonNode value = rule.sample();
                if (!choices.contains(value)) throw new IllegalArgumentException(path+" 的 Mock 值不在枚举范围内");
                return value;
            }
        }
        if (rule == null) {
            String key = path.substring(path.lastIndexOf('.')+1);
            rule = rules.stream().filter(r -> group.equals(r.valueType()) && (r.matches(path,label) || r.matches(key,label))).findFirst().orElse(null);
            if (rule == null && !"PROBABILITY".equals(type)) rule = rules.stream().filter(r -> group.equals(r.valueType())
                    && "*".equals(r.matchNames())).findFirst().orElse(null);
        }
        if (rule == null && defaultValue != null && !defaultValue.isEmpty())
            return MockRule.JSON.valueToTree(RuleTestSchemaService.parseConfiguredValue(defaultValue,type == null ? "STRING" : type));
        return MockRule.checked(type,rule == null ? MockRule.fallback(type) : rule.sample());
    }
    /**
     * 逐层写入对象路径，遇到数组时逐项处理。显式省略删除末级字段，其他写入使用深拷贝。
     *
     * @param parent 目标JSON对象或数组
     * @param path 相对父级的字段路径
     * @param value 待写入的示例或省略标志
     * @param replace 是否覆盖原先生成的值
     */
    static void writePath(JsonNode parent,String path,JsonNode value,boolean replace) {
        if (parent instanceof ArrayNode array) {
            if (array.isEmpty()) array.addObject();
            for (JsonNode item : array) writePath(item,path,value,replace);
            return;
        }
        if (!(parent instanceof ObjectNode object)) throw new IllegalArgumentException("Mock 数据的父字段必须是对象："+path);
        int dot = path.indexOf('.');
        if (dot < 0) {
            if (value.isMissingNode()) object.remove(path);
            else if (replace || !object.has(path)) object.set(path,value.deepCopy());
            return;
        }
        String first = path.substring(0,dot);
        JsonNode next = object.get(first);
        if (next == null && value.isMissingNode()) return;
        if (next == null) next = object.putObject(first);
        writePath(next,path.substring(dot+1),value,replace);
    }
}
