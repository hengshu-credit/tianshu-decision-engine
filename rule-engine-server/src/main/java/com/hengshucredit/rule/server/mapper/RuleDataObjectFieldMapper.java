package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleDataObjectField;
import org.apache.ibatis.annotations.Mapper;

/** 按数据对象主键读取字段和嵌套关系。解析引用时通过对象或变量主键定位目标。 */
@Mapper
public interface RuleDataObjectFieldMapper extends BaseMapper<RuleDataObjectField> {
}
