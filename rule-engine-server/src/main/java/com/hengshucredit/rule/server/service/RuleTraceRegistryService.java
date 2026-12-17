package com.hengshucredit.rule.server.service;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hengshucredit.rule.core.trace.TraceIdGenerator;
import com.hengshucredit.rule.model.entity.RuleTraceRegistry;
import com.hengshucredit.rule.server.mapper.RuleTraceRegistryMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.util.Objects;

/** 注册规则与客户端执行的追踪身份，利用唯一约束防止追踪号被其他项目、资源或父调用重复占用。 */
@Service
public class RuleTraceRegistryService extends ServiceImpl<RuleTraceRegistryMapper, RuleTraceRegistry> {

    private static final int MAX_ALLOCATE_ATTEMPTS = 8;

    /**
     * 按资源类型与作用范围生成追踪号并写入登记表，发生碰撞时有限重试。
     *
     * @param typeCode 追踪业务类型码
     * @param scopeType 归属范围类型
     * @param scopeCode 追踪范围编码
     * @param projectId 业务所属项目主键，空值表示全局
     * @param resourceType 关联业务资源类型
     * @param resourceId 关联资源的稳定主键
     * @param resourceCode 记录时的资源编码
     * @param parentTraceId 父调用追踪号，根调用为空
     * @return 已经登记的唯一追踪标识
     */
    public String allocate(String typeCode, String scopeType, String scopeCode,
                           Long projectId, String resourceType, Long resourceId,
                           String resourceCode, String parentTraceId) {
        DuplicateKeyException lastCollision = null;
        for (int attempt = 0; attempt < MAX_ALLOCATE_ATTEMPTS; attempt++) {
            RuleTraceRegistry registry = new RuleTraceRegistry();
            registry.setTraceId(TraceIdGenerator.generate(typeCode, scopeType, scopeCode));
            registry.setTraceType(typeCode);
            registry.setScopeType(scopeType);
            registry.setScopeCode(scopeCode);
            registry.setProjectId(projectId);
            registry.setResourceType(resourceType);
            registry.setResourceId(resourceId);
            registry.setResourceCode(resourceCode);
            registry.setParentTraceId(parentTraceId);
            try {
                insertRegistry(registry);
                return registry.getTraceId();
            } catch (DuplicateKeyException e) {
                lastCollision = e;
            }
        }
        throw new IllegalStateException("Trace ID连续碰撞，无法开始执行", lastCollision);
    }

    /**
     * 注册已经分配的追踪号，格式无效或已有相同记录时拒绝重复登记。
     *
     * @param registry 带有追踪号和业务归属的登记信息
     */
    public void registerExisting(RuleTraceRegistry registry) {
        if (registry == null || !TraceIdGenerator.isValid(registry.getTraceId())) {
            throw new IllegalArgumentException("Trace ID格式不合法");
        }
        try {
            insertRegistry(registry);
        } catch (DuplicateKeyException e) {
            throw new IllegalArgumentException("Trace ID已存在: " + registry.getTraceId(), e);
        }
    }

    /**
     * 在登记事务中插入追踪身份，交由数据库唯一键识别碰撞。
     *
     * @param registry 带有追踪号和业务归属的登记信息
     */
    protected void insertRegistry(RuleTraceRegistry registry) {
        baseMapper.insert(registry);
    }

    /**
     * 客户端重投允许同一身份复用追踪号，禁止更换项目、资源或父级归属。
     *
     * @param registry 带有追踪号和业务归属的登记信息
     * @return 首次登记返回真，已经验证的重复投递返回假
     */
    public boolean registerClientTrace(RuleTraceRegistry registry) {
        if (registry == null || !TraceIdGenerator.isValid(registry.getTraceId())) {
            throw new ClientLogValidationException(400, "Trace ID格式不合法");
        }
        try {
            insertRegistry(registry);
            return true;
        } catch (DuplicateKeyException duplicate) {
            validateClientTrace(registry);
            return false;
        }
    }

    /**
     * 将客户端提交的身份与已登记记录逐项比对，发现冲突时拒绝写入。
     *
     * @param registry 带有追踪号和业务归属的登记信息
     */
    public void validateClientTrace(RuleTraceRegistry registry) {
        if (!sameIdentity(findRegisteredTrace(registry.getTraceId()), registry)) {
            throw new ClientLogValidationException(409, "Trace ID已关联到不同的项目或资源");
        }
    }

    /**
     * 加锁读取追踪记录，供客户端重投时核对实际归属。
     *
     * @param traceId 当前执行追踪标识
     * @return 历史登记记录，未找到时为空
     */
    protected RuleTraceRegistry findRegisteredTrace(String traceId) {
        return baseMapper.selectForUpdate(traceId);
    }

    /**
     * 核对类型、范围、项目、资源及父追踪号，缺少稳定资源主键时额外比较编码。
     *
     * @param left 已有追踪登记
     * @param right 客户端提交的登记
     * @return 双方是否为同一执行身份
     */
    static boolean sameIdentity(RuleTraceRegistry left, RuleTraceRegistry right) {
        return left != null && right != null
                && Objects.equals(left.getTraceType(), right.getTraceType())
                && Objects.equals(left.getScopeType(), right.getScopeType())
                && Objects.equals(left.getScopeCode(), right.getScopeCode())
                && Objects.equals(left.getProjectId(), right.getProjectId())
                && Objects.equals(left.getResourceType(), right.getResourceType())
                && Objects.equals(left.getResourceId(), right.getResourceId())
                && (left.getResourceId() != null || Objects.equals(left.getResourceCode(), right.getResourceCode()))
                && Objects.equals(left.getParentTraceId(), right.getParentTraceId());
    }
}
