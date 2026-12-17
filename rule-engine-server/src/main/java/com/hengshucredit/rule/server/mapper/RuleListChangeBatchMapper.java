package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleListChangeBatch;
import org.apache.ibatis.annotations.Mapper;

/** 维护名单暂存批次的校验总数、摘要及审批状态，按批次主键查明细和应用结果。 */
@Mapper
public interface RuleListChangeBatchMapper
        extends BaseMapper<RuleListChangeBatch> {
}
