package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.model.dto.ParsedConstant;
import com.hengshucredit.rule.model.dto.ParsedConstantGroup;
import com.hengshucredit.rule.core.compiler.ConstantValueCodec;
import com.hengshucredit.rule.model.entity.RuleDataObject;
import com.hengshucredit.rule.model.entity.RuleDataObjectField;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.model.entity.RuleModelOutputField;
import com.hengshucredit.rule.model.entity.RuleVariable;
import com.hengshucredit.rule.model.entity.RuleVariableOption;
import com.hengshucredit.rule.server.mapper.RuleDataObjectFieldMapper;
import com.hengshucredit.rule.server.mapper.RuleDataObjectMapper;
import com.hengshucredit.rule.server.mapper.RuleModelMapper;
import com.hengshucredit.rule.server.mapper.RuleModelOutputFieldMapper;
import com.hengshucredit.rule.server.mapper.RuleProjectMapper;
import com.hengshucredit.rule.server.mapper.RuleVariableMapper;
import com.hengshucredit.rule.server.mapper.RuleVariableOptionMapper;
import com.hengshucredit.rule.server.service.parser.JavaEntityParser;
import com.hengshucredit.rule.server.service.parser.JsonSchemaParser;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import jakarta.annotation.Resource;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** 保存和查询项目变量与常量。常量须提供与声明类型匹配的默认值，业务配置不能改变系统常量。 */
@Service
public class RuleVariableService extends ServiceImpl<RuleVariableMapper, RuleVariable> {

    /** 作用域：全局 */
    public static final String SCOPE_GLOBAL = "GLOBAL";
    /** 作用域：项目级 */
    public static final String SCOPE_PROJECT = "PROJECT";

    @Resource
    private RuleVariableOptionMapper optionMapper;

    @Resource
    private JavaEntityParser javaEntityParser;

    @Resource
    private JsonSchemaParser jsonSchemaParser;

    @Resource
    private RuleProjectMapper projectMapper;

    @Resource
    private ProjectFilterService projectFilterService;

    @Resource
    private RuleDataObjectMapper dataObjectMapper;

    @Resource
    private RuleDataObjectFieldMapper dataObjectFieldMapper;

    @Resource
    private RuleModelMapper modelMapper;

    @Resource
    private RuleModelOutputFieldMapper modelOutputFieldMapper;

    /**
     * 为列表批量补齐变量所属项目的展示名称。
     *
     * @param list 待补充项目信息的记录
     */
    private void fillProjectName(List<RuleVariable> list) {
        ProjectDisplaySupport.fill(list, RuleVariable::getProjectId, projectMapper, (row, project) -> {
            if (row.getProjectId() != null && row.getProjectId() > 0) {
                row.setProjectName(project == null ? null : project.getProjectName());
            }
        });
    }

