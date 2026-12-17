package com.hengshucredit.rule.server.dashboard;

import com.hengshucredit.rule.model.entity.RuleDataObject;
import com.hengshucredit.rule.model.entity.RuleDataObjectField;
import com.hengshucredit.rule.model.entity.RuleVariable;

import java.util.Collections;
import java.util.List;

/** 提供看板字段映射和可选资源元数据的持久化访问契约。 */
public interface DashboardMappingRepository {

    /**
     * 按主键查找指标绑定的变量。
     *
     * @param id 变量主键
     * @return 变量定义及取值来源
     */
    RuleVariable findVariable(Long id);

    /**
     * 查询当前生效的资源版本。调用入口见 {@code DashboardMappingService.settings}。
     *
     * @param type 用于选择处理分支的类型
     * @param ids 资源主键集合
     * @return 当前生效的资源版本
     */
    default java.util.Map<Long, Integer> productionVersions(String type, List<Long> ids) {
        return java.util.Map.of();
    }

    /**
     * 封装看板映射使用的系统默认配置。
     *
     * @param mappingsJson 映射关系的JSON文本
     * @param version 需要定位的版本号
     */
    record SystemDefaults(String mappingsJson, long version) { }

    /**
     * 加载系统默认看板配置。
     *
     * @return 系统默认配置
     */
    default SystemDefaults findSystemDefaults() {
        return new SystemDefaults("{}", 0L);
    }

    /**
     * 保存系统级默认指标映射。
     *
     * @param mappingsJson 映射关系的JSON文本
     * @param version 需要定位的版本号
     * @param operator 当前操作人标识
     * @throws UnsupportedOperationException 公共默认存储未配置
     */
    default void saveSystemDefaults(String mappingsJson, long version, String operator) {
        throw new UnsupportedOperationException("公共默认存储未配置");
    }

    /**
     * 读取指标引用的对象字段。调用入口见 {@code DashboardMappingService.resolveOne}。
     *
     * @param id 目标记录主键
     * @return 数据对象字段，无可用值时返回 null
     */
    default RuleDataObjectField findDataObjectField(Long id) {
        return null;
    }

    /**
     * 读取字段所属的数据对象。调用入口见 {@code DashboardMappingService.resolveOne}。
     *
     * @param id 目标记录主键
     * @return 数据对象，无可用值时返回 null
     */
    default RuleDataObject findDataObject(Long id) {
        return null;
    }

    /**
     * 列出当前范围可以选择的变量。调用入口见 {@code DashboardMappingService.settings}。
     *
     * @param projectId 业务所属项目的主键
     * @return 变量列表
     */
    default List<RuleVariable> listVariables(Long projectId) {
        return Collections.emptyList();
    }

    /**
     * 列出可绑定的对象字段。调用入口见 {@code DashboardMappingService.settings}。
     *
     * @param projectId 业务所属项目的主键
     * @return 数据对象字段列表
     */
    default List<RuleDataObjectField> listDataObjectFields(Long projectId) {
        return Collections.emptyList();
    }
}
