package com.hengshucredit.rule.server.governance;

import com.hengshucredit.rule.server.service.ConsoleOperatorResolver;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 在数据源试用时读取当前账户可编辑的草稿并恢复内部凭据。无可用草稿时返回空映射，由调用方选择已有配置。
 */
@Component
public class DatasourceDraftCredentials {
    private final GovernanceApprovalService approvals;
    private final GovernanceSecretCodec secrets;
    private final ConsoleOperatorResolver operators;

    // 仅控制台试用草稿时查询审批记录，正常运行时按生效配置取值。
    /**
     * 为内部试用绑定当前操作人、可编辑草稿和受保护凭据读取能力。
     *
     * @param approvals 统一审批服务
     * @param secrets 快照凭据保护组件
     * @param operators 当前操作人解析器
     */
    public DatasourceDraftCredentials(@org.springframework.context.annotation.Lazy GovernanceApprovalService approvals,
                                     GovernanceSecretCodec secrets,
                                     ConsoleOperatorResolver operators) {
        this.approvals = approvals;
        this.secrets = secrets;
        this.operators = operators;
    }

    /**
     * 仅在内部试用时恢复当前操作人可编辑草稿中的凭据。
     *
     * @param type 治理资源类型
     * @param id 数据源或接口主键
     * @return 内部配置映射，无可编辑草稿时为空
     */
    public Map<String, Object> load(String type, Long id) {
        ResourceSnapshot snapshot = approvals.editableCredentialSnapshot(type, id, operators.resolve());
        return snapshot == null ? Map.of() : secrets.restore(snapshot);
    }
}
