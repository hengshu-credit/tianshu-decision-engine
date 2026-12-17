package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleExternalApiConfig;
import org.apache.ibatis.annotations.Mapper;

/** 按外数数据源主键管理接口配置，敏感请求头、鉴权和回调配置由 JSON 凭据处理器转换。 */
@Mapper
public interface RuleExternalApiConfigMapper extends BaseMapper<RuleExternalApiConfig> {
}
