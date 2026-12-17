package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.model.PlatformException;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.auth.HmacRequestSigner;
import com.hengshucredit.rule.server.auth.ProjectAuthContext;
import jakarta.annotation.Resource;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** HTTP 接单键只承载传输去重。请求凭据临时令牌轮换后仍归属于原长期身份。 */
@Service
public class HttpExecutionReceipts {
    public static final String HEADER = "Idempotency-Key";
    @Resource private JdbcTemplate jdbc;
    @Resource private RuleProjectService projects;
    @Resource private ExecutionOrderLifetime lifetime = ExecutionOrderLifetime.DEFAULT;

    /**
     * 从传输请求和访问身份生成接单去重键。
     *
     * @param header 请求头
     * @param auth 已核验的调用身份、项目范围和凭据归属
     * @param endpoint 端点
     * @param target 处理目标
     * @return 用于区分HTTP执行回执的键，无可用值时返回 null
     * @throws IllegalArgumentException Idempotency-Key 须为 1 至 128 个可见 ASCII 非空格字符
     */
    public static String key(String header, ProjectAuthContext auth, String endpoint, String target) {
        if (header == null) return null;
        if (auth == null || auth.getAuthId() == null) throw new PlatformException(PlatformCode.TOKEN_INVALID, null);
        if (!header.matches("[!-~]{1,128}")) throw new IllegalArgumentException("Idempotency-Key 须为 1 至 128 个可见 ASCII 非空格字符");
        return digest(Arrays.asList(endpoint, auth.getProjectId(), auth.getInstitutionId(), auth.getAuthId(),
                auth.isGlobalAccess() ? auth.getAuthCode() : null, target, header));
    }

    /**
     * 计算HTTP执行回执的内容摘要。调用入口见 {@code key}。
     *
     * @param value 待处理的原值
     * @return 内容摘要
     */
    public static String digest(Object value) { return HmacRequestSigner.sha256Hex(CanonicalJson.writeBytes(value)); }

    /**
     * 未带客户业务编号时保持已有回执摘要兼容；不同业务编号不得复用同一传输回执。
     *
     * @param value 待处理的原值
     * @return 请求摘要
     */
    public static String requestDigest(Object value) {
        if (org.springframework.web.context.request.RequestContextHolder.getRequestAttributes()
                instanceof org.springframework.web.context.request.ServletRequestAttributes attrs) {
            String number = attrs.getRequest().getHeader("X-Billing-Request-No");
            if (number != null && !number.isBlank()) return digest(Arrays.asList("BILLING_REFERENCE",number,value));
        }
        return digest(value);
    }

    /**
     * 计算接单回执使用的请求摘要，区分同一键下的不同内容。
     *
     * @param body 按接口约定组织的请求字段
     * @param recoveryMode 恢复模式
     * @return 接单回执使用的请求摘要
     */
    public static String ruleDigest(Map<String,Object> body, String recoveryMode) {
        return requestDigest(Arrays.asList(ExecutionRequestSnapshot.capture(body).digestInput(), recoveryMode));
    }

    /**
     * 封装HTTP执行回执使用的注册。
     *
     * @param <T> 调用方约定的返回值类型
     * @param value 待处理的原值
     * @param digest 用于核对内容一致性的摘要
     * @param ruleId 规则主键
     * @param experimentId 分流实验主键
     * @param contract 接口字段及调用约定
     */
    public record Registration<T>(T value, String digest, Long ruleId, Long experimentId, String contract) {}
    /**
     * 封装HTTP执行回执使用的回执。
     *
     * @param digest 用于核对内容一致性的摘要
     * @param contract 接口字段及调用约定
     * @param trace 当前追踪信息
     * @param projectId 业务所属项目的主键
     */
    public record Receipt(String digest, String contract, String trace, Long projectId) {}

    /** 已提交回执不进入首次接单路径。返回原订单时不获取执行权。 */
    public static final class Replay extends RuntimeException {
        private final Receipt receipt;
        /**
         * 构造回放，供HTTP执行回执使用。
         *
         * @param receipt 回执
         */
        Replay(Receipt receipt) { super(null, null, false, false); this.receipt = receipt; }
        /**
         * 定位已保存的接单回执。
         *
         * @return 回执
         */
        public Receipt receipt() { return receipt; }
    }

    /**
     * 以调用身份和接单键登记一次提交，重复请求按原回执处理。
     *
     * @param <T> 调用方约定的返回值类型
     * @param key 查找或写入时使用的键
     * @param caller 调用方身份
     * @param first 在需要时提供值的回调
     * @return 回调或转换方法产生的值
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public <T> T accept(String key, ProjectAuthContext caller, Supplier<Registration<T>> first) {
        // 同一键的并发请求在读取发布配置、生成 trace 之前串行；任一校验失败都回滚占位行。
        jdbc.update("INSERT INTO rule_http_execution_receipt (receipt_key) VALUES (?) ON DUPLICATE KEY UPDATE receipt_key=receipt_key", key);
        Receipt receipt = jdbc.queryForObject("SELECT h.request_digest,h.response_contract,COALESCE(r.root_trace_id,e.experiment_trace_id),"
                        + "COALESCE(r.project_id,e.project_id) FROM rule_http_execution_receipt h "
                        + "LEFT JOIN rule_execution_state r ON r.id=h.rule_state_id "
                        + "LEFT JOIN rule_experiment_execution_state e ON e.id=h.experiment_state_id WHERE h.receipt_key=?",
                (rs, row) -> new Receipt(rs.getString(1), rs.getString(2), rs.getString(3), rs.getObject(4,Long.class)), key);
        if (receipt != null && receipt.trace() != null) {
            boolean allowed = caller.isInstitutionAccess() ? projects.isInstitutionProjectAvailable(caller, receipt.projectId())
                    : caller.isGlobalAccess() || Objects.equals(caller.getProjectId(), receipt.projectId());
            if (!allowed) throw new PlatformException(PlatformCode.PERMISSION_DENIED, null);
            throw new Replay(receipt);
        }
        Registration<T> bound = first.get();
        if (bound.ruleId() == null && bound.experimentId() == null) {
            jdbc.update("DELETE FROM rule_http_execution_receipt WHERE receipt_key=?", key);
        } else {
            // 新传输键也可能指向即将过业务保留期的旧结果。与绑定同事务锁定原行并延长查询期。
            String table = bound.ruleId() == null ? "rule_experiment_execution_state" : "rule_execution_state";
            jdbc.update("UPDATE " + table + " SET http_receipt_until=GREATEST(COALESCE(http_receipt_until,NOW(6)),"
                    + lifetime.receiptDeadline() + ") WHERE id=?", bound.ruleId() == null ? bound.experimentId() : bound.ruleId());
            jdbc.update("UPDATE rule_http_execution_receipt SET request_digest=?,rule_state_id=?,experiment_state_id=?,response_contract=? WHERE receipt_key=?",
                    bound.digest(), bound.ruleId(), bound.experimentId(), bound.contract(), key);
        }
        return bound.value();
    }
}
