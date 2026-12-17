package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleBillingConfig;
import org.apache.ibatis.annotations.Mapper;

/** 按作用域、计费对象与时间读取计费配置，保存时允许显式清空可选的收件信息和有效期。 */
@Mapper
public interface RuleBillingConfigMapper extends BaseMapper<RuleBillingConfig> {
}
