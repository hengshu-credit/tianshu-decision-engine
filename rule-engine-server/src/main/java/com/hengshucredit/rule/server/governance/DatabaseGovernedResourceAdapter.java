package com.hengshucredit.rule.server.governance;

import com.hengshucredit.rule.model.entity.RuleDbDatasource;
import com.hengshucredit.rule.server.service.DBConnectPools;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.Set;

/** 审批事务提交后失效本节点连接池；跨节点失效需要独立的通知与收敛机制。 */
public class DatabaseGovernedResourceAdapter extends SimpleEntityGovernedResourceAdapter<RuleDbDatasource> {
    private static final Logger log = LoggerFactory.getLogger(DatabaseGovernedResourceAdapter.class);
    private final DBConnectPools pools;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private DatabasePoolRefreshNotifier refreshNotifier;

    /**
     * 配置数据库数据源治理及连接池失效处理。
     *
     * @param store 业务实体读写接口
     * @param secretCodec 快照凭据加解密组件
     * @param pools 本节点数据库连接池管理器
     */
    public DatabaseGovernedResourceAdapter(EntityStore<RuleDbDatasource> store,
                                            GovernanceSecretCodec secretCodec,
                                            DBConnectPools pools) {
        super(GovernanceResourceTypes.DATABASE, RuleDbDatasource.class, store,
                RuleDbDatasource::getId, RuleDbDatasource::setId,
                RuleDbDatasource::getStatus, RuleDbDatasource::setStatus,
                Set.of("datasourceCode", "datasourceName", "dbType"),
                CredentialChanges.DATABASE_FIELDS, secretCodec);
        this.pools = pools;
    }

    /**
     * 在通用字段校验之外补充数据库连接池参数诊断。
     *
     * @param draft 待处理的资源草稿快照
     * @return 预检问题列表，通过时为空
     */
    @Override
    public List<GovernanceIssue> validate(ResourceSnapshot draft) {
        List<GovernanceIssue> issues = super.validate(draft);
        RuleDbDatasource value = com.alibaba.fastjson.JSON.parseObject(draft.snapshotJson(), RuleDbDatasource.class);
        DBConnectPools.poolIssues(value).forEach((field, message) -> issues.add(
                GovernanceIssue.error("DATABASE_POOL_INVALID", message, resourceType(), value.getId(), "$." + field)));
        return issues;
    }

    /**
     * 先落库再安排连接池刷新，草稿、投影恢复与独立发布跳过刷新。
     *
     * @param context 审批动作、目标版本和待应用快照
     * @return 实际写入的主键、版本及生效状态
     */
    @Override
    public AppliedResource apply(ApprovalApplyContext context) {
        AppliedResource applied = super.apply(context);
        if (context.draftWrite() || context.projectionOnly() || context.isolatedPublication()) return applied;
        Long resourceId = applied.resourceId();
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                /**
                 * 事务成功提交后再使本机原连接池失效。
                 */
                @Override
                public void afterCommit() {
                    refreshLocalPool(resourceId);
                }
            });
        } else {
            refreshLocalPool(resourceId);
        }
        if (refreshNotifier != null) refreshNotifier.publish(resourceId);
        return applied;
    }

    /**
     * 按数据源主键更新本机连接池，已提交后的失败单独记录。
     *
     * @param resourceId 业务资源主键
     */
    private void refreshLocalPool(Long resourceId) {
        try {
            pools.refresh(resourceId);
        } catch (RuntimeException failure) {
            // 此时数据库变更已提交，不能让失效异常伪装成审批事务回滚。
            log.error("数据库变更已提交，但本节点连接池失效失败，数据源 ID={}", resourceId, failure);
        }
    }
}
