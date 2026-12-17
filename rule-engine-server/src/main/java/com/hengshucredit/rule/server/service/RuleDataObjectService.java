package com.hengshucredit.rule.server.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hengshucredit.rule.model.dto.ParsedField;
import com.hengshucredit.rule.model.dto.ParsedObject;
import com.hengshucredit.rule.server.governance.VersionedCatalogEntry;
import com.hengshucredit.rule.model.entity.RuleDataObject;
import com.hengshucredit.rule.model.entity.RuleDataObjectField;
import com.hengshucredit.rule.model.entity.RuleDataObjectFieldOption;
import com.hengshucredit.rule.model.entity.RuleProject;
import com.hengshucredit.rule.server.mapper.RuleDataObjectFieldMapper;
import com.hengshucredit.rule.server.mapper.RuleDataObjectFieldOptionMapper;
import com.hengshucredit.rule.server.mapper.RuleDataObjectMapper;
import com.hengshucredit.rule.server.mapper.RuleProjectMapper;
import com.hengshucredit.rule.server.service.parser.DdlTableParser;
import com.hengshucredit.rule.server.service.parser.JavaEntityParser;
import com.hengshucredit.rule.server.service.parser.JsonSchemaParser;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import jakarta.annotation.Resource;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

/** 维护数据对象及字段层级，处理字段引用、枚举和结构导入，保留原始业务字段名。 */
@Service
public class RuleDataObjectService extends ServiceImpl<RuleDataObjectMapper, RuleDataObject> {

    @Resource private com.hengshucredit.rule.server.mapper.GovernedResourceMapper governedResources;
    /** 作用域：全局 */
    public static final String SCOPE_GLOBAL = "GLOBAL";
    /** 作用域：项目级 */
    public static final String SCOPE_PROJECT = "PROJECT";

    @Resource
    private RuleDataObjectFieldMapper objectFieldMapper;

    @Resource
    private RuleDataObjectFieldOptionMapper objectFieldOptionMapper;

    @Resource
    private RuleProjectMapper projectMapper;

    @Resource
    private ProjectFilterService projectFilterService;

    @Resource
    private JavaEntityParser javaEntityParser;

    @Resource
    private JsonSchemaParser jsonSchemaParser;

    @Resource
    private DdlTableParser ddlTableParser;

