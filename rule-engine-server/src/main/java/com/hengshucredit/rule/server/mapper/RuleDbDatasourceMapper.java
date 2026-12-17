package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleDbDatasource;
import org.apache.ibatis.annotations.Mapper;

/** 按项目和作用域管理外部数据库连接配置。读取及写入密码、SSH 私钥时沿用实体的凭据类型处理器。 */
@Mapper
public interface RuleDbDatasourceMapper extends BaseMapper<RuleDbDatasource> {
}
