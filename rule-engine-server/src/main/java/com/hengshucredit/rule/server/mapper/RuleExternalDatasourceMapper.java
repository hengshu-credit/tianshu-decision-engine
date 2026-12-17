package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleExternalDatasource;
import org.apache.ibatis.annotations.Mapper;

/** 维护供应商基础地址和默认鉴权，按数据源主键关联接口，敏感配置按实体映射加解密。 */
@Mapper
public interface RuleExternalDatasourceMapper extends BaseMapper<RuleExternalDatasource> {
}
