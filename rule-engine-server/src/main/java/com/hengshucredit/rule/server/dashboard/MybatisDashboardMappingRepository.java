package com.hengshucredit.rule.server.dashboard;

import com.hengshucredit.rule.model.entity.RuleDataObject;
import com.hengshucredit.rule.model.entity.RuleDataObjectField;
import com.hengshucredit.rule.model.entity.RuleVariable;
import com.hengshucredit.rule.server.mapper.RuleDataObjectFieldMapper;
import com.hengshucredit.rule.server.mapper.RuleDataObjectMapper;
import com.hengshucredit.rule.server.mapper.RuleVariableMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.springframework.stereotype.Repository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.DuplicateKeyException;

import java.util.List;

/** 使用 MyBatis 读取看板配置、变量及其生产版本信息。 */
@Repository
public class MybatisDashboardMappingRepository
        implements DashboardMappingRepository {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.hengshucredit.rule.server.security.ConsoleDataPermissionHandler consoleDataScope;

    @jakarta.annotation.Resource private com.hengshucredit.rule.server.mapper.GovernedResourceMapper governedResources;

    /**
     * 读取目前可供看板使用的生效版本。
     *
     * @param type 用于选择处理分支的类型
     * @param ids 资源主键集合
     * @return 目前可供看板使用的生效版本
     */
    @Override
    public java.util.Map<Long, Integer> productionVersions(String type, List<Long> ids) {
        return governedResources.productionVersions(type, ids);
    }

    private final RuleVariableMapper variableMapper;
    private final RuleDataObjectFieldMapper dataObjectFieldMapper;
    private final RuleDataObjectMapper dataObjectMapper;
    private final JdbcTemplate jdbc;

    /**
     * 初始化MyBatis看板映射所需的协作组件。
     *
     * @param variableMapper 变量数据访问接口
     * @param dataObjectFieldMapper 数据对象字段数据访问接口
     * @param dataObjectMapper 数据对象数据访问接口
     * @param jdbc 在指定数据源上执行SQL的模板
     */
    public MybatisDashboardMappingRepository(
            RuleVariableMapper variableMapper,
            RuleDataObjectFieldMapper dataObjectFieldMapper,
            RuleDataObjectMapper dataObjectMapper, JdbcTemplate jdbc) {
        this.variableMapper = variableMapper;
        this.dataObjectFieldMapper = dataObjectFieldMapper;
        this.dataObjectMapper = dataObjectMapper;
        this.jdbc = jdbc;
    }

    /**
     * 按业务范围读取平台默认字段映射。
     *
     * @return 系统默认配置
     */
    @Override
    public SystemDefaults findSystemDefaults() {
        String sql = "SELECT mappings_json, version FROM rule_dashboard_default WHERE id = 1";
        var rows = jdbc.query(consoleDataScope == null ? sql : consoleDataScope.filterSql(sql),
                (rs, rowNum) -> new SystemDefaults(rs.getString(1), rs.getLong(2)));
        return rows.isEmpty() ? new SystemDefaults("{}", 0L) : rows.get(0);
    }

    /**
     * 持久化平台默认字段映射。
     *
     * @param mappingsJson 映射关系的JSON文本
     * @param version 需要定位的版本号
     * @param operator 当前操作人标识
     */
    @Override
    public void saveSystemDefaults(String mappingsJson, long version, String operator) {
        int updated;
        try {
            updated = version == 0L
                    ? jdbc.update("INSERT INTO rule_dashboard_default (id, mappings_json, version, update_by, update_time) VALUES (1, ?, 1, ?, CURRENT_TIMESTAMP)", mappingsJson, operator)
                    : jdbc.update("UPDATE rule_dashboard_default SET mappings_json = ?, version = version + 1, update_by = ?, update_time = CURRENT_TIMESTAMP WHERE id = 1 AND version = ?", mappingsJson, operator, version);
        } catch (DuplicateKeyException error) {
            throw new IllegalArgumentException("公共默认已被更新，请重新加载后再保存", error);
        }
        if (updated != 1) throw new IllegalArgumentException("公共默认已被更新，请重新加载后再保存");
    }

    /**
     * 读取指标使用的变量元数据。
     *
     * @param id 变量主键
     * @return 变量定义及取值来源
     */
    @Override
    public RuleVariable findVariable(Long id) {
        return variableMapper.selectById(id);
    }

    /**
     * 读取被选中的数据对象字段。
     *
     * @param id 目标记录主键
     * @return 数据对象字段
     */
    @Override
    public RuleDataObjectField findDataObjectField(Long id) {
        return dataObjectFieldMapper.selectById(id);
    }

    /**
     * 查找当前引用所属的对象。
     *
     * @param id 目标记录主键
     * @return 数据对象
     */
    @Override
    public RuleDataObject findDataObject(Long id) {
        return dataObjectMapper.selectById(id);
    }

    /**
     * 查询允许选择的字段与常量。
     *
     * @param projectId 业务所属项目的主键
     * @return 变量列表
     */
    @Override
    public List<RuleVariable> listVariables(Long projectId) {
        LambdaQueryWrapper<RuleVariable> query =
                new LambdaQueryWrapper<RuleVariable>()
                        .eq(RuleVariable::getStatus, 1)
                        .orderByAsc(RuleVariable::getScope,
                                RuleVariable::getSortOrder,
                                RuleVariable::getId);
        if (projectId == null) {
            query.and(item -> item.eq(RuleVariable::getScope, "GLOBAL")
                    .or().eq(RuleVariable::getProjectId, 0L));
        } else {
            query.and(item -> item.eq(RuleVariable::getScope, "GLOBAL")
                    .or().eq(RuleVariable::getProjectId, 0L)
                    .or().eq(RuleVariable::getProjectId, projectId));
        }
        return variableMapper.selectList(query);
    }

    /**
     * 查询当前可见的数据对象字段。
     *
     * @param projectId 业务所属项目的主键
     * @return 数据对象字段列表
     */
    @Override
    public List<RuleDataObjectField> listDataObjectFields(Long projectId) {
        LambdaQueryWrapper<RuleDataObjectField> query =
                new LambdaQueryWrapper<RuleDataObjectField>()
                        .eq(RuleDataObjectField::getStatus, 1)
                        .orderByAsc(RuleDataObjectField::getObjectId,
                                RuleDataObjectField::getSortOrder,
                                RuleDataObjectField::getId);
        if (projectId == null) {
            query.and(item -> item.eq(RuleDataObjectField::getScope, "GLOBAL")
                    .or().eq(RuleDataObjectField::getProjectId, 0L));
        } else {
            query.and(item -> item.eq(RuleDataObjectField::getScope, "GLOBAL")
                    .or().eq(RuleDataObjectField::getProjectId, 0L)
                    .or().eq(RuleDataObjectField::getProjectId, projectId));
        }
        return dataObjectFieldMapper.selectList(query);
    }
}
