package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleAuthAccessLog;
import org.apache.ibatis.annotations.Mapper;

/** 按项目和鉴权主体记录访问尝试，查询时可按凭据编码、认证阶段及成败追溯。 */
@Mapper
public interface RuleAuthAccessLogMapper extends BaseMapper<RuleAuthAccessLog> {
}