    /**
     * 按项目、类型、来源及关键词筛选变量。变量列表可用 standaloneOnly 排除常量，scope 为空则不限制范围。
     *
     * @param pageNum 从1开始的页码
     * @param pageSize 每页记录数，最大100条
     * @param projectId 项目主键筛选
     * @param varType 变量类型
     * @param keyword 可选的检索关键词
     * @param standaloneOnly 是否只看独立变量并排除常量
     * @param varSource 按变量来源过滤，空时不限定
     * @param scope 全局或项目范围
     * @param projectCode 调用项目编码
     * @param projectName 项目展示名称
     * @param varCode 原始变量编码
     * @param varLabel 变量显示名称
     * @return 带项目名称的变量分页结果
     */
    public IPage<RuleVariable> pageList(int pageNum, int pageSize, Long projectId, String varType,
                                        String keyword, Boolean standaloneOnly, String varSource, String scope,
                                        String projectCode, String projectName, String varCode, String varLabel) {
        ProjectFilterService.ProjectMatches projectMatches = null;
        if ((projectCode != null && !projectCode.isEmpty())
                || (projectName != null && !projectName.isEmpty())) {
            projectMatches = projectFilterService.resolve(projectCode, projectName);
            if (projectMatches.isEmpty()) {
                return new Page<>(pageNum, pageSize);
            }
        }
        LambdaQueryWrapper<RuleVariable> wrapper = new LambdaQueryWrapper<>();
        wrapper.ne(RuleVariable::getStatus, -1);
        if (scope != null && !scope.isEmpty()) {
            wrapper.eq(RuleVariable::getScope, scope);
        }
        if (projectId != null && projectId > 0) {
            if (scope == null || scope.isEmpty()) {
                // 无 scope 限制时，同时查询全局和项目级
                wrapper.and(w -> w
                        .eq(RuleVariable::getScope, SCOPE_GLOBAL)
                        .or()
                        .eq(RuleVariable::getScope, SCOPE_PROJECT)
                        .eq(RuleVariable::getProjectId, projectId)
                );
            } else if (SCOPE_PROJECT.equals(scope)) {
                wrapper.eq(RuleVariable::getProjectId, projectId);
            }
            // GLOBAL 情况下 projectId 不作为过滤条件
        }
        if (varType != null && !varType.isEmpty()) {
            wrapper.eq(RuleVariable::getVarType, varType);
        }
        if (keyword != null && !keyword.isEmpty()) {
            wrapper.and(w -> w.like(RuleVariable::getVarCode, keyword)
                    .or()
                    .like(RuleVariable::getVarLabel, keyword));
        }
        if (varSource != null && !varSource.isEmpty()) {
            wrapper.eq(RuleVariable::getVarSource, varSource);
        } else if (Boolean.TRUE.equals(standaloneOnly)) {
            wrapper.ne(RuleVariable::getVarSource, "CONSTANT");
        }
        // 前缀匹配变量编码（likeLeft: 输入 "AMOUNT" 匹配 "AMOUNT"、"AMOUNT_DISCOUNT" 等）
        if (varCode != null && !varCode.isEmpty()) {
            wrapper.like(RuleVariable::getVarCode, varCode);
        }
        // 前缀匹配变量名称
        if (varLabel != null && !varLabel.isEmpty()) {
            wrapper.like(RuleVariable::getVarLabel, varLabel);
        }
        if (projectMatches != null) {
            wrapper.eq(RuleVariable::getScope, SCOPE_PROJECT)
                    .in(RuleVariable::getProjectId, projectMatches.getProjectIds());
        }
        wrapper.orderByDesc(RuleVariable::getUpdateTime)
                .orderByDesc(RuleVariable::getId);
        IPage<RuleVariable> result = page(new Page<>(pageNum, pageSize), wrapper);
        fillProjectName(result.getRecords());
        return result;
    }

    /**
     * 为项目选择器同时提供已启用的全局与直属变量，未指定项目时只读取全局。
     *
     * @param projectId 业务所属项目主键，空值表示全局
     * @param varSource 按变量来源过滤，空时不限定
     * @return 按配置顺序排列的可用变量
     */
    public List<RuleVariable> listByProject(Long projectId, String varSource) {
        if (baseMapper == null) return Collections.emptyList();
        LambdaQueryWrapper<RuleVariable> wrapper = new LambdaQueryWrapper<>();
        wrapper.ne(RuleVariable::getStatus, -1);
        if (projectId != null && projectId > 0) {
            // 同时查询全局变量和指定项目的变量
            wrapper.and(w -> w
                    .eq(RuleVariable::getScope, SCOPE_GLOBAL)
                    .or()
                    .eq(RuleVariable::getScope, SCOPE_PROJECT)
                    .eq(RuleVariable::getProjectId, projectId)
            );
        } else {
            // 只查询全局变量
            wrapper.eq(RuleVariable::getScope, SCOPE_GLOBAL);
        }
        if (varSource != null && !varSource.isEmpty()) {
            wrapper.eq(RuleVariable::getVarSource, varSource);
        }
        wrapper.eq(RuleVariable::getStatus, 1)
               .orderByAsc(RuleVariable::getSortOrder);
        return list(wrapper);
    }

    /**
     * 仅查指定项目名下的变量，排除全局记录。
     *
     * @param projectId 业务所属项目主键，空值表示全局
     * @return 项目直属变量列表
     */
    public List<RuleVariable> listByProjectOnly(Long projectId) {
        if (baseMapper == null) return Collections.emptyList();
        LambdaQueryWrapper<RuleVariable> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(RuleVariable::getProjectId, projectId)
               .eq(RuleVariable::getScope, SCOPE_PROJECT)
               .eq(RuleVariable::getStatus, 1)
               .orderByAsc(RuleVariable::getSortOrder);
        return list(wrapper);
    }

