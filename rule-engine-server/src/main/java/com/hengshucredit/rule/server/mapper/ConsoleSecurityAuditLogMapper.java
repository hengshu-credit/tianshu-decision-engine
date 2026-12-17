package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.ConsoleSecurityAuditLog;
import org.apache.ibatis.annotations.Mapper;

/** 保存登录、密码重置和授权变更等安全事件，按账户主键及事件发生时间追溯。 */
@Mapper
public interface ConsoleSecurityAuditLogMapper extends BaseMapper<ConsoleSecurityAuditLog> {
}
