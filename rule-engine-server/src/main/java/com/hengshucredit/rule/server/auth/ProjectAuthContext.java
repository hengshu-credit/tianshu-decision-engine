package com.hengshucredit.rule.server.auth;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Objects;
import java.util.Set;

/** 项目、机构和全局签名认证后的请求身份。凭据归属与本次执行项目分开保存，以便授权、日志和计费使用同一主体。 */
public class ProjectAuthContext {
    public static final String REQUEST_ATTRIBUTE = ProjectAuthContext.class.getName();

    private final Long projectId;
    private final String projectCode;
    private final Long authId;
    private final String authCode;
    private final String authType;
    private final Long tokenId;
    private final String tokenCode;
    private final String authPhase;
    private final ProjectAccessPolicy accessPolicy;
    private final boolean asyncAccessLogEnabled;
    private final boolean globalAccess;
    private final Long institutionId;
    private final GlobalProjectGrant grant;
    private final Long executionProjectId;

    /**
     * 构建项目或部署级签名的认证信息，未绑定机构或其他执行项目。
     *
     * @param projectId 长期凭据所属项目主键
     * @param projectCode 鉴权时的项目编码
     * @param authId 长期鉴权配置主键
     * @param authCode 鉴权配置编码
     * @param authType 基础凭据类型
     * @param tokenId 临时令牌主键
     * @param tokenCode 审计展示的令牌编码
     * @param authPhase 直接认证、令牌有效期或宽限期
     * @param accessPolicy 入口白名单与执行保护策略
     * @param asyncAccessLogEnabled 是否异步记录访问日志
     * @param globalAccess 是否通过部署级全局签名
     */
    private ProjectAuthContext(Long projectId, String projectCode, Long authId, String authCode,
                               String authType, Long tokenId, String tokenCode, String authPhase,
                               ProjectAccessPolicy accessPolicy, boolean asyncAccessLogEnabled,
                               boolean globalAccess) {
        this(projectId, projectCode, authId, authCode, authType, tokenId, tokenCode, authPhase,
                accessPolicy, asyncAccessLogEnabled, globalAccess, null, GlobalProjectGrant.GLOBAL_ONLY, null);
    }

    /**
     * 组合凭据、访问策略、机构授权和实际执行项目，机构授权快照不得为 null。
     *
     * @param projectId 长期凭据所属项目主键
     * @param projectCode 鉴权时的项目编码
     * @param authId 长期鉴权配置主键
     * @param authCode 鉴权配置编码
     * @param authType 基础凭据类型
     * @param tokenId 临时令牌主键
     * @param tokenCode 审计展示的令牌编码
     * @param authPhase 直接认证、令牌有效期或宽限期
     * @param accessPolicy 入口白名单与执行保护策略
     * @param asyncAccessLogEnabled 是否异步记录访问日志
     * @param globalAccess 是否通过部署级全局签名
     * @param institutionId 调用机构主键
     * @param grant 机构授权项目范围
     * @param executionProjectId 本次绑定的实际执行项目主键
     */
    private ProjectAuthContext(Long projectId, String projectCode, Long authId, String authCode,
                               String authType, Long tokenId, String tokenCode, String authPhase,
                               ProjectAccessPolicy accessPolicy, boolean asyncAccessLogEnabled,
                               boolean globalAccess, Long institutionId, GlobalProjectGrant grant, Long executionProjectId) {
        this.institutionId = institutionId;
        this.grant = Objects.requireNonNull(grant);
        this.executionProjectId = executionProjectId;
        this.projectId = projectId;
        this.projectCode = projectCode;
        this.authId = authId;
        this.authCode = authCode;
        this.authType = authType;
        this.tokenId = tokenId;
        this.tokenCode = tokenCode;
        this.authPhase = authPhase;
        this.accessPolicy = accessPolicy == null ? new ProjectAccessPolicy() : accessPolicy;
        this.asyncAccessLogEnabled = asyncAccessLogEnabled;
        this.globalAccess = globalAccess;
    }

    /**
     * 用长期项目凭据建立直接认证身份，采用默认策略和异步访问日志。
     *
     * @param projectId 长期凭据所属项目主键
     * @param projectCode 鉴权时的项目编码
     * @param authId 长期鉴权配置主键
     * @param authCode 鉴权配置编码
     * @param authType 基础凭据类型
     * @return 认证阶段为 DIRECT 的项目身份
     */
    public static ProjectAuthContext direct(Long projectId, String projectCode, Long authId,
                                            String authCode, String authType) {
        return new ProjectAuthContext(projectId, projectCode, authId, authCode, authType,
                null, null, "DIRECT", new ProjectAccessPolicy(), true, false);
    }