    /**
     * 在不指定项目的场景单独加载全局变量。
     *
     * @return 全局范围内的变量记录
     */
    public List<RuleVariable> listGlobalOnly() {
        if (baseMapper == null) return Collections.emptyList();
        LambdaQueryWrapper<RuleVariable> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(RuleVariable::getScope, SCOPE_GLOBAL)
               .eq(RuleVariable::getStatus, 1)
               .orderByAsc(RuleVariable::getSortOrder);
        return list(wrapper);
    }

    /**
     * 以引用类型和主键组合建立编译所需的访问名索引，区分不同资源表中的同号记录。
     *
     * @param projectId 业务所属项目主键，空值表示全局
     * @return 稳定引用键到实际脚本路径的映射
     */
    public Map<String, String> buildRefScriptNameMap(Long projectId) {
        Map<String, String> map = new HashMap<>();
        List<RuleVariable> vars = projectId != null && projectId > 0 ? listByProject(projectId, null) : listGlobalOnly();
        for (RuleVariable v : vars) {
            String scriptName = resolveVariableScriptName(v);
            if (v.getId() != null && scriptName != null) {
                String refType = "CONSTANT".equals(v.getVarSource()) ? "CONSTANT" : "VARIABLE";
                map.put(refKey(refType, v.getId()), scriptName);
            }
        }
        Map<Long, RuleDataObject> objectMap = buildObjectMap(projectId);
        for (RuleDataObject object : objectMap.values()) {
            String root = trimToNull(object.getScriptName());
            if (root == null) root = trimToNull(object.getObjectCode());
            if (root != null) map.put(refKey("DATA_OBJECT_ROOT", object.getId()), root);
        }
        var fields = listObjectFields(projectId);
        var fieldsById = DataObjectScriptPath.index(fields);
        for (RuleDataObjectField f : fields) {
            String scriptName = RuleFieldAnalyzer.buildObjectFieldScriptName(f, objectMap, fieldsById);
            if (f.getId() != null && scriptName != null) {
                map.put(refKey("DATA_OBJECT", f.getId()), scriptName);
            }
        }
        List<RuleModel> models = listModels(projectId);
        for (RuleModel m : models) {
            String scriptName = trimToNull(m.getModelCode());
            if (m.getId() != null && scriptName != null) {
                map.put(refKey("MODEL", m.getId()), scriptName);
            }
        }
        Map<Long, String> modelCodeMap = models.stream()
                .filter(m -> m.getId() != null && trimToNull(m.getModelCode()) != null)
                .collect(Collectors.toMap(RuleModel::getId, m -> trimToNull(m.getModelCode()), (a, b) -> a));
        for (RuleModelOutputField f : listModelOutputFields(modelCodeMap.keySet())) {
            String modelCode = modelCodeMap.get(f.getModelId());
            String outputScript = trimToNull(f.getFieldName());
            if (outputScript == null) {
                outputScript = trimToNull(f.getFeatureName());
            }
            if (outputScript == null) {
                outputScript = trimToNull(f.getScriptName());
            }
            if (f.getId() != null && modelCode != null && outputScript != null) {
                map.put(refKey("MODEL_OUTPUT", f.getId()), modelCode + "." + outputScript);
            }
        }
        return map;
    }

    /**
     * 根据常量主键和声明类型生成可信的 QLExpress 字面量。
     *
     * @param projectId 业务所属项目主键，空值表示全局
     * @return 常量主键到可安全嵌入脚本的表达式映射
     */
    public Map<Long, String> buildRefConstantExpressionMap(Long projectId) {
        List<RuleVariable> vars = projectId != null && projectId > 0
                ? listByProject(projectId, null) : listGlobalOnly();
        Map<Long, String> map = new HashMap<>();
        for (RuleVariable variable : vars) {
            if (variable == null || variable.getId() == null
                    || variable.getStatus() == null || variable.getStatus() != 1
                    || !"CONSTANT".equals(variable.getVarSource())) {
                continue;
            }
            map.put(variable.getId(), ConstantValueCodec.toQlExpression(
                    variable.getVarType(), variable.getDefaultValue()));
        }
        return map;
    }