    /**
     * 将对象字段转为与前端「变量行」一致的结构，并标记 {@code objectField=true}。
     *
     * @param f 对象下的字段实体
     * @return 供选择器使用且明确标记为对象字段的数据行
     */
    public static Map<String, Object> toVariableRow(RuleDataObjectField f) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", f.getId());
        m.put("projectId", f.getProjectId());
        m.put("scope", f.getScope());
        m.put("objectId", f.getObjectId());
        m.put("varCode", f.getVarCode());
        m.put("varLabel", f.getVarLabel());
        m.put("scriptName", f.getScriptName());
        m.put("varType", f.getVarType());
        m.put("mockRuleId", f.getMockRuleId());
        m.put("exampleCaseBinding", f.getExampleCaseBinding());
        m.put("exampleMode", f.getExampleMode());
        m.put("exampleValue", f.getExampleValue());
        m.put("sourcePath", f.getSourcePath());
        m.put("sourceConfig", f.getSourceConfig());
        m.put("refObjectCode", f.getRefObjectCode());
        m.put("refObjectId", f.getRefObjectId());
        m.put("refVariableId", f.getRefVariableId());
        m.put("referenceMode", f.getReferenceMode() == null ? "VALUE" : f.getReferenceMode());
        m.put("recordResult", Boolean.TRUE.equals(f.getRecordResult()));
        m.put("genericType", f.getGenericType());
        m.put("parentFieldId", f.getParentFieldId());
        m.put("varSource", "INPUT");
        m.put("sortOrder", f.getSortOrder());
        m.put("status", f.getStatus());
        m.put("objectField", Boolean.TRUE);
        m.put("refType", "DATA_OBJECT");
        return m;
    }

    /**
     * 从 DDL 解析表与列，再按原始名称建立数据对象和字段记录。
     *
     * @param projectId 当前业务所属项目主键
     * @param scope 全局或项目作用域
     * @param ddlSource 待解析的建表语句文本
     * @param objectType 数据对象的输入输出用途
     * @return 操作状态、对象与字段计数或解析错误
     */
    @Transactional
    public Map<String, Object> importFromDdl(Long projectId, String scope, String ddlSource, String objectType) {
        Map<String, Object> result = new HashMap<>();
        try {
            List<ParsedObject> parsed = ddlTableParser.parseCreateTables(ddlSource);
            if (parsed == null || parsed.isEmpty()) {
                result.put("success", false);
                result.put("error", "未能从 DDL 中解析出任何表结构，请检查 DDL 语法是否正确");
                return result;
            }
            int objectCount = 0;
            int varCount = 0;
            for (int i = 0; i < parsed.size(); i++) {
                ParsedObject po = parsed.get(i);
                String src = (i == 0) ? ddlSource : null;
                RuleDataObject obj = findOrCreateObject(projectId, scope, po.getObjectCode(), po.getScriptName(), objectType, "DDL", src);
                varCount += batchCreateFields(projectId, scope, obj.getId(), po, null, null);
                objectCount++;
            }
            result.put("success", true);
            result.put("objectCount", objectCount);
            result.put("variableCount", varCount);
        } catch (Exception e) {
            result.put("success", false);
            result.put("error", "DDL 解析失败: " + e.getMessage());
        }
        return result;
    }

    /**
     * 解析 Java 实体并保存对象和字段，随后补齐嵌套对象引用。
     *
     * @param projectId 当前业务所属项目主键
     * @param scope 全局或项目作用域
     * @param javaSource Java 实体的源代码文本
     * @param objectType 数据对象的输入输出用途
     * @return 导入结果及生成的对象、字段统计
     */
    @Transactional
    public Map<String, Object> importFromJava(Long projectId, String scope, String javaSource, String objectType) {
        Map<String, Object> result = new HashMap<>();
        try {
            List<ParsedObject> parsed = javaEntityParser.parseEntities(javaSource);
            if (parsed == null || parsed.isEmpty()) {
                result.put("success", false);
                result.put("error", "未能从 Java 源码中解析出任何类定义，请检查源码格式是否正确");
                return result;
            }
            int objectCount = 0;
            int varCount = 0;
            for (ParsedObject po : parsed) {
                RuleDataObject obj = findOrCreateObject(projectId, scope, po.getObjectCode(), po.getScriptName(), objectType, "JAVA", javaSource);
                varCount += batchCreateFields(projectId, scope, obj.getId(), po, null, null);
                objectCount++;
                for (ParsedObject nested : po.getNestedObjects()) {
                    RuleDataObject nestedObj = findOrCreateObject(projectId, scope, nested.getObjectCode(), nested.getScriptName(), objectType, "JAVA", null);
                    nestedObj.setParentObjectId(obj.getId());
                    updateById(nestedObj);
                    varCount += batchCreateFields(projectId, scope, nestedObj.getId(), nested, null, null);
                    objectCount++;
                }
            }
            result.put("success", true);
            result.put("objectCount", objectCount);
            result.put("variableCount", varCount);
        } catch (Exception e) {
            result.put("success", false);
            result.put("error", "Java 源码解析失败: " + e.getMessage());
        }
        return result;
    }

    /**
     * 根据 JSON 层级重建对象字段和父子主键关系。
     *
     * @param projectId 当前业务所属项目主键
     * @param scope 全局或项目作用域
     * @param jsonContent 保留原始键名的 JSON 文本
     * @param objectCode 保留原始命名的数据对象编码
     * @param objectType 数据对象的输入输出用途
     * @return 目标对象及字段导入情况
     */
    @Transactional
    public Map<String, Object> importFromJson(Long projectId, String scope, String jsonContent, String objectCode, String objectType) {
        Map<String, Object> result = new HashMap<>();
        try {
            ParsedObject parsed = jsonSchemaParser.parseObject(jsonContent, objectCode);
            if (parsed == null || parsed.getFields() == null || parsed.getFields().isEmpty()) {
                result.put("success", false);
                result.put("error", "未能从 JSON 中解析出任何字段，请确保 JSON 格式正确");
                return result;
            }
            RuleDataObject obj = findOrCreateObject(projectId, scope, objectCode, parsed.getScriptName(), objectType, "JSON", jsonContent);
            // JSON 导入：先清除该对象下所有旧字段，再按层级重建
            deleteAllFieldsByObjectId(obj.getId());
            int varCount = batchCreateFieldsRecursive(projectId, scope, obj.getId(), parsed.getFields(), null);

            result.put("success", true);
            result.put("objectCount", 1);
            result.put("variableCount", varCount);
        } catch (Exception e) {
            result.put("success", false);
            result.put("error", "JSON 解析失败: " + e.getMessage());
        }
        return result;
    }

    /**
     * 查询指定项目可用的对象，同时考虑可见全局对象。
     *
     * @param projectId 当前业务所属项目主键
     * @return 项目与全局数据对象集合
     */
    public List<RuleDataObject> listByProject(Long projectId) {
        LambdaQueryWrapper<RuleDataObject> wrapper = new LambdaQueryWrapper<>();
        wrapper.ne(RuleDataObject::getStatus, -1);
        if (projectId != null && projectId > 0) {
            // 同时查询全局数据对象和指定项目的数据对象
            wrapper.and(w -> w
                    .eq(RuleDataObject::getScope, SCOPE_GLOBAL)
                    .or()
                    .eq(RuleDataObject::getScope, SCOPE_PROJECT)
                    .eq(RuleDataObject::getProjectId, projectId)
            );
        } else {
            // 只查询全局数据对象
            wrapper.eq(RuleDataObject::getScope, SCOPE_GLOBAL);
        }
        wrapper.orderByDesc(RuleDataObject::getUpdateTime)
                .orderByDesc(RuleDataObject::getId);
        return list(wrapper);
    }

    /**
     * 仅读取指定项目自己维护的数据对象。
     *
     * @param projectId 当前业务所属项目主键
     * @return 该项目的非全局对象
     */
    public List<RuleDataObject> listByProjectOnly(Long projectId) {
        LambdaQueryWrapper<RuleDataObject> wrapper = new LambdaQueryWrapper<>();
        wrapper.ne(RuleDataObject::getStatus, -1);
        wrapper.eq(RuleDataObject::getProjectId, projectId)
               .eq(RuleDataObject::getScope, SCOPE_PROJECT)
               .orderByDesc(RuleDataObject::getUpdateTime)
               .orderByDesc(RuleDataObject::getId);
        return list(wrapper);
    }

    /**
     * 按全局作用域查询可用对象。
     *
     * @return 当前可见的全局对象集合
     */
    public List<RuleDataObject> listGlobalOnly() {
        LambdaQueryWrapper<RuleDataObject> wrapper = new LambdaQueryWrapper<>();
        wrapper.ne(RuleDataObject::getStatus, -1);
        wrapper.eq(RuleDataObject::getScope, SCOPE_GLOBAL)
               .orderByDesc(RuleDataObject::getUpdateTime)
               .orderByDesc(RuleDataObject::getId);
        return list(wrapper);
    }

    /**
     * 按项目、来源和对象编码筛选数据对象。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录条数
     * @param scope 全局或项目作用域
     * @param projectId 当前业务所属项目主键
     * @param projectCode 项目编码
     * @param projectName 项目名称筛选值
     * @param sourceType 当前对象的来源类型
     * @param objectCode 保留原始命名的数据对象编码
     * @return 匹配的对象页及总数
     */
    public IPage<RuleDataObject> pageList(int pageNum, int pageSize, String scope, Long projectId,
                                          String projectCode, String projectName, String sourceType,
                                          String objectCode) {
        LambdaQueryWrapper<RuleDataObject> wrapper = buildObjectQuery(scope, projectId, projectCode, projectName, sourceType, objectCode);
        wrapper.orderByDesc(RuleDataObject::getUpdateTime)
                .orderByDesc(RuleDataObject::getId);
        return page(new Page<>(pageNum, pageSize), wrapper);
    }

    /**
     * 为详情页读取单个对象并组装其字段信息。
     *
     * @param objectId 所属数据对象主键
     * @return 对象元数据及字段行，不存在时为空
     */
    public Map<String, Object> getObjectWithVariables(Long objectId) {
        RuleDataObject obj = getById(objectId);
        if (obj == null) return null;
        List<RuleDataObjectField> fields = objectFieldMapper.selectList(
                new LambdaQueryWrapper<RuleDataObjectField>()
                        .eq(RuleDataObjectField::getObjectId, objectId)
                        .orderByAsc(RuleDataObjectField::getSortOrder));
        List<Map<String, Object>> rows = fields.stream().map(RuleDataObjectService::toVariableRow).collect(Collectors.toList());

        List<RuleDataObject> children = list(new LambdaQueryWrapper<RuleDataObject>()
                .eq(RuleDataObject::getParentObjectId, objectId));

        Map<String, Object> result = new HashMap<>();
        result.put("object", obj);
        result.put("variables", rows);
        result.put("children", children);
        return result;
    }

    /**
     * 新增对象前检查项目归属、编码冲突及来源配置。
     *
     * @param entity 待持久化的数据对象定义
     * @return 数据对象是否保存成功
     */
    @Override
    public boolean save(RuleDataObject entity) {
        entity.setBuiltIn(false);
        // 确保 scope 有默认值
        if (entity.getScope() == null || entity.getScope().isEmpty()) {
            entity.setScope(SCOPE_PROJECT);
        }
        // upsert：先查是否存在，存在则更新，不存在则插入
        Long projectId = entity.getProjectId();
        // 归一化 projectId：GLOBAL 场景统一为 0
        Long normProjectId = (projectId == null || "GLOBAL".equals(entity.getScope())) ? 0L : projectId;
        entity.setProjectId(normProjectId);

        LambdaQueryWrapper<RuleDataObject> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(RuleDataObject::getScope, entity.getScope())
               .and(w -> {
                   if (normProjectId != null && normProjectId != 0L) {
                       w.eq(RuleDataObject::getProjectId, normProjectId);
                   } else {
                       w.and(inner -> inner.eq(RuleDataObject::getProjectId, 0L).or().isNull(RuleDataObject::getProjectId));
                   }
               })
               .eq(RuleDataObject::getObjectCode, entity.getObjectCode());
        RuleDataObject existing = getBaseMapper().selectOne(wrapper);
        if (existing != null) {
            entity.setId(existing.getId());
            return super.updateById(entity);
        }
        return super.save(entity);
    }

    /**
     * 按主键更新对象并检查其业务作用域与现有记录。
     *
     * @param entity 待持久化的数据对象定义
     * @return 数据对象是否更新成功
     */
    @Override
    public boolean updateById(RuleDataObject entity) {
        if (entity != null && entity.getId() != null && entity.getScope() != null) {
            RuleDataObject existing = getById(entity.getId());
            if (existing != null && !Objects.equals(existing.getScope(), entity.getScope())) {
                if (SCOPE_PROJECT.equals(existing.getScope()) && SCOPE_GLOBAL.equals(entity.getScope())) {
                    throw new IllegalArgumentException("请使用“转为全局”操作转换数据对象");
                }
                throw new IllegalArgumentException("数据对象作用范围不支持直接修改");
            }
        }
        return super.updateById(entity);
    }

    /**
     * 将项目级数据对象及其所属字段转为全局，保留对象和字段的原始编码。
     *
     * @param objectId 所属数据对象主键
     */
    @Transactional
    public void toGlobal(Long objectId) {
        RuleDataObject object = getById(objectId);
        if (object == null) {
            throw new IllegalArgumentException("数据对象不存在");
        }
        if (SCOPE_GLOBAL.equals(object.getScope())) {
            throw new IllegalArgumentException("该数据对象已是全局数据对象，无需转换");
        }
        long conflicts = count(new LambdaQueryWrapper<RuleDataObject>()
                .eq(RuleDataObject::getScope, SCOPE_GLOBAL)
                .eq(RuleDataObject::getObjectCode, object.getObjectCode())
                .ne(RuleDataObject::getId, objectId));
        if (conflicts > 0) {
            throw new IllegalArgumentException("数据对象编码「" + object.getObjectCode() + "」已被其他全局数据对象使用");
        }

        List<RuleDataObjectField> fields = objectFieldMapper.selectList(
                new LambdaQueryWrapper<RuleDataObjectField>()
                        .eq(RuleDataObjectField::getObjectId, objectId));
        validateGlobalDependencies(object, fields);

        LocalDateTime now = LocalDateTime.now();
        int updated = getBaseMapper().update(null, new LambdaUpdateWrapper<RuleDataObject>()
                .eq(RuleDataObject::getId, objectId)
                .eq(RuleDataObject::getScope, SCOPE_PROJECT)
                .set(RuleDataObject::getScope, SCOPE_GLOBAL)
                .set(RuleDataObject::getProjectId, 0L)
                .set(RuleDataObject::getUpdateTime, now));
        if (updated != 1) {
            throw new IllegalArgumentException("数据对象状态已变化，请刷新后重试");
        }
        objectFieldMapper.update(null, new LambdaUpdateWrapper<RuleDataObjectField>()
                .eq(RuleDataObjectField::getObjectId, objectId)
                .set(RuleDataObjectField::getScope, SCOPE_GLOBAL)
                .set(RuleDataObjectField::getProjectId, 0L)
                .set(RuleDataObjectField::getUpdateTime, now));
    }

    /**
     * 转为全局对象前核对引用对象和字段依赖，存在项目专属引用时拒绝转换。
     *
     * @param object 即将转换的数据对象
     * @param fields 对象下的待处理字段
     */
    private void validateGlobalDependencies(RuleDataObject object, List<RuleDataObjectField> fields) {
        Set<String> errors = new LinkedHashSet<>();
        validateReferencedObject(errors, "父对象", object.getParentObjectId(), object.getId());
        for (RuleDataObjectField field : fields) {
            String fieldName = field.getVarLabel() != null && !field.getVarLabel().isEmpty()
                    ? field.getVarLabel() : field.getVarCode();
            if (field.getRefObjectId() != null) {
                validateReferencedObject(errors, "字段「" + fieldName + "」", field.getRefObjectId(), object.getId());
            } else if (field.getRefObjectCode() != null && !field.getRefObjectCode().isEmpty()) {
                errors.add("字段「" + fieldName + "」引用对象未关联资源 ID");
            }
        }
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException("数据对象转全局失败：" + String.join("；", errors));
        }
    }

    /**
     * 检查单个对象引用是否适用于全局范围，当前转换目标按自身处理。
     *
     * @param errors 保存不兼容引用的说明
     * @param section 提示中定位引用所在的配置位置
     * @param referencedId 被引用对象主键
     * @param convertingId 正在转为全局的对象主键
     */
    private void validateReferencedObject(Set<String> errors, String section, Long referencedId, Long convertingId) {
        if (referencedId == null || referencedId.equals(convertingId)) return;
        RuleDataObject referenced = getById(referencedId);
        if (referenced == null || !SCOPE_GLOBAL.equals(referenced.getScope())) {
            errors.add(section + "引用的对象不是全局资源：DATA_OBJECT:" + referencedId);
        }
    }

    /**
     * 删除对象并清理直属字段与枚举选项，避免遗留无所属记录。
     *
     * @param objectId 所属数据对象主键
     */
    @Transactional
    public void deleteWithVariables(Long objectId) {
        List<RuleDataObjectField> fields = objectFieldMapper.selectList(
                new LambdaQueryWrapper<RuleDataObjectField>().eq(RuleDataObjectField::getObjectId, objectId));
        for (RuleDataObjectField f : fields) {
            objectFieldOptionMapper.delete(new LambdaQueryWrapper<RuleDataObjectFieldOption>()
                    .eq(RuleDataObjectFieldOption::getFieldId, f.getId()));
        }
        objectFieldMapper.delete(new LambdaQueryWrapper<RuleDataObjectField>().eq(RuleDataObjectField::getObjectId, objectId));

        List<RuleDataObject> children = list(new LambdaQueryWrapper<RuleDataObject>()
                .eq(RuleDataObject::getParentObjectId, objectId));
        for (RuleDataObject child : children) {
            deleteWithVariables(child.getId());
        }
        removeById(objectId);
    }

    /**
     * 按对象主键修改其输入输出用途。
     *
     * @param id 数据对象主键
     * @param objectType 数据对象的输入输出用途
     */
    public void updateObjectType(Long id, String objectType) {
        RuleDataObject obj = getById(id);
        if (obj != null) {
            obj.setObjectType(objectType);
            updateById(obj);
        }
    }

    /**
     * 修改数据对象的脚本引用名，保留原对象编码。
     *
     * @param id 数据对象主键
     * @param scriptName 脚本中使用的引用名称
     */
    public void updateScriptName(Long id, String scriptName) {
        RuleDataObject obj = getById(id);
        if (obj != null) {
            obj.setScriptName(scriptName);
            updateById(obj);
        }
    }

    /**
     * 组装项目与全局对象的字段树及对象主键索引，供选择器解析引用。
     *
     * @param projectId 当前业务所属项目主键
     * @return 树形字段以及按对象主键查找编码的映射
     */
    @Transactional
    public Map<String, Object> getVariableTree(Long projectId) {
        List<RuleDataObject> objects = listByProject(projectId);
        materializeJsonFieldsIfMissing(objects);
        List<RuleDataObjectField> allFields = collectFieldsByProject(projectId);
        Map<String, Object> result = new HashMap<>();
        result.put("tree", buildVariableTree(objects, allFields));
        result.put("objectIdMap", buildObjectIdMap(objects));
        return result;
    }

    /**
     * 在未选定项目时加载全部可见对象的字段树。
     *
     * @return 跨项目的对象树和标识索引
     */
    @Transactional
    public Map<String, Object> getVariableTreeAll() {
        return getVariableTreeAll(null, null, null, null, null, null);
    }

    /**
     * 根据项目与来源筛选对象，按需补齐旧 JSON 字段后构建目录。
     *
     * @param scope 全局或项目作用域
     * @param projectId 当前业务所属项目主键
     * @param projectCode 项目编码
     * @param projectName 项目名称筛选值
     * @param sourceType 当前对象的来源类型
     * @param objectCode 保留原始命名的数据对象编码
     * @return 符合筛选条件的对象树和主键索引
     */
    @Transactional
    public Map<String, Object> getVariableTreeAll(String scope, Long projectId, String projectCode,
                                                  String projectName, String sourceType, String objectCode) {
        List<RuleDataObject> objects = getBaseMapper().selectList(
                buildObjectQuery(scope, projectId, projectCode, projectName, sourceType, objectCode)
                        .orderByDesc(RuleDataObject::getUpdateTime)
                        .orderByDesc(RuleDataObject::getId));
        materializeJsonFieldsIfMissing(objects);
        List<Long> objectIds = objects.stream()
                .map(RuleDataObject::getId)
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
        List<RuleDataObjectField> allFields = objectIds.isEmpty()
                ? Collections.emptyList()
                : objectFieldMapper.selectList(
                        new LambdaQueryWrapper<RuleDataObjectField>()
                                .in(RuleDataObjectField::getObjectId, objectIds)
                                .orderByAsc(RuleDataObjectField::getProjectId)
                                .orderByAsc(RuleDataObjectField::getSortOrder));
        Map<String, Object> result = new HashMap<>();
        result.put("tree", buildVariableTree(objects, allFields));
        result.put("objectIdMap", buildObjectIdMap(objects));
        return result;
    }

    /**
     * 组合对象查询使用的作用域、项目、来源和编码条件。
     *
     * @param scope 全局或项目作用域
     * @param projectId 当前业务所属项目主键
     * @param projectCode 项目编码
     * @param projectName 项目名称筛选值
     * @param sourceType 当前对象的来源类型
     * @param objectCode 保留原始命名的数据对象编码
     * @return 可供分页与整树查询共用的查询条件
     */
    private LambdaQueryWrapper<RuleDataObject> buildObjectQuery(String scope, Long projectId,
                                                               String projectCode, String projectName,
                                                               String sourceType, String objectCode) {
        ProjectFilterService.ProjectMatches projectMatches = null;
        if ((projectCode != null && !projectCode.isEmpty())
                || (projectName != null && !projectName.isEmpty())) {
            projectMatches = projectFilterService.resolve(projectCode, projectName);
        }
        LambdaQueryWrapper<RuleDataObject> wrapper = new LambdaQueryWrapper<>();
        wrapper.ne(RuleDataObject::getStatus, -1);
        if (scope != null && !scope.isEmpty()) {
            wrapper.eq(RuleDataObject::getScope, scope);
        }
        if (projectId != null && projectId > 0) {
            if (scope == null || scope.isEmpty()) {
                wrapper.and(w -> w.eq(RuleDataObject::getScope, SCOPE_GLOBAL)
                        .or()
                        .eq(RuleDataObject::getScope, SCOPE_PROJECT)
                        .eq(RuleDataObject::getProjectId, projectId));
            } else if (SCOPE_PROJECT.equals(scope)) {
                wrapper.eq(RuleDataObject::getProjectId, projectId);
            }
        }
        if (projectMatches != null) {
            if (projectMatches.isEmpty()) {
                wrapper.eq(RuleDataObject::getId, -1L);
            } else {
                wrapper.eq(RuleDataObject::getScope, SCOPE_PROJECT)
                        .in(RuleDataObject::getProjectId, projectMatches.getProjectIds());
            }
        }
        if (sourceType != null && !sourceType.isEmpty()) {
            wrapper.eq(RuleDataObject::getSourceType, sourceType);
        }
        if (objectCode != null && !objectCode.isEmpty()) {
            wrapper.like(RuleDataObject::getObjectCode, objectCode);
        }
        return wrapper;
    }

    /**
     * 对有 JSON 来源但没有字段行的存量对象按需补建字段，使选择器能够返回可持久化的字段主键。
     *
     * @param objects 当前可见的数据对象集合
     */
    private void materializeJsonFieldsIfMissing(List<RuleDataObject> objects) {
        if (objects == null || objects.isEmpty()) return;
        for (RuleDataObject obj : objects) {
            if (obj == null || obj.getId() == null) continue;
            String sourceType = obj.getSourceType();
            String sourceContent = obj.getSourceContent();
            if (!"JSON".equalsIgnoreCase(sourceType) || sourceContent == null || sourceContent.trim().isEmpty()) {
                continue;
            }
            Long count = objectFieldMapper.selectCount(
                    new LambdaQueryWrapper<RuleDataObjectField>()
                            .eq(RuleDataObjectField::getObjectId, obj.getId()));
            if (count != null && count > 0) continue;
            try {
                ParsedObject parsed = jsonSchemaParser.parseObject(sourceContent, obj.getObjectCode());
                if (parsed != null && parsed.getFields() != null && !parsed.getFields().isEmpty()) {
                    batchCreateFieldsRecursive(obj.getProjectId(), obj.getScope(), obj.getId(), parsed.getFields(), null);
                }
            } catch (Exception ignored) {
                // Keep the tree endpoint tolerant; invalid sourceContent should not break the page.
            }
        }
    }

    /**
     * 以对象主键建立只读展示索引，供界面按 refObjectId 显示关联对象。
     *
     * @param objects 当前可见的数据对象集合
     * @return 对象主键到原始对象编码的映射
     */
    private Map<Long, String> buildObjectIdMap(List<RuleDataObject> objects) {
        return objects.stream().collect(Collectors.toMap(RuleDataObject::getId, RuleDataObject::getObjectCode));
    }

    /**
     * 读取指定项目和全局范围内的对象字段。
     *
     * @param projectId 当前业务所属项目主键
     * @return 供构造字段树使用的可见字段列表
     */
    private List<RuleDataObjectField> collectFieldsByProject(Long projectId) {
        List<RuleDataObjectField> allFields = new ArrayList<>();
        if (projectId != null && projectId > 0) {
            List<RuleDataObjectField> projectFields = objectFieldMapper.selectList(
                    new LambdaQueryWrapper<RuleDataObjectField>()
                            .eq(RuleDataObjectField::getScope, SCOPE_PROJECT)
                            .eq(RuleDataObjectField::getProjectId, projectId)
                            .orderByAsc(RuleDataObjectField::getSortOrder));
            List<RuleDataObjectField> globalFields = objectFieldMapper.selectList(
                    new LambdaQueryWrapper<RuleDataObjectField>()
                            .eq(RuleDataObjectField::getScope, SCOPE_GLOBAL)
                            .orderByAsc(RuleDataObjectField::getSortOrder));
            allFields.addAll(projectFields);
            allFields.addAll(globalFields);
        } else {
            allFields = objectFieldMapper.selectList(
                    new LambdaQueryWrapper<RuleDataObjectField>()
                            .eq(RuleDataObjectField::getScope, SCOPE_GLOBAL)
                            .orderByAsc(RuleDataObjectField::getSortOrder));
        }
        return allFields;
    }

    /**
     * 按对象主键归集字段，同时提供可逐层展开的 variables 与兼容选择器的 flatVariables。保留叶子字段名，用完整脚本路径表示嵌套访问。
     *
     * @param objects 当前可见的数据对象集合
     * @param allFields 待按归属对象分组的全部字段
     * @return 包含对象信息、嵌套字段和扁平字段的节点列表
     */
    private List<Map<String, Object>> buildVariableTree(List<RuleDataObject> objects, List<RuleDataObjectField> allFields) {
        Map<Long, List<RuleDataObjectField>> byObject = allFields.stream()
                .collect(Collectors.groupingBy(RuleDataObjectField::getObjectId));

        if (objects.isEmpty()) return List.of();
        var versions = governedResources.productionVersions("DATA_OBJECT", objects.stream().map(RuleDataObject::getId).toList());
        List<Map<String, Object>> tree = new ArrayList<>();
        for (RuleDataObject obj : objects) {
            Map<String, Object> node = new HashMap<>();
            node.put("object", new VersionedCatalogEntry<>(obj, versions.get(obj.getId())));
            String objScriptName = obj.getScriptName();
            List<Map<String, Object>> vars = buildNestedVariableRows(byObject.getOrDefault(obj.getId(), Collections.emptyList()), objScriptName);
            node.put("variables", vars);
            node.put("flatVariables", flattenRows(vars));
            tree.add(node);
        }
        return tree;
    }

    /**
     * 按父字段主键组织字段树，无可对应父行时保留在顶层。
     *
     * @param fields 对象下的待处理字段
     * @param objScriptName 所属对象在脚本中的引用名
     * @return 展开子字段所需的根节点列表
     */
    private static List<Map<String, Object>> buildNestedVariableRows(List<RuleDataObjectField> fields, String objScriptName) {
        if (fields == null || fields.isEmpty()) {
            return Collections.emptyList();
        }
        List<RuleDataObjectField> sorted = new ArrayList<>(fields);
        sorted.sort(Comparator
                .comparing((RuleDataObjectField f) -> f.getSortOrder() == null ? 0 : f.getSortOrder())
                .thenComparing(f -> f.getId() == null ? 0L : f.getId()));

        var fieldsById = DataObjectScriptPath.index(sorted);
        Map<Long, Map<String, Object>> rowById = new LinkedHashMap<>();
        Map<Long, List<Map<String, Object>>> childrenByParent = new HashMap<>();
        for (RuleDataObjectField field : sorted) {
            Map<String, Object> row = toVariableRow(field);
            row.put("originalScriptName", field.getScriptName());
            row.put("scriptName", DataObjectScriptPath.resolve(objScriptName, field, fieldsById::get));
            normalizeObjectFieldDisplay(row, objScriptName);
            rowById.put(field.getId(), row);
            if (field.getParentFieldId() != null) {
                childrenByParent.computeIfAbsent(field.getParentFieldId(), k -> new ArrayList<>()).add(row);
            }
        }

        List<Map<String, Object>> roots = new ArrayList<>();
        for (RuleDataObjectField field : sorted) {
            Map<String, Object> row = rowById.get(field.getId());
            List<Map<String, Object>> children = childrenByParent.get(field.getId());
            if (children != null && !children.isEmpty()) {
                row.put("children", children);
            }
            Long parentId = field.getParentFieldId();
            if (parentId == null || !rowById.containsKey(parentId)) {
                roots.add(row);
            }
        }
        return roots;
    }

    /**
     * 仅在旧字段编码与完整脚本路径一致时简化显示名称，保留原始持久化内容。
     *
     * @param row 供界面展示的可变字段行
     * @param objScriptName 所属对象在脚本中的引用名
     */
    private static void normalizeObjectFieldDisplay(Map<String, Object> row, String objScriptName) {
        String oldCode = (String) row.get("varCode");
        if (oldCode == null || !oldCode.contains(".") || !oldCode.equals(row.get("originalScriptName"))
                || objScriptName == null || !oldCode.startsWith(objScriptName + ".")) return;
        String displayCode = leafName(oldCode);
        row.put("varCode", displayCode);

        String label = (String) row.get("varLabel");
        if (label == null || label.trim().isEmpty()
                || label.equals(oldCode)) {
            row.put("varLabel", displayCode);
        }
    }

    /**
     * 取出点分隔对象路径的末级名称。
     *
     * @param value 待显示的字段路径
     * @return 最后一段名称，null 原样保留
     */
    private static String leafName(String value) {
        if (value == null) return null;
        String text = value.trim();
        if (text.isEmpty()) return text;
        int idx = text.lastIndexOf('.');
        return idx >= 0 ? text.substring(idx + 1) : text;
    }

    /**
     * 以父行在前的顺序展开字段树。
     *
     * @param rows 按嵌套关系组织的字段行
     * @return 包含各级字段的线性列表
     */
    private static List<Map<String, Object>> flattenRows(List<Map<String, Object>> rows) {
        List<Map<String, Object>> flat = new ArrayList<>();
        flattenRows(rows, flat);
        return flat;
    }

    /**
     * 递归访问下级字段并追加到同一输出列表。
     *
     * @param rows 按嵌套关系组织的字段行
     * @param flat 接收当前字段及其后代的列表
     */
    @SuppressWarnings("unchecked")
    private static void flattenRows(List<Map<String, Object>> rows, List<Map<String, Object>> flat) {
        if (rows == null) return;
        for (Map<String, Object> row : rows) {
            flat.add(row);
            Object children = row.get("children");
            if (children instanceof List) {
                flattenRows((List<Map<String, Object>>) children, flat);
            }
        }
    }

    /**
     * 为对象新增直属字段，继承归属信息并核对父字段与变量引用。
     *
     * @param objectId 所属数据对象主键
     * @param field 当前处理的字段定义
     * @return 保存后的对象字段
     */
    @Transactional
    public RuleDataObjectField createObjectField(Long objectId, RuleDataObjectField field) {
        RuleDataObject obj = getById(objectId);
        if (obj == null) throw new IllegalArgumentException("数据对象不存在");
        field.setId(null);
        field.setProjectId(obj.getProjectId());
        field.setScope(obj.getScope());
        field.setObjectId(objectId);
        if (field.getScriptName() == null || field.getScriptName().isEmpty()) {
            field.setScriptName(field.getVarCode());
        }
        field.setStatus(1);
        if (field.getSortOrder() == null) {
            List<RuleDataObjectField> tail = objectFieldMapper.selectList(
                    new LambdaQueryWrapper<RuleDataObjectField>()
                            .eq(RuleDataObjectField::getObjectId, objectId)
                            .orderByDesc(RuleDataObjectField::getSortOrder)
                            .last("LIMIT 1"));
            int next = tail.isEmpty() ? 0 : tail.get(0).getSortOrder() + 1;
            field.setSortOrder(next);
        }
        objectFieldMapper.insert(field);
        return field;
    }

    /**
     * 按已有字段主键更新配置和引用关系。
     *
     * @param field 当前处理的字段定义
     */
    @Transactional
    public void updateObjectField(RuleDataObjectField field) {
        objectFieldMapper.updateById(field);
    }

    /**
     * 清除字段枚举项后删除目标字段。
     *
     * @param fieldId 数据对象字段主键
     */
    @Transactional
    public void deleteObjectField(Long fieldId) {
        List<RuleDataObjectField> children = objectFieldMapper.selectList(
                new LambdaQueryWrapper<RuleDataObjectField>().eq(RuleDataObjectField::getParentFieldId, fieldId));
        for (RuleDataObjectField child : children) {
            deleteObjectField(child.getId());
        }
        objectFieldOptionMapper.delete(new LambdaQueryWrapper<RuleDataObjectFieldOption>()
                .eq(RuleDataObjectFieldOption::getFieldId, fieldId));
        objectFieldMapper.deleteById(fieldId);
    }

    /**
     * JSON 重建前删除指定对象直属字段与选项，保留其他子对象独立维护的字段。
     *
     * @param objectId 所属数据对象主键
     */
    private void deleteAllFieldsByObjectId(Long objectId) {
        // 先删枚举选项
        List<RuleDataObjectField> fields = objectFieldMapper.selectList(
                new LambdaQueryWrapper<RuleDataObjectField>().eq(RuleDataObjectField::getObjectId, objectId));
        for (RuleDataObjectField f : fields) {
            objectFieldOptionMapper.delete(new LambdaQueryWrapper<RuleDataObjectFieldOption>()
                    .eq(RuleDataObjectFieldOption::getFieldId, f.getId()));
        }
        objectFieldMapper.delete(new LambdaQueryWrapper<RuleDataObjectField>()
                .eq(RuleDataObjectField::getObjectId, objectId));
    }

    /**
     * 按字段主键和显示顺序加载合法枚举值。
     *
     * @param fieldId 数据对象字段主键
     * @return 对象字段的候选值与标签
     */
    public List<RuleDataObjectFieldOption> getFieldOptions(Long fieldId) {
        return objectFieldOptionMapper.selectList(
                new LambdaQueryWrapper<RuleDataObjectFieldOption>()
                        .eq(RuleDataObjectFieldOption::getFieldId, fieldId)
                        .orderByAsc(RuleDataObjectFieldOption::getSortOrder));
    }

    /**
     * 按字段替换枚举选项并绑定目标主键。
     *
     * @param fieldId 数据对象字段主键
     * @param options 按目标展示顺序提交的新选项
     */
    @Transactional
    public void saveFieldOptions(Long fieldId, List<RuleDataObjectFieldOption> options) {
        objectFieldOptionMapper.delete(new LambdaQueryWrapper<RuleDataObjectFieldOption>()
                .eq(RuleDataObjectFieldOption::getFieldId, fieldId));
        if (options != null) {
            for (int i = 0; i < options.size(); i++) {
                RuleDataObjectFieldOption opt = options.get(i);
                opt.setId(null);
                opt.setFieldId(fieldId);
                opt.setSortOrder(i);
                objectFieldOptionMapper.insert(opt);
            }
        }
    }

    /**
     * 导入时在指定作用域查找目标对象，复用现有定义或新建记录，按需更新来源。
     *
     * @param projectId 当前业务所属项目主键
     * @param scope 全局或项目作用域
     * @param objectCode 保留原始命名的数据对象编码
     * @param scriptName 脚本中使用的引用名称
     * @param objectType 数据对象的输入输出用途
     * @param sourceType 当前对象的来源类型
     * @param sourceContent 保留供后续重建的来源文本
     * @return 可继续绑定字段的持久化对象
     */
    private RuleDataObject findOrCreateObject(Long projectId, String scope, String objectCode, String scriptName, String objectType, String sourceType, String sourceContent) {
        // GLOBAL 场景下 projectId 可能传 null，但数据库中存的是 0，需要兼容处理
        LambdaQueryWrapper<RuleDataObject> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(RuleDataObject::getScope, scope)
               .and(w -> {
                   if (projectId != null && projectId != 0L) {
                       w.eq(RuleDataObject::getProjectId, projectId);
                   } else {
                       // null 和 0 都视为全局
                       w.and(inner -> inner.eq(RuleDataObject::getProjectId, 0L).or().isNull(RuleDataObject::getProjectId));
                   }
               })
               .eq(RuleDataObject::getObjectCode, objectCode);
        RuleDataObject existing = getOne(wrapper, false);
        if (existing != null) {
            existing.setObjectType(objectType);
            existing.setSourceType(sourceType);
            if (sourceContent != null) existing.setSourceContent(sourceContent);
            if (scriptName != null && existing.getScriptName() == null) existing.setScriptName(scriptName);
            updateById(existing);
            return existing;
        }
        RuleDataObject obj = new RuleDataObject();
        obj.setProjectId(projectId);
        obj.setScope(scope);
        obj.setObjectCode(objectCode);
        obj.setObjectLabel(objectCode);
        obj.setScriptName(scriptName != null ? scriptName : objectCode);
        obj.setObjectType(objectType);
        obj.setSourceType(sourceType);
        obj.setSourceContent(sourceContent);
        obj.setStatus(1);
        save(obj);
        return obj;
    }

        /**
     * 按解析出的字段清单批量创建或更新对象字段，Java 和 DDL 顶层字段没有父字段。
     *
     * @param projectId 当前业务所属项目主键
     * @param scope 全局或项目作用域
     * @param objectId 所属数据对象主键
     * @param parsed 包含原始字段名称的解析对象
     * @param parentFieldId 可选的已落库父字段主键
     * @param objectCodeToId 导入解析阶段使用的对象编码与主键对照
     * @return 本次处理的字段数
     */
    private int batchCreateFields(Long projectId, String scope, Long objectId, ParsedObject parsed, Long parentFieldId, Map<String, Long> objectCodeToId) {
        int count = 0;
        int order = 0;
        Long normProjectId = (projectId == null || projectId == 0L) ? 0L : projectId;
        for (ParsedField field : parsed.getFields()) {
            String varCode = field.getFieldName();
            LambdaQueryWrapper<RuleDataObjectField> existWrapper = new LambdaQueryWrapper<>();
            existWrapper.eq(RuleDataObjectField::getObjectId, objectId)
                        .eq(RuleDataObjectField::getVarCode, varCode);
            if (parentFieldId == null) {
                existWrapper.isNull(RuleDataObjectField::getParentFieldId);
            } else {
                existWrapper.eq(RuleDataObjectField::getParentFieldId, parentFieldId);
            }
            RuleDataObjectField existing = objectFieldMapper.selectOne(existWrapper);

            Long resolvedRefObjectId = resolveRefObjectId(field.getRefObjectCode(), field.getRefObjectId(), scope, normProjectId, objectCodeToId);

            if (existing != null) {
                existing.setVarType(field.getVarType());
                existing.setParentFieldId(parentFieldId);
                existing.setRefObjectCode(field.getRefObjectCode());
                existing.setRefObjectId(resolvedRefObjectId);
                if (field.getFieldLabel() != null && !field.getFieldLabel().isEmpty()) {
                    existing.setVarLabel(field.getFieldLabel());
                }
                if (field.getScriptName() != null && existing.getScriptName() == null) {
                    existing.setScriptName(field.getScriptName());
                }
                objectFieldMapper.updateById(existing);
            } else {
                RuleDataObjectField f = new RuleDataObjectField();
                f.setProjectId(normProjectId);
                f.setScope(scope);
                f.setObjectId(objectId);
                f.setVarCode(varCode);
                f.setVarLabel(field.getFieldLabel() != null ? field.getFieldLabel() : varCode);
                f.setScriptName(field.getScriptName() != null ? field.getScriptName() : varCode);
                f.setVarType(field.getVarType());
                f.setRefObjectCode(field.getRefObjectCode());
                f.setRefObjectId(resolvedRefObjectId);
                f.setParentFieldId(parentFieldId);
                f.setSortOrder(order);
                f.setStatus(1);
                objectFieldMapper.insert(f);
            }
            count++;
            order++;
        }
        return count;
    }

    /**
     * 按层级递归写入字段列表。
     * 通过 ParsedField.parentFieldId 确定父子关系——当遇到 OBJECT/LIST 字段时，
     * 先将其插入数据库获取真实 ID，再递归处理其子字段。
     *
     * @param projectId   项目 ID
     * @param scope      作用域
     * @param objectId    所属数据对象 ID
     * @param fields      待写入的字段列表（来自 ParsedObject.fields）
     * @param parentTempId 父字段解析期临时 ID（顶层为 null）
     * @return 写入的字段总数（含所有层级）
     */
    private int batchCreateFieldsRecursive(Long projectId, String scope, Long objectId,
                                           List<ParsedField> fields, Long parentTempId) {
        return batchCreateFieldsRecursive(projectId, scope, objectId, fields, parentTempId, null);
    }

    /**
     * 逐层将临时父字段关系映射为已插入记录的实际主键，重建 JSON 嵌套结构。
     *
     * @param projectId 当前业务所属项目主键
     * @param scope 全局或项目作用域
     * @param objectId 所属数据对象主键
     * @param fields 对象下的待处理字段
     * @param parentTempId 导入预览中的父字段临时主键
     * @param parentDbId 当前层父字段已取得的数据库主键
     * @return 包括下级字段在内的处理数量
     */
    private int batchCreateFieldsRecursive(Long projectId, String scope, Long objectId,
                                           List<ParsedField> fields, Long parentTempId, Long parentDbId) {
        Long normProjectId = (projectId == null || projectId == 0L) ? 0L : projectId;
        int order = 0;
        int count = 0;

        for (ParsedField field : fields) {
            // 只处理当前层级的字段（parentFieldId 匹配）
            if (!java.util.Objects.equals(field.getParentFieldId(), parentTempId)) {
                continue;
            }

            RuleDataObjectField f = new RuleDataObjectField();
            f.setProjectId(normProjectId);
            f.setScope(scope);
            f.setObjectId(objectId);
            f.setVarCode(field.getFieldName());
            f.setVarLabel(field.getFieldLabel() != null && !field.getFieldLabel().isEmpty() ? field.getFieldLabel() : field.getFieldName());
            f.setScriptName(field.getScriptName() != null ? field.getScriptName() : field.getFieldName());
            f.setVarType(field.getVarType());
            f.setRefObjectCode(field.getRefObjectCode());
            f.setRefObjectId(field.getRefObjectId());
            f.setGenericType(field.getGenericType());
            f.setParentFieldId(parentDbId);
            f.setSortOrder(order);
            f.setStatus(1);
            objectFieldMapper.insert(f);

            // 若是 OBJECT/LIST 类型，先写入当前字段，再递归写入子字段
            if ("OBJECT".equals(field.getVarType()) || "LIST".equals(field.getVarType())) {
                count += batchCreateFieldsRecursive(projectId, scope, objectId, fields, field.getTempId(), f.getId());
            }

            order++;
            count++;
        }
        return count;
    }

    /**
     * 铁律四：解析字段的引用对象 ID。
     * 优先级：refObjectId（已设置） > refObjectCode（需查询/创建目标对象）
     *
     * @param refObjectCode  字段中记录的引用对象编码
     * @param refObjectId    字段中记录的引用对象 ID（可能已由解析器设置）
     * @param scope          作用域
     * @param normProjectId  归一化的项目 ID
     * @param objectCodeToId 可选的缓存映射（避免重复查询）
     * @return 解析后的 refObjectId，找不到时返回 null
     */
    private Long resolveRefObjectId(String refObjectCode, Long refObjectId, String scope, Long normProjectId, Map<String, Long> objectCodeToId) {
        // 已有 ID 直接返回
        if (refObjectId != null && refObjectId > 0) {
            return refObjectId;
        }
        if (refObjectCode == null || refObjectCode.isEmpty()) {
            return null;
        }
        // 尝试从缓存获取
        if (objectCodeToId != null && objectCodeToId.containsKey(refObjectCode)) {
            return objectCodeToId.get(refObjectCode);
        }
        // 查询目标对象
        LambdaQueryWrapper<RuleDataObject> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(RuleDataObject::getScope, scope)
               .eq(RuleDataObject::getProjectId, normProjectId)
               .eq(RuleDataObject::getObjectCode, refObjectCode);
        RuleDataObject target = getOne(wrapper, false);
        if (target != null) {
            if (objectCodeToId != null) {
                objectCodeToId.put(refObjectCode, target.getId());
            }
            return target.getId();
        }
        return null;
    }

    /**
     * 在导入阶段为已有的对象编码引用补齐稳定主键，缺失的引用对象按作用域创建后再回填。
     *
     * @param objectId 所属数据对象主键
     * @param scope 全局或项目作用域
     * @param projectId 当前业务所属项目主键
     */
    private void resolveRefObjectIds(Long objectId, String scope, Long projectId) {
        Long normProjectId = (projectId == null || projectId == 0L) ? 0L : projectId;

        // 查询所有 varType 为 OBJECT/LIST 且有 refObjectCode 但无 refObjectId 的字段
        LambdaQueryWrapper<RuleDataObjectField> fieldWrapper = new LambdaQueryWrapper<>();
        fieldWrapper.eq(RuleDataObjectField::getObjectId, objectId)
                    .in(RuleDataObjectField::getVarType, "OBJECT", "LIST")
                    .isNotNull(RuleDataObjectField::getRefObjectCode)
                    .isNull(RuleDataObjectField::getRefObjectId);
        List<RuleDataObjectField> fieldsToResolve = objectFieldMapper.selectList(fieldWrapper);
        if (fieldsToResolve.isEmpty()) {
            return;
        }

        // 收集所有需要的目标对象编码
        Map<String, Long> objectCodeToId = new HashMap<>();
        for (RuleDataObjectField f : fieldsToResolve) {
            String code = f.getRefObjectCode();
            if (code != null && !code.isEmpty()) {
                LambdaQueryWrapper<RuleDataObject> objWrapper = new LambdaQueryWrapper<>();
                objWrapper.eq(RuleDataObject::getScope, scope)
                          .eq(RuleDataObject::getProjectId, normProjectId)
                          .eq(RuleDataObject::getObjectCode, code);
                RuleDataObject target = getOne(objWrapper, false);
                if (target != null) {
                    objectCodeToId.put(code, target.getId());
                } else {
                    // 铁律四：目标对象不存在时，按需创建（延迟创建，避免导入空对象）
                    RuleDataObject newObj = new RuleDataObject();
                    newObj.setProjectId(projectId);
                    newObj.setScope(scope);
                    newObj.setObjectCode(code);
                    newObj.setObjectLabel(code);
                    newObj.setScriptName(code);
                    newObj.setObjectType("INPUT");
                    newObj.setSourceType("JSON");
                    newObj.setStatus(1);
                    save(newObj);
                    objectCodeToId.put(code, newObj.getId());
                }
            }
        }

        // 更新字段的 refObjectId
        for (RuleDataObjectField f : fieldsToResolve) {
            Long resolvedId = objectCodeToId.get(f.getRefObjectCode());
            if (resolvedId != null) {
                f.setRefObjectId(resolvedId);
                objectFieldMapper.updateById(f);
            }
        }
    }
}