    /**
     * 建立带访问策略的直接认证身份，默认异步记录访问。
     *
     * @param projectId 长期凭据所属项目主键
     * @param projectCode 鉴权时的项目编码
     * @param authId 长期鉴权配置主键
     * @param authCode 鉴权配置编码
     * @param authType 基础凭据类型
     * @param accessPolicy 入口白名单与执行保护策略
     * @return 已关联指定策略的项目请求身份
     */
    public static ProjectAuthContext direct(Long projectId, String projectCode, Long authId,
                                            String authCode, String authType,
                                            ProjectAccessPolicy accessPolicy) {
        return new ProjectAuthContext(projectId, projectCode, authId, authCode, authType,
                null, null, "DIRECT", accessPolicy, true, false);
    }

    /**
     * 为直接认证保留请求策略和明确的日志写入方式。
     *
     * @param projectId 长期凭据所属项目主键
     * @param projectCode 鉴权时的项目编码
     * @param authId 长期鉴权配置主键
     * @param authCode 鉴权配置编码
     * @param authType 基础凭据类型
     * @param accessPolicy 入口白名单与执行保护策略
     * @param asyncAccessLogEnabled 是否异步记录访问日志
     * @return 不含临时令牌的项目认证上下文
     */
    public static ProjectAuthContext direct(Long projectId, String projectCode, Long authId,
                                            String authCode, String authType,
                                            ProjectAccessPolicy accessPolicy,
                                            boolean asyncAccessLogEnabled) {
        return new ProjectAuthContext(projectId, projectCode, authId, authCode, authType,
                null, null, "DIRECT", accessPolicy, asyncAccessLogEnabled, false);
    }

    /**
     * 将已验证的临时令牌关联到长期凭据，使用默认策略。
     *
     * @param projectId 长期凭据所属项目主键
     * @param projectCode 鉴权时的项目编码
     * @param authId 长期鉴权配置主键
     * @param authCode 鉴权配置编码
     * @param authType 基础凭据类型
     * @param tokenId 临时令牌主键
     * @param tokenCode 审计展示的令牌编码
     * @param authPhase 直接认证、令牌有效期或宽限期
     * @return 保留令牌阶段和来源身份的请求上下文
     */
    public static ProjectAuthContext temporary(Long projectId, String projectCode, Long authId,
                                               String authCode, String authType, Long tokenId,
                                               String tokenCode, String authPhase) {
        return new ProjectAuthContext(projectId, projectCode, authId, authCode, authType,
                tokenId, tokenCode, authPhase, new ProjectAccessPolicy(), true, false);
    }

    /**
     * 按临时令牌所属凭据的访问策略构造身份，默认异步记录。
     *
     * @param projectId 长期凭据所属项目主键
     * @param projectCode 鉴权时的项目编码
     * @param authId 长期鉴权配置主键
     * @param authCode 鉴权配置编码
     * @param authType 基础凭据类型
     * @param tokenId 临时令牌主键
     * @param tokenCode 审计展示的令牌编码
     * @param authPhase 直接认证、令牌有效期或宽限期
     * @param accessPolicy 入口白名单与执行保护策略
     * @return 带令牌和项目限制的上下文
     */
    public static ProjectAuthContext temporary(Long projectId, String projectCode, Long authId,
                                               String authCode, String authType, Long tokenId,
                                               String tokenCode, String authPhase,
                                               ProjectAccessPolicy accessPolicy) {
        return new ProjectAuthContext(projectId, projectCode, authId, authCode, authType,
                tokenId, tokenCode, authPhase, accessPolicy, true, false);
    }

    /**
     * 从临时令牌还原完整调用身份与访问日志偏好。
     *
     * @param projectId 长期凭据所属项目主键
     * @param projectCode 鉴权时的项目编码
     * @param authId 长期鉴权配置主键
     * @param authCode 鉴权配置编码
     * @param authType 基础凭据类型
     * @param tokenId 临时令牌主键
     * @param tokenCode 审计展示的令牌编码
     * @param authPhase 直接认证、令牌有效期或宽限期
     * @param accessPolicy 入口白名单与执行保护策略
     * @param asyncAccessLogEnabled 是否异步记录访问日志
     * @return 带有效期阶段和原始鉴权配置的上下文
     */
    public static ProjectAuthContext temporary(Long projectId, String projectCode, Long authId,
                                               String authCode, String authType, Long tokenId,
                                               String tokenCode, String authPhase,
                                               ProjectAccessPolicy accessPolicy,
                                               boolean asyncAccessLogEnabled) {
        return new ProjectAuthContext(projectId, projectCode, authId, authCode, authType,
                tokenId, tokenCode, authPhase, accessPolicy, asyncAccessLogEnabled, false);
    }

