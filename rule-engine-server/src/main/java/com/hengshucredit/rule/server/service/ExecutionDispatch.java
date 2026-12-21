package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.core.trace.ServiceTrace;
import com.hengshucredit.rule.server.auth.ProjectAuthContext;
import com.hengshucredit.rule.server.openapi.OpenApiContractService;
import com.hengshucredit.rule.server.openapi.OpenOrderResponse;

/**
 * 记录订单分派与恢复需要的身份、追踪策略及响应约定。不保存令牌原文、签名或密钥。
 *
 * @param authId 接单时的长期凭据主键
 * @param globalKeyId 全局签名身份的密钥标识
 * @param tokenId 临时访问令牌的记录主键
 * @param clientAppName 调用方应用标识
 * @param traceEnabled 是否采集执行轨迹
 * @param recordTrace 是否持久化已采集的轨迹
 * @param openContract 是否使用开放接口的响应约定
 * @param externalRecoveryMode 外数步骤的恢复策略
 * @param institutionId 机构主键，项目级调用可为空
 * @param openResponse 原接单时冻结的开放响应配置和字段映射
 * @param diagnosticRequestId 首次受理的内部请求号，不参与业务幂等和授权判断
 */
public record ExecutionDispatch(Long authId, String globalKeyId, Long tokenId, String clientAppName,
                                boolean traceEnabled, Boolean recordTrace, boolean openContract, String externalRecoveryMode,
                                Long institutionId, String openResponse, String diagnosticRequestId) {
    public ExecutionDispatch(Long authId, String globalKeyId, Long tokenId, String clientAppName,
                             boolean traceEnabled, Boolean recordTrace, boolean openContract, String externalRecoveryMode,
                             Long institutionId, String openResponse) {
        this(authId, globalKeyId, tokenId, clientAppName, traceEnabled, recordTrace, openContract,
                externalRecoveryMode, institutionId, openResponse, ServiceTrace.requestId());
    }

    /** 损坏的历史分派数据交由原业务校验处理，日志读取不能改变恢复结果。 */
    static String originalRequest(String json) {
        if (!ServiceTrace.enabled() || json == null) return null;
        try { return com.alibaba.fastjson.JSON.parseObject(json).getString("diagnosticRequestId"); }
        catch (RuntimeException invalid) { return null; }
    }

    /**
     * 兼容尚未写入开放响应快照的历史调用，缺省的快照字段保留为空。
     *
     * @param authId 接单时的长期凭据主键
     * @param globalKeyId 全局签名身份的密钥标识
     * @param tokenId 临时访问令牌的记录主键
     * @param clientAppName 调用方应用标识
     * @param traceEnabled 是否采集执行轨迹
     * @param recordTrace 是否持久化已采集的轨迹
     * @param openContract 是否使用开放接口的响应约定
     * @param externalRecoveryMode 外数步骤的恢复策略
     * @param institutionId 机构主键，项目级调用可为空
     */
    public ExecutionDispatch(Long authId, String globalKeyId, Long tokenId, String clientAppName,
                             boolean traceEnabled, Boolean recordTrace, boolean openContract, String externalRecoveryMode,
                             Long institutionId) {
        this(authId,globalKeyId,tokenId,clientAppName,traceEnabled,recordTrace,openContract,externalRecoveryMode,institutionId,null);
    }

    /**
     * 为没有机构主键的历史分派记录补充空的机构身份。
     *
     * @param authId 鉴权账户主键
     * @param globalKeyId 全局密钥标识
     * @param tokenId 令牌记录主键
     * @param clientAppName 执行日志中记录的调用应用名
     * @param traceEnabled 是否采集本次执行追踪
     * @param recordTrace 是否将轨迹写入执行日志
     * @param openContract 是否按开放接口契约处理请求和响应
     * @param externalRecoveryMode 外部恢复模式
     */
    public ExecutionDispatch(Long authId, String globalKeyId, Long tokenId, String clientAppName,
                             boolean traceEnabled, Boolean recordTrace, boolean openContract, String externalRecoveryMode) {
        this(authId, globalKeyId, tokenId, clientAppName, traceEnabled, recordTrace, openContract, externalRecoveryMode, null);
    }

    /**
     * 判断恢复请求是否具有可核对的原始身份。调用入口见 {@code ExecutionQueue.dispatch}。
     *
     * @return 恢复请求是否具有可核对的原始身份
     */
    boolean hasRecoveryIdentity() {
        if (globalKeyId == null) return authId != null && authId > 0;
        return !globalKeyId.isBlank() && (authId == null || authId == -1L) && institutionId == null;
    }

    /**
     * 历史订单没有机构字段。机构订单必须同时匹配机构和长期凭据，续发令牌仍使用同一凭据。
     *
     * @param auth 已核验的调用身份、项目范围和凭据归属
     * @param dispatchJson 分发的JSON文本
     * @return 满足条件时返回 true，否则返回 false
     */
    public static boolean sameCaller(ProjectAuthContext auth, String dispatchJson) {
        if (auth.isGlobalAccess()) return true;
        try {
            var saved = dispatchJson == null ? null : com.alibaba.fastjson.JSON.parseObject(dispatchJson);
            return matchesOwner(auth, saved);
        } catch (RuntimeException invalidIdentity) {
            return false;
        }
    }

    /**
     * 校验当前调用者与原接单归属是否一致。调用入口见 {@code sameCaller}。
     *
     * @param auth 已核验的调用身份、项目范围和凭据归属
     * @param saved 已保存的记录
     * @return 当前调用者与原接单归属是否一致
     */
    static boolean matchesOwner(ProjectAuthContext auth, com.alibaba.fastjson.JSONObject saved) {
        if (saved == null) return !auth.isInstitutionAccess();
        if (saved.getString("globalKeyId") != null) return false;
        Long institution = saved.getLong("institutionId");
        if (!java.util.Objects.equals(institution, auth.getInstitutionId())) return false;
        Long credential = saved.getLong("authId");
        if (credential == null) return institution == null;
        return credential > 0 && credential.equals(auth.getAuthId());
    }

    /**
     * 提取匹配访问身份所需的凭据标识。调用入口见 {@code businessKey}。
     *
     * @param digest 用于核对内容一致性的摘要
     * @param institutionId 机构主键
     * @param authId 鉴权账户主键
     * @return 匹配访问身份所需的凭据标识
     * @throws IllegalArgumentException 机构调用缺少凭据标识
     */
    static String credentialKey(String digest, Long institutionId, Long authId) {
        if (institutionId == null) return digest;
        if (authId == null || authId <= 0) throw new IllegalArgumentException("机构调用缺少凭据标识");
        // 历史项目键始终为 64 位十六进制，非十六进制前缀使两种命名空间严格不相交。
        String scoped = com.hengshucredit.rule.server.auth.HmacRequestSigner.sha256Hex(
                (institutionId + ":" + authId + ":" + digest).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return "I" + scoped.substring(1);
    }
    /**
     * 构造无法核实历史订单归属的异常。调用入口见 {@code businessKey}。
     *
     * @return 包含失败原因的 {@code PlatformException} 实例
     */
    static com.hengshucredit.rule.model.PlatformException unattributedOrder() {
        return new com.hengshucredit.rule.model.PlatformException(com.hengshucredit.rule.model.PlatformCode.EXECUTION_UNKNOWN,
                "同一业务键已有历史订单且未记录调用凭据，请由原项目按历史追踪号核实");
    }

    /**
     * 项目旧业务键在原身份下可继续读取；新订单将长期凭据纳入唯一键。
     *
     * @param digest 用于核对内容一致性的摘要
     * @param legacyDispatch 旧版分发
     * @return 业务键
     */
    String businessKey(String digest, String legacyDispatch) {
        if (institutionId != null) return credentialKey(digest, institutionId, authId);
        if (legacyDispatch != null) {
            var old = com.alibaba.fastjson.JSON.parseObject(legacyDispatch, ExecutionDispatch.class);
            if (old == null || old.authId() == null && old.globalKeyId() == null) throw unattributedOrder();
            if (java.util.Objects.equals(authId, old.authId()) && java.util.Objects.equals(globalKeyId, old.globalKeyId()))
                return digest;
        }
        return "P" + HttpExecutionReceipts.digest(java.util.Arrays.asList(authId, globalKeyId, digest)).substring(1);
    }

    /**
     * 根据调用身份和追踪设置生成执行选项。
     *
     * @param auth 已核验的调用身份、项目范围和凭据归属
     * @param appName 调用应用名
     * @param traceEnabled 是否采集本次执行追踪
     * @param mode 处理模式
     * @return 不含明文访问凭据的分派信息
     */
    public static ExecutionDispatch of(ProjectAuthContext auth, String appName, boolean traceEnabled, String mode) {
        return new ExecutionDispatch(auth.getAuthId(), auth.isGlobalAccess() ? auth.getAuthCode() : null,
                auth.getTokenId(), appName, traceEnabled, traceEnabled, false, mode, auth.getInstitutionId());
    }

    /**
     * 创建开放接口的分派记录，区分轨迹采集与日志留存，并冻结原订单的响应约定。
     *
     * @param auth 请求鉴权后的访问身份
     * @param resolved 本次调用使用的开放接口契约
     * @return 可用于后续恢复和查单的执行选项
     */
    public static ExecutionDispatch open(ProjectAuthContext auth, OpenApiContractService.ResolvedContract resolved) {
        var contract = resolved.getContract();
        return new ExecutionDispatch(auth.getAuthId(), null, auth.getTokenId(), "OPEN_API",
                contract.isRecordTrace() || contract.isReturnTrace(), contract.isRecordTrace(), true,
                null, auth.getInstitutionId(), OpenOrderResponse.freeze(resolved));
    }

    /**
     * 为开放接口生成可恢复的执行选项。
     *
     * @param auth 已核验的调用身份、项目范围和凭据归属
     * @param collect 是否收集
     * @param record 是否当前业务记录
     * @return 不含明文访问凭据的分派信息
     */
    public static ExecutionDispatch open(ProjectAuthContext auth, boolean collect, boolean record) {
        return new ExecutionDispatch(auth.getAuthId(), null, auth.getTokenId(), "OPEN_API", collect, record, true, null, auth.getInstitutionId());
    }
}
