package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleFunction;
import org.apache.ibatis.annotations.Mapper;

/** 管理脚本、Java 类和 Spring Bean 函数。切换实现方式时应一并清理原实现专属列。 */
@Mapper
public interface RuleFunctionMapper extends BaseMapper<RuleFunction> {
    /**
     * 按实现类型清空入参对象和数据库中不再使用的实现字段，其他未提交字段沿用局部更新语义。
     *
     * @param function 含主键和目标实现配置的函数，未指定实现类型时按普通局部更新
     * @return 按函数主键更新影响的行数
     */
    default int updateImplementation(RuleFunction function) {
        if (function.getImplType() == null) return updateById(function);
        var update = new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<RuleFunction>()
                .eq(RuleFunction::getId, function.getId());
        switch (function.getImplType()) {
            case "SCRIPT" -> {
                function.setImplClass(null); function.setImplMethod(null); function.setImplBeanName(null);
                update.set(RuleFunction::getImplClass, null).set(RuleFunction::getImplMethod, null).set(RuleFunction::getImplBeanName, null);
            }
            case "JAVA" -> {
                function.setImplScript(null); function.setImplBeanName(null);
                update.set(RuleFunction::getImplScript, null).set(RuleFunction::getImplBeanName, null);
            }
            case "BEAN" -> {
                function.setImplScript(null); function.setImplClass(null);
                update.set(RuleFunction::getImplScript, null).set(RuleFunction::getImplClass, null);
            }
            default -> { return updateById(function); }
        }
        return update(function, update);
    }
}
