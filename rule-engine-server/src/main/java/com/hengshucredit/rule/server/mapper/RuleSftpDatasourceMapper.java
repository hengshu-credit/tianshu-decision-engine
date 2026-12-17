package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleSftpDatasource;
import org.apache.ibatis.annotations.Mapper;

/** 管理 SFTP 连接参数和主机校验配置，密码及密钥类字段按专用凭据映射读写。 */
@Mapper
public interface RuleSftpDatasourceMapper extends BaseMapper<RuleSftpDatasource> {
}