    /**
     * 创建独立的部署签名身份，不绑定普通项目或机构凭据。
     *
     * @param keyId 经校验的全局签名密钥标识
     * @param accessPolicy 入口白名单与执行保护策略
     * @return 通过全局签名校验的调用上下文
     */
    public static ProjectAuthContext global(String keyId, ProjectAccessPolicy accessPolicy) {
        return new ProjectAuthContext(null, null, -1L, keyId, ProjectAuthType.GLOBAL_KEY,
                null, null, "DIRECT", accessPolicy, true, true);
    }

    /**
     * 按默认仅全局范围建立机构调用身份。
     *
     * @param institutionId 调用机构主键
     * @param authId 长期鉴权配置主键
     * @param code 机构鉴权配置编码
     * @param type 机构凭据类型
     * @param policy 当前鉴权配置的速率、并发和超时策略
     * @param logEnabled 是否异步记录访问日志
     * @return 尚未选择本次执行项目的机构上下文
     */
    public static ProjectAuthContext institution(Long institutionId, Long authId, String code, String type,
                                                  ProjectAccessPolicy policy, boolean logEnabled) {
        return institution(institutionId, authId, code, type, policy, logEnabled, GlobalProjectGrant.GLOBAL_ONLY);
    }

    /**
     * 校验机构及鉴权主键后建立显式授权的机构上下文。
     *
     * @param institutionId 调用机构主键
     * @param authId 长期鉴权配置主键
     * @param code 机构鉴权配置编码
     * @param type 机构凭据类型
     * @param policy 当前鉴权配置的速率、并发和超时策略
     * @param logEnabled 是否异步记录访问日志
     * @param grant 机构授权项目范围
     * @return 携带项目授权范围的机构身份
     */
    public static ProjectAuthContext institution(Long institutionId, Long authId, String code, String type,
                                                  ProjectAccessPolicy policy, boolean logEnabled, GlobalProjectGrant grant) {
        if (institutionId == null || institutionId <= 0 || authId == null || authId <= 0)
            throw new IllegalArgumentException("机构身份无效");
        return new ProjectAuthContext(0L, null, authId, code, type, null, null, "DIRECT", policy,
                logEnabled, false, institutionId, grant, null);
    }

    /**
     * 复制原身份并附加令牌和使用阶段，保留原授权及执行归属。
     *
     * @param id 临时令牌主键，管理访问可为空
     * @param code 令牌展示编码
     * @param phase 认证或管理访问阶段
     * @return 带新令牌元信息的副本
     */
    public ProjectAuthContext withToken(Long id, String code, String phase) {
        return new ProjectAuthContext(projectId, projectCode, authId, authCode, authType, id, code, phase,
                accessPolicy, asyncAccessLogEnabled, globalAccess, institutionId, grant, executionProjectId);
    }

    /**
     * 读取机构凭据可访问的项目模式。
     *
     * @return 当前授权快照中的访问模式
     */
    public GlobalProjectGrant.Mode getProjectAccessMode() { return grant.mode(); }
    /**
     * 读取机构凭据显式获准访问的项目。
     *
     * @return 不可变项目主键集合，全部项目模式无需列出各项
     */
    public Set<Long> getAccessProjectIds() { return grant.projectIds(); }
    /**
     * 检查机构凭据的授权范围是否覆盖目标资源。
     *
     * @param ownerId 资源的真实归属项目主键，0 或空值表示全局
     * @return 仅机构身份且资源归属在授权范围内时为 true
     */
    public boolean canAccessResourceProject(Long ownerId) { return isInstitutionAccess() && grant.allows(ownerId); }

    /**
     * 将机构身份绑定到已授权的执行项目，拒绝在同一上下文中改绑其他项目。
     *
     * @param ownerId 资源的真实归属项目主键，0 或空值表示全局
     * @return 绑定后的机构身份副本，非机构身份直接返回当前对象
     */
    public ProjectAuthContext withExecutionProject(Long ownerId) {
        if (!isInstitutionAccess()) return this;
        long target = ownerId == null ? 0L : ownerId;
        if (!canAccessResourceProject(target) || (executionProjectId != null && executionProjectId != target))
            throw new IllegalArgumentException("全局项目凭据未获本次资源的执行权限");
        return new ProjectAuthContext(projectId, projectCode, authId, authCode, authType, tokenId, tokenCode,
                authPhase, accessPolicy, asyncAccessLogEnabled, false, institutionId, grant, target);
    }