    /**
     * 供运行时按常量的稳定引用键直接读取类型值。
     *
     * @param projectId 业务所属项目主键，空值表示全局
     * @return 以 CONSTANT 和主键组成的键到 Java 值的映射
     */
    public Map<String, Object> buildRefConstantValueMap(Long projectId) {
        List<RuleVariable> vars = projectId != null && projectId > 0
                ? listByProject(projectId, null) : listGlobalOnly();
        Map<String, Object> map = new HashMap<>();
        for (RuleVariable variable : vars) {
            if (variable == null || variable.getId() == null
                    || variable.getStatus() == null || variable.getStatus() != 1
                    || !"CONSTANT".equals(variable.getVarSource())) {
                continue;
            }
            map.put(refKey("CONSTANT", variable.getId()), ConstantValueCodec.toRuntimeValue(
                    variable.getVarType(), variable.getDefaultValue()));
        }
        return map;
    }

    /**
     * 收集引用目录中可用的对象字段。
     *
     * @param projectId 业务所属项目主键，空值表示全局
     * @return 指定范围内启用的成员字段
     */
    private List<RuleDataObjectField> listObjectFields(Long projectId) {
        if (dataObjectFieldMapper == null) return Collections.emptyList();
        LambdaQueryWrapper<RuleDataObjectField> wrapper = new LambdaQueryWrapper<>();
        appendScopeCondition(wrapper, RuleDataObjectField::getScope, RuleDataObjectField::getProjectId, projectId);
        wrapper.eq(RuleDataObjectField::getStatus, 1);
        return dataObjectFieldMapper.selectList(wrapper);
    }

    /**
     * 按项目与全局范围查询有效数据对象，供还原成员的脚本访问路径。
     *
     * @param projectId 业务所属项目主键，空值表示全局
     * @return 对象主键到对象定义的映射
     */
    private Map<Long, RuleDataObject> buildObjectMap(Long projectId) {
        if (dataObjectMapper == null) return Collections.emptyMap();
        LambdaQueryWrapper<RuleDataObject> wrapper = new LambdaQueryWrapper<>();
        appendScopeCondition(wrapper, RuleDataObject::getScope, RuleDataObject::getProjectId, projectId);
        wrapper.eq(RuleDataObject::getStatus, 1);
        return dataObjectMapper.selectList(wrapper).stream()
                .filter(o -> o.getId() != null)
                .collect(Collectors.toMap(RuleDataObject::getId, o -> o, (a, b) -> a));
    }

    /**
     * 为引用选择和脚本名解析取得可用模型。
     *
     * @param projectId 业务所属项目主键，空值表示全局
     * @return 在当前项目中有效的模型列表
     */
    private List<RuleModel> listModels(Long projectId) {
        if (modelMapper == null) return Collections.emptyList();
        LambdaQueryWrapper<RuleModel> wrapper = new LambdaQueryWrapper<RuleModel>()
                .select(RuleModel.class, field -> !"model_content".equals(field.getColumn()));
        appendScopeCondition(wrapper, RuleModel::getScope, RuleModel::getProjectId, projectId);
        wrapper.eq(RuleModel::getStatus, 1);
        return modelMapper.selectList(wrapper);
    }

    /**
     * 按已选模型批量查询输出字段，避免跨模型混用同名输出。
     *
     * @param modelIds 需要读取出参的模型主键集合
     * @return 所属模型范围内的输出定义
     */
    private List<RuleModelOutputField> listModelOutputFields(java.util.Set<Long> modelIds) {
        if (modelOutputFieldMapper == null || modelIds == null || modelIds.isEmpty()) {
            return java.util.Collections.emptyList();
        }
        return modelOutputFieldMapper.selectList(new LambdaQueryWrapper<RuleModelOutputField>()
                .in(RuleModelOutputField::getModelId, modelIds)
                .orderByAsc(RuleModelOutputField::getSortOrder)
                .orderByAsc(RuleModelOutputField::getId));
    }

    /**
     * 为不同资源的查询统一追加全局或指定项目条件。
     *
     * @param <T> 查询目标的实体类型
     * @param wrapper 待修改的查询构造器
     * @param scopeColumn 作用范围属性
     * @param projectColumn 所属项目属性
     * @param projectId 业务所属项目主键，空值表示全局
     */
    private <T> void appendScopeCondition(LambdaQueryWrapper<T> wrapper,
                                          com.baomidou.mybatisplus.core.toolkit.support.SFunction<T, String> scopeColumn,
                                          com.baomidou.mybatisplus.core.toolkit.support.SFunction<T, Long> projectColumn,
                                          Long projectId) {
        if (projectId != null && projectId > 0) {
            wrapper.and(w -> w.eq(scopeColumn, SCOPE_GLOBAL)
                    .or()
                    .eq(scopeColumn, SCOPE_PROJECT)
                    .eq(projectColumn, projectId));
        } else {
            wrapper.eq(scopeColumn, SCOPE_GLOBAL);
        }
    }

