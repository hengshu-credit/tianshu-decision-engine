package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.server.auth.ProjectAuthContext;
import com.hengshucredit.rule.server.openapi.OpenApiContractService;
import com.hengshucredit.rule.server.openapi.OpenOrderResponse;

/** Durable execution options. No token, signature or credential secret is persisted. */
public record ExecutionDispatch(Long authId, String globalKeyId, Long tokenId, String clientAppName,
                                boolean traceEnabled, Boolean recordTrace, boolean openContract, String externalRecoveryMode,
                                Long institutionId, String openResponse) {
    public ExecutionDispatch(Long authId, String globalKeyId, Long tokenId, String clientAppName,
                             boolean traceEnabled, Boolean recordTrace, boolean openContract, String externalRecoveryMode,
                             Long institutionId) {
        this(authId,globalKeyId,tokenId,clientAppName,traceEnabled,recordTrace,openContract,externalRecoveryMode,institutionId,null);
    }

    public ExecutionDispatch(Long authId, String globalKeyId, Long tokenId, String clientAppName,
                             boolean traceEnabled, Boolean recordTrace, boolean openContract, String externalRecoveryMode) {
        this(authId, globalKeyId, tokenId, clientAppName, traceEnabled, recordTrace, openContract, externalRecoveryMode, null);
    }

    boolean hasRecoveryIdentity() {
        if (globalKeyId == null) return authId != null && authId > 0;
        return !globalKeyId.isBlank() && (authId == null || authId == -1L) && institutionId == null;
    }

    /** 历史订单没有机构字段。机构订单必须同时匹配机构和长期凭据，续发令牌仍使用同一凭据。 */
    public static boolean sameCaller(ProjectAuthContext auth, String dispatchJson) {
        if (auth.isGlobalAccess()) return true;
        try {
            var saved = dispatchJson == null ? null : com.alibaba.fastjson.JSON.parseObject(dispatchJson);
            return matchesOwner(auth, saved);
        } catch (RuntimeException invalidIdentity) {
            return false;
        }
    }

    static boolean matchesOwner(ProjectAuthContext auth, com.alibaba.fastjson.JSONObject saved) {
        if (saved == null) return !auth.isInstitutionAccess();
        if (saved.getString("globalKeyId") != null) return false;
        Long institution = saved.getLong("institutionId");
        if (!java.util.Objects.equals(institution, auth.getInstitutionId())) return false;
        Long credential = saved.getLong("authId");
        if (credential == null) return institution == null;
        return credential > 0 && credential.equals(auth.getAuthId());
    }

    static String credentialKey(String digest, Long institutionId, Long authId) {
        if (institutionId == null) return digest;
        if (authId == null || authId <= 0) throw new IllegalArgumentException("机构调用缺少凭据标识");
        // 历史项目键始终为 64 位十六进制，非十六进制前缀使两种命名空间严格不相交。
        String scoped = com.hengshucredit.rule.server.auth.HmacRequestSigner.sha256Hex(
                (institutionId + ":" + authId + ":" + digest).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return "I" + scoped.substring(1);
    }
    static com.hengshucredit.rule.model.PlatformException unattributedOrder() {
        return new com.hengshucredit.rule.model.PlatformException(com.hengshucredit.rule.model.PlatformCode.EXECUTION_UNKNOWN,
                "同一业务键已有历史订单且未记录调用凭据，请由原项目按历史追踪号核实");
    }

    /** 项目旧业务键在原身份下可继续读取；新订单将长期凭据纳入唯一键。 */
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

    public static ExecutionDispatch of(ProjectAuthContext auth, String appName, boolean traceEnabled, String mode) {
        return new ExecutionDispatch(auth.getAuthId(), auth.isGlobalAccess() ? auth.getAuthCode() : null,
                auth.getTokenId(), appName, traceEnabled, traceEnabled, false, mode, auth.getInstitutionId());
    }

    public static ExecutionDispatch open(ProjectAuthContext auth, OpenApiContractService.ResolvedContract resolved) {
        var contract = resolved.getContract();
        return new ExecutionDispatch(auth.getAuthId(), null, auth.getTokenId(), "OPEN_API",
                contract.isRecordTrace() || contract.isReturnTrace(), contract.isRecordTrace(), true,
                null, auth.getInstitutionId(), OpenOrderResponse.freeze(resolved));
    }

    public static ExecutionDispatch open(ProjectAuthContext auth, boolean collect, boolean record) {
        return new ExecutionDispatch(auth.getAuthId(), null, auth.getTokenId(), "OPEN_API", collect, record, true, null, auth.getInstitutionId());
    }
}
