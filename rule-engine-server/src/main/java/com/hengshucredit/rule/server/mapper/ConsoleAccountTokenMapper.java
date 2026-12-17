package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.ConsoleAccountToken;
import org.apache.ibatis.annotations.Mapper;

/** 按摘要及用途查找一次性账户令牌，消费时还需限定过期时间和未使用状态。 */
@Mapper
public interface ConsoleAccountTokenMapper extends BaseMapper<ConsoleAccountToken> {
}
