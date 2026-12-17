package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleProjectAuth;
import org.apache.ibatis.annotations.Mapper;

/** 保存项目或机构的长期鉴权配置，通过凭据定位摘要检索，授权项目清单独立维护。 */
@Mapper
public interface RuleProjectAuthMapper extends BaseMapper<RuleProjectAuth> {
}
