package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.GovernanceApprovalEvent;
import org.apache.ibatis.annotations.Mapper;

/** 按审批单主键追加或查询事件，保留每一步操作人以及变更前后的审批状态。 */
@Mapper
public interface GovernanceApprovalEventMapper
        extends BaseMapper<GovernanceApprovalEvent> {
}
