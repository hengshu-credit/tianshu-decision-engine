package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleRevision;
import org.apache.ibatis.annotations.Mapper;

/** 按规则和修订主键管理草稿、送审及发布内容，更新时结合状态和锁版本核对并发写入。 */
@Mapper
public interface RuleRevisionMapper extends BaseMapper<RuleRevision> {
}