    /**
     * 编译时优先读取保存的脚本名，未指定才使用原变量编码，不回写派生名称。
     *
     * @param v 待检查的变量或常量
     * @return 可用于脚本读取的名称
     */
    private String resolveVariableScriptName(RuleVariable v) {
        String scriptName = trimToNull(v.getScriptName());
        return scriptName != null ? scriptName : trimToNull(v.getVarCode());
    }

    /**
     * 将类型与稳定主键组成引用键以隔离不同资源表。
     *
     * @param refType 资源引用类型
     * @param id 目标主键
     * @return 按类型区分的引用标识
     */
    private String refKey(String refType, Long id) {
        return refType + ":" + id;
    }

    /**
     * 读取可选脚本名称前统一处理空白。
     *
     * @param value 原始名称
     * @return 去除首尾空白的文本或空值
     */
    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * 新建业务变量或更新同范围同编码记录，按真实记录保护系统常量并禁止业务创建引擎内部字段。
     *
     * @param entity 待保存的变量或常量配置
     * @return 数据库写入是否成功
     */
    @Override
    public boolean save(RuleVariable entity) {
        entity.setBuiltIn(false);
        if ("ENGINE".equals(entity.getVarSource())) throw new IllegalArgumentException("引擎内部字段不能通过业务配置创建或修改");
        validateAndNormalizeConstant(entity);
        // 确保 scope 有默认值
        if (entity.getScope() == null || entity.getScope().isEmpty()) {
            entity.setScope(SCOPE_PROJECT);
        }
        // upsert：先查是否存在，存在则更新（保留 id），不存在则插入
        LambdaQueryWrapper<RuleVariable> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(RuleVariable::getScope, entity.getScope())
               .eq(RuleVariable::getProjectId, entity.getProjectId())
               .eq(RuleVariable::getVarCode, entity.getVarCode());
        RuleVariable existing = getBaseMapper().selectOne(wrapper);
        SystemConstantPolicy.requireMutable(existing);
        entity.setSystemConstant(false);
        if (existing != null) {
            entity.setId(existing.getId());
            return super.updateById(entity);
        }
        return super.save(entity);
    }

    /**
     * 局部更新前复核系统常量身份和全局编码冲突，合并原属性后验证常量类型及默认值。
     *
     * @param entity 带稳定主键的变量修改内容
     * @return 是否完成更新
     */
    @Override
    @Transactional
    public boolean updateById(RuleVariable entity) {
        if (entity != null && "ENGINE".equals(entity.getVarSource())) throw new IllegalArgumentException("引擎内部字段不能通过业务配置创建或修改");
        RuleVariable current = entity != null && entity.getId() != null ? getById(entity.getId()) : null;
        SystemConstantPolicy.requireMutable(current);
        if (current != null && SCOPE_PROJECT.equals(current.getScope())
                && SCOPE_GLOBAL.equals(entity.getScope())) {
            String targetCode = entity.getVarCode() != null ? entity.getVarCode() : current.getVarCode();
            validateGlobalCodeAvailable(entity.getId(), targetCode);
            entity.setProjectId(0L);
        }
        RuleVariable merged = mergeForConstantCheck(entity);
        validateAndNormalizeConstant(merged);
        if (entity != null && entity.getDefaultValue() != null && merged != null
                && "CONSTANT".equals(merged.getVarSource())) {
            entity.setDefaultValue(merged.getDefaultValue());
        }
        return super.updateById(entity);
    }

    /**
     * 将项目级变量或常量转为全局，复核编码冲突和并发状态，保留用户输入的原始编码。
     *
     * @param variableId 变量主键
     */
    @Transactional
    public void toGlobal(Long variableId) {
        RuleVariable variable = getById(variableId);
        if (variable == null) {
            throw new IllegalArgumentException("变量不存在");
        }
        if (SCOPE_GLOBAL.equals(variable.getScope())) {
            throw new IllegalArgumentException("该变量已是全局变量，无需转换");
        }
        validateGlobalCodeAvailable(variable.getId(), variable.getVarCode());

        int updated = getBaseMapper().update(null, new LambdaUpdateWrapper<RuleVariable>()
                .eq(RuleVariable::getId, variableId)
                .eq(RuleVariable::getScope, SCOPE_PROJECT)
                .set(RuleVariable::getScope, SCOPE_GLOBAL)
                .set(RuleVariable::getProjectId, 0L)
                .set(RuleVariable::getUpdateTime, LocalDateTime.now()));
        if (updated != 1) {
            throw new IllegalArgumentException("变量状态已变化，请刷新后重试");
        }
    }

