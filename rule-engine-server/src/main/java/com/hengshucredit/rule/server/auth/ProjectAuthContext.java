package com.hengshucredit.rule.server.auth;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Objects;
import java.util.Set;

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

    private ProjectAuthContext(Long projectId, String projectCode, Long authId, String authCode,
                               String authType, Long tokenId, String tokenCode, String authPhase,
                               ProjectAccessPolicy accessPolicy, boolean asyncAccessLogEnabled,
                               boolean globalAccess) {
        this(projectId, projectCode, authId, authCode, authType, tokenId, tokenCode, authPhase,
                accessPolicy, asyncAccessLogEnabled, globalAccess, null, GlobalProjectGrant.GLOBAL_ONLY, null);
    }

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

    public static ProjectAuthContext direct(Long projectId, String projectCode, Long authId,
                                            String authCode, String authType) {
        return new ProjectAuthContext(projectId, projectCode, authId, authCode, authType,
                null, null, "DIRECT", new ProjectAccessPolicy(), true, false);
    }

    public static ProjectAuthContext direct(Long projectId, String projectCode, Long authId,
                                            String authCode, String authType,
                                            ProjectAccessPolicy accessPolicy) {
        return new ProjectAuthContext(projectId, projectCode, authId, authCode, authType,
                null, null, "DIRECT", accessPolicy, true, false);
    }

    public static ProjectAuthContext direct(Long projectId, String projectCode, Long authId,
                                            String authCode, String authType,
                                            ProjectAccessPolicy accessPolicy,
                                            boolean asyncAccessLogEnabled) {
        return new ProjectAuthContext(projectId, projectCode, authId, authCode, authType,
                null, null, "DIRECT", accessPolicy, asyncAccessLogEnabled, false);
    }

    public static ProjectAuthContext temporary(Long projectId, String projectCode, Long authId,
                                               String authCode, String authType, Long tokenId,
                                               String tokenCode, String authPhase) {
        return new ProjectAuthContext(projectId, projectCode, authId, authCode, authType,
                tokenId, tokenCode, authPhase, new ProjectAccessPolicy(), true, false);
    }

    public static ProjectAuthContext temporary(Long projectId, String projectCode, Long authId,
                                               String authCode, String authType, Long tokenId,
                                               String tokenCode, String authPhase,
                                               ProjectAccessPolicy accessPolicy) {
        return new ProjectAuthContext(projectId, projectCode, authId, authCode, authType,
                tokenId, tokenCode, authPhase, accessPolicy, true, false);
    }

    public static ProjectAuthContext temporary(Long projectId, String projectCode, Long authId,
                                               String authCode, String authType, Long tokenId,
                                               String tokenCode, String authPhase,
                                               ProjectAccessPolicy accessPolicy,
                                               boolean asyncAccessLogEnabled) {
        return new ProjectAuthContext(projectId, projectCode, authId, authCode, authType,
                tokenId, tokenCode, authPhase, accessPolicy, asyncAccessLogEnabled, false);
    }

    public static ProjectAuthContext global(String keyId, ProjectAccessPolicy accessPolicy) {
        return new ProjectAuthContext(null, null, -1L, keyId, ProjectAuthType.GLOBAL_KEY,
                null, null, "DIRECT", accessPolicy, true, true);
    }

    public static ProjectAuthContext institution(Long institutionId, Long authId, String code, String type,
                                                  ProjectAccessPolicy policy, boolean logEnabled) {
        return institution(institutionId, authId, code, type, policy, logEnabled, GlobalProjectGrant.GLOBAL_ONLY);
    }

    public static ProjectAuthContext institution(Long institutionId, Long authId, String code, String type,
                                                  ProjectAccessPolicy policy, boolean logEnabled, GlobalProjectGrant grant) {
        if (institutionId == null || institutionId <= 0 || authId == null || authId <= 0)
            throw new IllegalArgumentException("机构身份无效");
        return new ProjectAuthContext(0L, null, authId, code, type, null, null, "DIRECT", policy,
                logEnabled, false, institutionId, grant, null);
    }

    public ProjectAuthContext withToken(Long id, String code, String phase) {
        return new ProjectAuthContext(projectId, projectCode, authId, authCode, authType, id, code, phase,
                accessPolicy, asyncAccessLogEnabled, globalAccess, institutionId, grant, executionProjectId);
    }

    public GlobalProjectGrant.Mode getProjectAccessMode() { return grant.mode(); }
    public Set<Long> getAccessProjectIds() { return grant.projectIds(); }
    public boolean canAccessResourceProject(Long ownerId) { return isInstitutionAccess() && grant.allows(ownerId); }

    public ProjectAuthContext withExecutionProject(Long ownerId) {
        if (!isInstitutionAccess()) return this;
        long target = ownerId == null ? 0L : ownerId;
        if (!canAccessResourceProject(target) || (executionProjectId != null && executionProjectId != target))
            throw new IllegalArgumentException("全局项目凭据未获本次资源的执行权限");
        return new ProjectAuthContext(projectId, projectCode, authId, authCode, authType, tokenId, tokenCode,
                authPhase, accessPolicy, asyncAccessLogEnabled, false, institutionId, grant, target);
    }

    public Long getExecutionProjectId() { return isInstitutionAccess() ? executionProjectId : projectId; }

    public boolean allowsDependencyProject(Long ownerId) {
        return canAccessResourceProject(ownerId) && (ownerId == null || ownerId == 0 || ownerId.equals(executionProjectId));
    }

    public boolean allowsDependency(String scope, Long ownerId) {
        boolean global = ownerId == null || ownerId == 0;
        return (global ? "GLOBAL" : "PROJECT").equals(scope) && allowsDependencyProject(ownerId);
    }

    public Long getInstitutionId() { return institutionId; }
    public boolean isInstitutionAccess() { return institutionId != null; }

    public void attach(HttpServletRequest request) {
        request.setAttribute(REQUEST_ATTRIBUTE, this);
        request.setAttribute("projectId", projectId);
        request.setAttribute("projectCode", projectCode);
        request.setAttribute("globalAccess", globalAccess);
    }

    public static ProjectAuthContext from(HttpServletRequest request) {
        Object value = request == null ? null : request.getAttribute(REQUEST_ATTRIBUTE);
        return value instanceof ProjectAuthContext ? (ProjectAuthContext) value : null;
    }

    public boolean isTemporaryToken() {
        return tokenId != null;
    }

    public Long getProjectId() { return projectId; }
    public String getProjectCode() { return projectCode; }
    public Long getAuthId() { return authId; }
    public String getAuthCode() { return authCode; }
    public String getAuthType() { return authType; }
    public Long getTokenId() { return tokenId; }
    public String getTokenCode() { return tokenCode; }
    public String getAuthPhase() { return authPhase; }
    public ProjectAccessPolicy getAccessPolicy() { return accessPolicy; }
    public boolean isAsyncAccessLogEnabled() { return asyncAccessLogEnabled; }
    public boolean isGlobalAccess() { return globalAccess; }
}
