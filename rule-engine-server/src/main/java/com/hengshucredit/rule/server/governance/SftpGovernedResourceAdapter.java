package com.hengshucredit.rule.server.governance;

import com.hengshucredit.rule.model.entity.RuleSftpDatasource;
import com.hengshucredit.rule.server.service.SftpConnectPools;
import com.hengshucredit.rule.server.service.SftpConfigurationValidator;
import com.alibaba.fastjson.JSON;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Set;

/** 审批生效后刷新本节点 SFTP 连接池。 */
public class SftpGovernedResourceAdapter extends SimpleEntityGovernedResourceAdapter<RuleSftpDatasource> {
    private static final Logger log = LoggerFactory.getLogger(SftpGovernedResourceAdapter.class);
    private final SftpConnectPools pools;

    /**
     * 配置 SFTP 连接的必填属性、凭据保护及连接池管理。
     *
     * @param store 业务实体读写接口
     * @param secretCodec 快照凭据加解密组件
     * @param pools 本机连接池管理组件
     */
    public SftpGovernedResourceAdapter(EntityStore<RuleSftpDatasource> store,
                                       GovernanceSecretCodec secretCodec,
                                       SftpConnectPools pools) {
        super(GovernanceResourceTypes.SFTP, RuleSftpDatasource.class, store,
                RuleSftpDatasource::getId, RuleSftpDatasource::setId,
                RuleSftpDatasource::getStatus, RuleSftpDatasource::setStatus,
                Set.of("datasourceCode", "datasourceName", "host", "username"),
                CredentialChanges.SFTP_FIELDS, secretCodec);
        this.pools = pools;
    }

    /**
     * 将 SFTP 参数检查结果逐项附到治理校验问题中。
     *
     * @param draft 待处理的资源草稿快照
     * @return 预检问题列表，通过时为空
     */
    @Override
    public List<GovernanceIssue> validate(ResourceSnapshot draft) {
        List<GovernanceIssue> issues = new ArrayList<>(super.validate(draft));
        RuleSftpDatasource value = JSON.parseObject(draft.snapshotJson(), RuleSftpDatasource.class);
        SftpConfigurationValidator.issues(value).forEach((field, message) -> issues.add(
                GovernanceIssue.error("SFTP_CONFIGURATION_INVALID", message, resourceType(), value.getId(), "$." + field)));
        return issues;
    }

    /**
     * SFTP 配置正式生效后使本机连接池失效，有事务时等提交成功后再执行。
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
                 * 在 SFTP 配置事务提交后执行连接池刷新。
                 */
                @Override public void afterCommit() { refresh(resourceId); }
            });
        } else refresh(resourceId);
        return applied;
    }

    /**
     * 使指定 SFTP 来源的本地连接失效，刷新异常只记日志。
     *
     * @param resourceId 业务资源主键
     */
    private void refresh(Long resourceId) {
        try { pools.refresh(resourceId); }
        catch (RuntimeException failure) { log.error("SFTP配置已提交，但本节点连接池失效失败，数据源 ID={}", resourceId, failure); }
    }
}