    /**
     * 转全局前检查非空编码是否已由其他全局变量使用。
     *
     * @param variableId 变量主键
     * @param varCode 原始变量编码
     */
    private void validateGlobalCodeAvailable(Long variableId, String varCode) {
        if (varCode == null || varCode.isEmpty()) {
            throw new IllegalArgumentException("变量编码不能为空");
        }
        long conflicts = count(new LambdaQueryWrapper<RuleVariable>()
                .eq(RuleVariable::getScope, SCOPE_GLOBAL)
                .eq(RuleVariable::getVarCode, varCode)
                .ne(variableId != null, RuleVariable::getId, variableId));
        if (conflicts > 0) {
            throw new IllegalArgumentException("变量编码「" + varCode + "」已被其他全局变量使用");
        }
    }

    /**
     * 部分更新时从现有记录补齐变量来源、类型及默认值，避免遗漏常量校验。
     *
     * @param patch 客户端本次提供的部分属性
     * @return 可用于完整校验的合并视图
     */
    private RuleVariable mergeForConstantCheck(RuleVariable patch) {
        if (patch == null || patch.getId() == null) {
            return patch;
        }
        RuleVariable db = getById(patch.getId());
        if (db == null) {
            return patch;
        }
        RuleVariable m = new RuleVariable();
        m.setVarSource(patch.getVarSource() != null ? patch.getVarSource() : db.getVarSource());
        m.setVarType(patch.getVarType() != null ? patch.getVarType() : db.getVarType());
        m.setDefaultValue(patch.getDefaultValue() != null ? patch.getDefaultValue() : db.getDefaultValue());
        return m;
    }

    /**
     * 校验常量声明类型并将其默认值规范化，字符串允许真正的空字符串。
     *
     * @param v 待检查的变量或常量
     */
    void validateAndNormalizeConstant(RuleVariable v) {
        if (v == null || !"CONSTANT".equals(v.getVarSource())) {
            return;
        }
        v.setDefaultValue(ConstantValueCodec.normalize(v.getVarType(), v.getDefaultValue()));
    }

    /**
     * 从 Java 源码中提取 static final 常量并按范围和原编码写入变量表。
     *
     * @param projectId 业务所属项目主键，空值表示全局
     * @param scope 全局或项目范围
     * @param javaSource 待解析的Java源码
     * @return 导入数量或解析失败原因
     */
    @Transactional
    public Map<String, Object> importConstantsFromJava(Long projectId, String scope, String javaSource) {
        Map<String, Object> result = new HashMap<>();
        try {
            ParsedConstantGroup parsed = javaEntityParser.parseConstants(javaSource);
            if (parsed == null || parsed.getConstants() == null || parsed.getConstants().isEmpty()) {
                result.put("success", false);
                result.put("error", "未能从 Java 源码中解析出任何常量，请检查源码格式是否正确");
                return result;
            }
            int count = batchUpsertConstants(projectId, scope, parsed);
            result.put("success", true);
            result.put("constantCount", count);
            result.put("groupCode", parsed.getGroupCode());
        } catch (IllegalArgumentException e) {
            result.put("success", false);
            result.put("error", e.getMessage());
        } catch (Exception e) {
            result.put("success", false);
            result.put("error", "Java 源码解析失败: " + e.getMessage());
        }
        return result;
    }

    /**
     * 从扁平 JSON 顶层基本类型键值对提取常量，保留原始字段名。
     *
     * @param projectId 业务所属项目主键，空值表示全局
     * @param scope 全局或项目范围
     * @param jsonContent 来源JSON文本
     * @return 导入统计或解析错误
     */
    @Transactional
    public Map<String, Object> importConstantsFromJson(Long projectId, String scope, String jsonContent) {
        Map<String, Object> result = new HashMap<>();
        try {
            ParsedConstantGroup parsed = jsonSchemaParser.parseConstants(jsonContent);
            if (parsed == null || parsed.getConstants() == null || parsed.getConstants().isEmpty()) {
                result.put("success", false);
                result.put("error", "未能从 JSON 中解析出任何常量，请确保 JSON 格式正确且包含顶层基本类型键值对");
                return result;
            }
            int count = batchUpsertConstants(projectId, scope, parsed);
            result.put("success", true);
            result.put("constantCount", count);
            result.put("groupCode", parsed.getGroupCode());
        } catch (IllegalArgumentException e) {
            result.put("success", false);
            result.put("error", e.getMessage());
        } catch (Exception e) {
            result.put("success", false);
            result.put("error", "JSON 解析失败: " + e.getMessage());
        }
        return result;
    }