    /**
     * 为执行、日志与计费读取实际项目。
     *
     * @return 机构调用取绑定的执行项目，其他身份取凭据所属项目
     */
    public Long getExecutionProjectId() { return isInstitutionAccess() ? executionProjectId : projectId; }

    /**
     * 检查机构调用能否在当前执行上下文中使用该依赖。
     *
     * @param ownerId 资源的真实归属项目主键，0 或空值表示全局
     * @return 已授权且属于全局或当前执行项目时为 true
     */
    public boolean allowsDependencyProject(Long ownerId) {
        return canAccessResourceProject(ownerId) && (ownerId == null || ownerId == 0 || ownerId.equals(executionProjectId));
    }

    /**
     * 同时核对依赖声明的作用域和真实归属，防止跨项目复用。
     *
     * @param scope 资源作用域，GLOBAL 为全局，PROJECT 为项目级
     * @param ownerId 资源的真实归属项目主键，0 或空值表示全局
     * @return 作用域一致且当前机构调用可访问时为 true
     */
    public boolean allowsDependency(String scope, Long ownerId) {
        boolean global = ownerId == null || ownerId == 0;
        return (global ? "GLOBAL" : "PROJECT").equals(scope) && allowsDependencyProject(ownerId);
    }

    /**
     * 查询当前凭据对应的调用机构。
     *
     * @return 机构主键，普通项目和全局签名身份为空
     */
    public Long getInstitutionId() { return institutionId; }
    /**
     * 区分机构凭据与其他业务认证主体。
     *
     * @return 已带机构主键时为 true
     */
    public boolean isInstitutionAccess() { return institutionId != null; }

    /**
     * 将已验证身份、项目和全局访问标记写入请求属性，供后续控制器读取。
     *
     * @param request 当前通过验证的 Servlet 请求
     */
    public void attach(HttpServletRequest request) {
        request.setAttribute(REQUEST_ATTRIBUTE, this);
        request.setAttribute("projectId", projectId);
        request.setAttribute("projectCode", projectCode);
        request.setAttribute("globalAccess", globalAccess);
    }

    /**
     * 从可信请求属性读取鉴权阶段登记的上下文。
     *
     * @param request 经过项目鉴权的 Servlet 请求
     * @return 已验证身份，属性缺失或类型不匹配时为空
     */
    public static ProjectAuthContext from(HttpServletRequest request) {
        Object value = request == null ? null : request.getAttribute(REQUEST_ATTRIBUTE);
        return value instanceof ProjectAuthContext ? (ProjectAuthContext) value : null;
    }

    /**
     * 判断此次调用是否使用临时令牌。
     *
     * @return 存在令牌主键时为 true
     */
    public boolean isTemporaryToken() {
        return tokenId != null;
    }

    /**
     * 读取长期凭据归属。
     *
     * @return 凭据所属项目主键，机构执行范围另由执行项目决定
     */
    public Long getProjectId() { return projectId; }
    /**
     * 获取鉴权时的项目展示标识。
     *
     * @return 凭据所属项目编码，无固定项目时可为空
     */
    public String getProjectCode() { return projectCode; }
    /**
     * 读取执行限流和审计共用的主体主键。
     *
     * @return 鉴权配置主键，部署级签名使用保留值
     */
    public Long getAuthId() { return authId; }
    /**
     * 获取日志定位凭据时使用的编码。
     *
     * @return 鉴权配置编码或全局密钥标识
     */
    public String getAuthCode() { return authCode; }
    /**
     * 读取调用方使用的鉴权方式。
     *
     * @return 内部鉴权类型编码
     */
    public String getAuthType() { return authType; }
    /**
     * 查询临时令牌记录身份。
     *
     * @return 令牌主键，直接认证时为空
     */
    public Long getTokenId() { return tokenId; }
    /**
     * 读取可用于访问日志的令牌标识。
     *
     * @return 令牌展示编码，直接认证时可为空
     */
    public String getTokenCode() { return tokenCode; }
    /**
     * 读取调用所处的认证阶段。
     *
     * @return 直接认证、令牌使用或管理访问的阶段编码
     */
    public String getAuthPhase() { return authPhase; }
    /**
     * 获取本次认证关联的访问限制。
     *
     * @return 后续入口校验及执行保护使用的策略
     */
    public ProjectAccessPolicy getAccessPolicy() { return accessPolicy; }
    /**
     * 选择访问日志的写入方式。
     *
     * @return 启用异步写入时为 true
     */
    public boolean isAsyncAccessLogEnabled() { return asyncAccessLogEnabled; }
    /**
     * 确认当前身份是否具有部署级签名访问能力。
     *
     * @return 全局签名身份返回 true，机构凭据单独按授权范围处理
     */
    public boolean isGlobalAccess() { return globalAccess; }
}
