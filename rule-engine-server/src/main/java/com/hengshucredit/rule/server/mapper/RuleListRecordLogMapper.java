package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleListRecordLog;
import org.apache.ibatis.annotations.Mapper;

/** 记录名单新增、修改和删除时的快照，按记录主键查找前次变更以生成差异说明。 */
@Mapper
public interface RuleListRecordLogMapper extends BaseMapper<RuleListRecordLog> {
}