    /**
     * 按作用范围和原始编码批量写入常量，复用已存在的主键，无需旧常量组表。
     *
     * @param projectId 项目主键，零表示全局
     * @param scope 全局或项目范围
     * @param parsed 解析后的常量声明列表
     * @return 实际处理的常量数量
     */
    private int batchUpsertConstants(Long projectId, String scope, ParsedConstantGroup parsed) {
        int count = 0;
        int order = 0;
        for (ParsedConstant pc : parsed.getConstants()) {
            String val = pc.getConstValue();
            if (val == null) {
                throw new IllegalArgumentException("常量 [" + pc.getConstCode() + "] 缺少默认值");
            }
            val = ConstantValueCodec.normalize(pc.getConstType(), val);
            RuleVariable existing = getBaseMapper().selectOne(
                    new LambdaQueryWrapper<RuleVariable>()
                            .eq(RuleVariable::getScope, scope)
                            .eq(RuleVariable::getProjectId, projectId)
                            .eq(RuleVariable::getVarCode, pc.getConstCode()));
            if (existing != null) {
                existing.setVarType(pc.getConstType());
                existing.setVarSource("CONSTANT");
                existing.setDefaultValue(val);
                if (pc.getConstLabel() != null && !pc.getConstLabel().isEmpty()) {
                    existing.setVarLabel(pc.getConstLabel());
                }
                if (pc.getScriptName() != null && (existing.getScriptName() == null || existing.getScriptName().isEmpty())) {
                    existing.setScriptName(pc.getScriptName());
                }
                getBaseMapper().updateById(existing);
            } else {
                RuleVariable var = new RuleVariable();
                var.setProjectId(projectId);
                var.setScope(scope);
                var.setVarCode(pc.getConstCode());
                var.setVarLabel(pc.getConstLabel() != null ? pc.getConstLabel() : pc.getConstCode());
                var.setScriptName(pc.getScriptName() != null ? pc.getScriptName() : pc.getConstCode());
                var.setVarType(pc.getConstType());
                var.setVarSource("CONSTANT");
                var.setDefaultValue(val);
                var.setSortOrder(order);
                var.setStatus(1);
                getBaseMapper().insert(var);
            }
            count++;
            order++;
        }
        return count;
    }

    /**
     * 核对记录可修改后删除变量及其关联枚举选项。
     *
     * @param id 变量或常量主键
     */
    @Transactional
    public void deleteWithOptions(Long id) {
        SystemConstantPolicy.requireMutable(getById(id));
        removeById(id);
        LambdaQueryWrapper<RuleVariableOption> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(RuleVariableOption::getVariableId, id);
        optionMapper.delete(wrapper);
    }

    /**
     * 加载某一变量的枚举定义供编辑及输入选择。
     *
     * @param variableId 变量主键
     * @return 按配置顺序排列的变量选项
     */
    public List<RuleVariableOption> getOptions(Long variableId) {
        LambdaQueryWrapper<RuleVariableOption> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(RuleVariableOption::getVariableId, variableId)
               .orderByAsc(RuleVariableOption::getSortOrder);
        return optionMapper.selectList(wrapper);
    }

    /**
     * 在确认变量可修改后整体替换枚举，按提交顺序分配排序值。
     *
     * @param variableId 变量主键
     * @param options 需要保存的新选项集合
     */
    @Transactional
    public void saveOptions(Long variableId, List<RuleVariableOption> options) {
        SystemConstantPolicy.requireMutable(getById(variableId));
        LambdaQueryWrapper<RuleVariableOption> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(RuleVariableOption::getVariableId, variableId);
        optionMapper.delete(wrapper);

        if (options != null) {
            for (int i = 0; i < options.size(); i++) {
                RuleVariableOption opt = options.get(i);
                opt.setId(null);
                opt.setVariableId(variableId);
                opt.setSortOrder(i);
                optionMapper.insert(opt);
            }
        }
    }
}
