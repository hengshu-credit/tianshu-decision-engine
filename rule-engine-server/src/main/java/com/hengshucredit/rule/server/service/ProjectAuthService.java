package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.hengshucredit.rule.model.dto.ProjectAuthDTO;
import com.hengshucredit.rule.model.dto.ProjectAuthSaveRequest;
import com.hengshucredit.rule.model.dto.ProjectAuthTokenDTO;
import com.hengshucredit.rule.model.dto.ProjectTokenResponse;
import com.hengshucredit.rule.model.entity.RuleAuthAccessLog;
import com.hengshucredit.rule.model.entity.RuleProject;
import com.hengshucredit.rule.model.entity.RuleProjectAuth;
import com.hengshucredit.rule.model.entity.RuleProjectAuthToken;
import com.hengshucredit.rule.model.entity.RuleAuthInstitution;
import com.hengshucredit.rule.model.security.GlobalAccessSignature;
import com.hengshucredit.rule.server.auth.CachedBodyHttpServletRequest;
import com.hengshucredit.rule.server.auth.CredentialCipher;
import com.hengshucredit.rule.server.auth.HmacRequestSigner;
import com.hengshucredit.rule.server.auth.ProjectAuthReplayGuard;
import com.hengshucredit.rule.server.auth.ProjectAuthContext;
import com.hengshucredit.rule.server.auth.GlobalProjectGrant;
import com.hengshucredit.rule.server.auth.ProjectAccessPolicy;
import com.hengshucredit.rule.server.auth.ProjectAuthProperties;
import com.hengshucredit.rule.server.auth.ProjectAuthType;
import com.hengshucredit.rule.server.auth.ProjectTokenRateLimiter;
import com.hengshucredit.rule.server.auth.TrustedClientAddressResolver;
import com.hengshucredit.rule.server.mapper.RuleAuthAccessLogMapper;
import com.hengshucredit.rule.server.mapper.RuleProjectAuthMapper;
import com.hengshucredit.rule.server.mapper.RuleProjectAuthTokenMapper;
import com.hengshucredit.rule.server.mapper.RuleProjectMapper;
import com.hengshucredit.rule.server.mapper.RuleAuthInstitutionMapper;
import com.hengshucredit.rule.server.mapper.RuleAuthProjectGrantMapper;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.sftp.EngineSftpCredentials;
import com.hengshucredit.rule.server.openapi.OpenApiStatus;
import com.hengshucredit.rule.server.openapi.OpenApiStatuses;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import jakarta.annotation.Resource;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Slf4j
@Service
public class ProjectAuthService {

    private static final int DEFAULT_TOKEN_TTL_SECONDS = 7200;
    private static final int DEFAULT_TOKEN_GRACE_SECONDS = 600;

    private final CredentialCipher credentialCipher;
    private final SecureRandom secureRandom = new SecureRandom();

    @Resource
    private RuleProjectAuthMapper authMapper;

    @Resource private RuleAuthInstitutionMapper institutions;
    @Resource private RuleAuthProjectGrantMapper projectGrants;
    @Resource private ConsoleProjectAccess consoleAccess;
    @Resource private org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Value("${engine.sftp.username:engine-storage}")
    private String storageLogin = "engine-storage";

    @Resource
    private RuleProjectMapper projectMapper;

    @Resource
    private ProjectAuthProperties properties;

    @Resource
    private ProjectAuthReplayGuard replayGuard;

    @Resource
    private RuleAuthAccessLogMapper accessLogMapper;

    @Resource
    private RuleProjectAuthTokenMapper tokenMapper;

    @Resource
    private ProjectTokenRateLimiter tokenRateLimiter;

    @Resource
    private TrustedClientAddressResolver clientAddressResolver;

    @Resource
    private AuthAccessLogAsyncWriter authAccessLogAsyncWriter;

    @Resource
    private ProjectTokenLastUsedCoalescer tokenLastUsedCoalescer;

    public ProjectAuthService(CredentialCipher credentialCipher) {
        this.credentialCipher = credentialCipher;
    }

    public ProjectAuthContext authenticate(HttpServletRequest request) {
        if (request == null) return null;

        if (hasGlobalSignature(request)) {
            return authenticateGlobalSignature(request);
        }

        String authorization = request.getHeader("Authorization");
        if (startsWithIgnoreCase(authorization, "Bearer ")) {
            String bearer = authorization.substring(7).trim();
            ProjectAuthContext tokenContext = authenticateBearerToken(bearer);
            if (tokenContext != null) {
                return isTokenEndpoint(request) ? null : tokenContext;
            }
            return authenticateLegacyToken(bearer);
        }

        String legacyToken = extractLegacyToken(request, authorization);
        if (StringUtils.hasText(legacyToken)) {
            return authenticateLegacyToken(legacyToken);
        }

        if (startsWithIgnoreCase(authorization, "Basic ")) {
            return authenticateBasic(authorization.substring(6).trim());
        }

        if (StringUtils.hasText(request.getHeader("X-Rule-Access-Key"))) {
            return authenticateHmac(request);
        }

        ProjectAuthContext apiKeyContext = authenticateApiKey(request);
        if (apiKeyContext != null) return apiKeyContext;

        return authenticateTokenBody(request);
    }

    public OpenApiStatus authenticationFailureStatus(HttpServletRequest request) {
        String authorization = request == null ? null : request.getHeader("Authorization");
        boolean bearer = startsWithIgnoreCase(authorization, "Bearer ");
        try {
            if (bearer) {
                String value = authorization.substring(7).trim();
                RuleProjectAuthToken token = findTokenByLookupKey(
                        credentialCipher.lookupKey(ProjectAuthType.BEARER_TOKEN, value));
                if (token != null && isAccountDisabled(findAuthById(token.getAuthId()))) {
                    return OpenApiStatuses.accountDisabled();
                }
                return OpenApiStatuses.tokenExpired();
            }
            RuleProjectAuth presented = presentedAuth(request, authorization);
            if (isAccountDisabled(presented)) return OpenApiStatuses.accountDisabled();
        } catch (RuntimeException e) {
            log.warn("Unable to classify project authentication failure", e);
        }
        return OpenApiStatuses.accountPasswordError();
    }

    public ProjectAuthContext authenticateLegacyToken(String token) {
        if (!StringUtils.hasText(token)) return null;
        RuleProjectAuth auth = findEnabledAuthByLookupKey(
                credentialCipher.lookupKey(ProjectAuthType.LEGACY_TOKEN, token));
        if (!isUsable(auth, ProjectAuthType.LEGACY_TOKEN) || !matchesSecret(auth, token)) {
            return null;
        }
        return directContext(auth);
    }

    public String getLegacyToken(Long projectId) {
        if (projectId == null) return null;
        RuleProjectAuth auth = findAuthByCode(legacyAuthCode(projectId));
        if (auth == null || !projectId.equals(auth.getProjectId())) return null;
        return credentialCipher.decrypt(auth.getSecretCiphertext());
    }

    @Transactional
    public ProjectTokenResponse issueToken(ProjectAuthContext context) {
        if (context == null || context.isTemporaryToken()) {
            throw new IllegalArgumentException("Base project credential is required");
        }
        RuleProjectAuth auth = requireEnabledTokenAuth(context.isInstitutionAccess() ? null : context.getProjectId(), context.getAuthId());
        if (!Objects.equals(auth.getInstitutionId(), context.getInstitutionId()))
            throw new IllegalArgumentException("凭据归属不匹配");
        String tokenValue = generateTokenValue();
        RuleProjectAuthToken token = persistToken(auth, tokenValue);

        ProjectTokenResponse response = new ProjectTokenResponse();
        response.setAccessToken(tokenValue);
        response.setTokenType("Bearer");
        response.setTokenCode(token.getTokenCode());
        response.setProjectCode(context.getProjectCode());
        response.setAuthCode(auth.getAuthCode());
        response.setAuthType(auth.getAuthType());
        response.setIssuedAt(token.getIssuedTime());
        response.setExpiresAt(token.getExpireTime());
        response.setGraceExpiresAt(token.getGraceExpireTime());
        response.setExpiresInSeconds(tokenTtlSeconds(auth));
        response.setGraceExpiresInSeconds(tokenTtlSeconds(auth) + tokenGraceSeconds(auth));
        return response;
    }

    @Transactional
    public ProjectAuthTokenDTO issueManagementToken(Long projectId, Long authId) {
        RuleProjectAuth auth = requireEnabledTokenAuth(projectId, authId);
        return toTokenDto(persistToken(auth, generateTokenValue()), true);
    }

    private RuleProjectAuth requireEnabledTokenAuth(Long projectId, Long authId) {
        RuleProjectAuth auth = findAuthById(authId);
        if (auth == null || !Integer.valueOf(1).equals(auth.getStatus())
                || !Objects.equals(projectId, auth.getProjectId())) {
            throw new IllegalArgumentException("Project credential is not available");
        }
        if (directContext(auth) == null) {
            throw new IllegalArgumentException("Project is not available");
        }
        return auth;
    }

    private RuleProjectAuthToken persistToken(RuleProjectAuth auth, String tokenValue) {
        LocalDateTime now = currentDateTime();
        int tokenTtlSeconds = tokenTtlSeconds(auth);
        int tokenGraceSeconds = tokenGraceSeconds(auth);
        RuleProjectAuthToken token = new RuleProjectAuthToken();
        token.setProjectId(auth.getProjectId());
        token.setAuthId(auth.getId());
        token.setTokenCode("TOKEN_" + UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.ROOT));
        token.setLookupKey(credentialCipher.lookupKey(ProjectAuthType.BEARER_TOKEN, tokenValue));
        token.setTokenCiphertext(credentialCipher.encrypt(tokenValue));
        token.setIssuedTime(now);
        token.setExpireTime(now.plusSeconds(tokenTtlSeconds));
        token.setGraceExpireTime(token.getExpireTime().plusSeconds(tokenGraceSeconds));
        token.setStatus(1);
        insertToken(token);
        return token;
    }

    public List<ProjectAuthDTO> listAuths(Long projectId) {
        requireProject(projectId);
        List<ProjectAuthDTO> result = new ArrayList<>();
        for (RuleProjectAuth auth : findAuthsByProject(projectId)) {
            result.add(toAuthDto(auth, false));
        }
        return result;
    }

    @Transactional
    public ProjectAuthDTO createAuth(Long projectId, ProjectAuthSaveRequest request) {
        requireProject(projectId);
        if (request != null && (request.getInstitutionId() != null || StringUtils.hasText(request.getInstitutionName())))
            throw new IllegalArgumentException("机构凭据请在项目管理的全局项目鉴权入口创建");
        return createCredential(projectId, null, request);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<ProjectAuthDTO> listInstitutionAuths() {
        var rows = authMapper.selectList(new LambdaQueryWrapper<RuleProjectAuth>()
                .isNotNull(RuleProjectAuth::getInstitutionId).orderByDesc(RuleProjectAuth::getId));
        if (rows.isEmpty()) return List.of();
        var owners = institutions.selectByIds(rows.stream().map(RuleProjectAuth::getInstitutionId).distinct().toList())
                .stream().collect(Collectors.toMap(RuleAuthInstitution::getId, RuleAuthInstitution::getInstitutionName));
        var selected = rows.stream().filter(auth -> "SELECTED".equals(auth.getProjectAccessMode()))
                .map(RuleProjectAuth::getId).toList();
        var projects = selected.isEmpty() ? Map.<Long, List<Long>>of()
                : projectGrants.forCredentials(selected).stream().collect(Collectors.groupingBy(
                        RuleAuthProjectGrantMapper.Grant::authId,
                        Collectors.mapping(RuleAuthProjectGrantMapper.Grant::projectId, Collectors.toList())));
        return rows.stream().map(auth -> toAuthDto(auth, false, owners.get(auth.getInstitutionId()),
                projects.getOrDefault(auth.getId(), List.of()))).toList();
    }

    @Transactional
    public ProjectAuthDTO createInstitutionAuth(ProjectAuthSaveRequest request) {
        if (request == null) throw new IllegalArgumentException("请填写机构凭据");
        Long owner = request.getInstitutionId();
        if (owner == null) {
            String name = request.getInstitutionName();
            if (!StringUtils.hasText(name) || name.trim().length() > 128)
                throw new IllegalArgumentException("请填写不超过 128 字的机构名称");
            var institution = new RuleAuthInstitution();
            institution.setInstitutionName(name.trim());
            institution.setStatus(1);
            try {
                institutions.insert(institution);
            } catch (DuplicateKeyException duplicate) {
                throw new IllegalArgumentException("机构名称已存在，请选择已有机构");
            }
            owner = institution.getId();
        } else if (!institutionActive(owner)) {
            throw new IllegalArgumentException("机构不存在或已停用");
        }
        return createCredential(null, owner, request);
    }

    private ProjectAuthDTO createCredential(Long projectId, Long institutionId, ProjectAuthSaveRequest request) {
        if (request == null) throw new IllegalArgumentException("Authentication configuration is required");
        String authType = normalizeAuthType(request.getAuthType());
        if (ProjectAuthType.LEGACY_TOKEN.equals(authType)) {
            throw new IllegalArgumentException("Legacy token can only be managed through the compatibility endpoint");
        }
        RuleProjectAuth auth = new RuleProjectAuth();
        auth.setProjectId(projectId);
        auth.setInstitutionId(institutionId);
        if (request.getManagementProjectId() != null) {
            if (institutionId == null) throw new IllegalArgumentException("只有机构凭据可以关联管理项目");
            requireProject(request.getManagementProjectId());
            auth.setManagementProjectId(request.getManagementProjectId());
        }
        auth.setSftpRevision(0L);
        auth.setAuthCode(StringUtils.hasText(request.getAuthCode())
                ? request.getAuthCode().trim()
                : "AUTH_" + UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.ROOT));
        ReservedContentCode.requireAllowed(auth.getAuthCode());
        if (findAuthByCode(auth.getAuthCode()) != null) {
            throw new IllegalArgumentException("Authentication code already exists");
        }
        auth.setAuthType(authType);
        GlobalProjectGrant grant = requestedGrant(auth, request);
        applyAuthRequest(auth, request, true);
        insertAuth(auth);
        if (grant != null && !grant.projectIds().isEmpty()) projectGrants.add(auth.getId(), grant.projectIds());
        return toAuthDto(auth, false);
    }

    @Transactional
    public ProjectAuthDTO updateAuth(Long projectId, Long authId, ProjectAuthSaveRequest request) {
        RuleProjectAuth auth = requireAuth(projectId, authId);
        if (request == null) throw new IllegalArgumentException("Authentication configuration is required");
        if (request.getInstitutionId() != null && !request.getInstitutionId().equals(auth.getInstitutionId())) {
            throw new IllegalArgumentException("不能变更已有凭据的机构归属");
        }
        if (request.getManagementProjectId() != null && !request.getManagementProjectId().equals(auth.getManagementProjectId()))
            throw new IllegalArgumentException("不能变更已有凭据的管理归属项目");
        if (StringUtils.hasText(request.getAuthCode()) && !auth.getAuthCode().equals(request.getAuthCode().trim())) {
            throw new IllegalArgumentException("Authentication code cannot be changed");
        }
        if (StringUtils.hasText(request.getAuthType())
                && !auth.getAuthType().equals(normalizeAuthType(request.getAuthType()))) {
            throw new IllegalArgumentException("Authentication type cannot be changed");
        }
        GlobalProjectGrant grant = requestedGrant(auth, request);
        if (consoleAccess != null) {
            String module = projectId == null ? "institution-auth:" : "project-auth:";
            if (StringUtils.hasText(request.getSecret()) || StringUtils.hasText(request.getIdentifier())) {
                consoleAccess.requirePermission(module + "rotate", projectId);
            }
            if (request.getStatus() != null && !Objects.equals(request.getStatus(), auth.getStatus())) {
                consoleAccess.requirePermission(module + "status", projectId);
            }
        }
        applyAuthRequest(auth, request, false);
        updateAuth(auth);
        if (grant != null) {
            projectGrants.clear(authId);
            if (!grant.projectIds().isEmpty()) projectGrants.add(authId, grant.projectIds());
        }
        return toAuthDto(auth, false);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void deleteAuth(Long projectId, Long authId, HttpServletRequest request) {
        RuleProjectAuth auth = requireAuth(projectId, authId);
        if (ProjectAuthType.LEGACY_TOKEN.equals(auth.getAuthType())) {
            throw new IllegalArgumentException("兼容项目令牌请通过停用或轮换进行管理");
        }
        com.hengshucredit.rule.server.billing.ProductAccess.requireDeletable(jdbc, authId);
        if (projectId == null) {
            var subject = ProjectAuthContext.institution(auth.getInstitutionId(), authId, auth.getAuthCode(),
                    auth.getAuthType(), new ProjectAccessPolicy(), false);
            recordAccess(request, subject.withToken(null, null, "MANAGEMENT"), true, null);
        } else {
            recordManagementAccess(request, projectId, authId, null);
        }
        if (authMapper.delete(new LambdaQueryWrapper<RuleProjectAuth>().eq(RuleProjectAuth::getId, authId)
                .eq(RuleProjectAuth::getSftpRevision, auth.getSftpRevision())) != 1) {
            throw new IllegalArgumentException("凭据已变更，请刷新后重试");
        }
    }

    @Transactional
    public ProjectAuthDTO setAuthStatus(Long projectId, Long authId, Integer status) {
        if (status == null || (status != 0 && status != 1)) {
            throw new IllegalArgumentException("Authentication status must be 0 or 1");
        }
        RuleProjectAuth auth = requireAuth(projectId, authId);
        auth.setStatus(status);
        updateAuth(auth);
        return toAuthDto(auth, false);
    }

    @Transactional
    public ProjectAuthDTO regenerateAuthSecret(Long projectId, Long authId) {
        RuleProjectAuth auth = requireAuth(projectId, authId);
        if (!ProjectAuthType.API_KEY.equals(auth.getAuthType())
                && !ProjectAuthType.HMAC_SHA256.equals(auth.getAuthType())) {
            throw new IllegalArgumentException("Only API Key and HMAC credentials support automatic regeneration");
        }
        String secret = generateCredentialValue();
        if (ProjectAuthType.API_KEY.equals(auth.getAuthType())) {
            String lookupKey = credentialCipher.lookupKey(ProjectAuthType.API_KEY, secret);
            if (findAuthByLookupKey(lookupKey) != null) {
                throw new IllegalStateException("Unable to generate a unique API key");
            }
            auth.setLookupKey(lookupKey);
        }
        auth.setSecretCiphertext(credentialCipher.encrypt(secret));
        if (Boolean.TRUE.equals(auth.getSftpEnabled()))
            auth.setSftpPasswordHash(EngineSftpCredentials.hashPassword(secret));
        updateAuth(auth);
        return toAuthDto(auth, true);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ProjectAuthDTO getFullAuth(Long projectId, Long authId) {
        return toAuthDto(requireAuth(projectId, authId), true);
    }

    public IPage<ProjectAuthTokenDTO> pageTokens(Long projectId, Long authId, int pageNum, int pageSize) {
        requireAuth(projectId, authId);
        IPage<RuleProjectAuthToken> source = findTokenPage(projectId, authId, pageNum, pageSize);
        Page<ProjectAuthTokenDTO> result = new Page<>(pageNum, pageSize, source.getTotal());
        List<ProjectAuthTokenDTO> records = new ArrayList<>();
        for (RuleProjectAuthToken token : source.getRecords()) {
            records.add(toTokenDto(token, false));
        }
        result.setRecords(records);
        return result;
    }

    public ProjectAuthTokenDTO getFullToken(Long projectId, Long authId, Long tokenId) {
        requireAuth(projectId, authId);
        return toTokenDto(requireToken(projectId, authId, tokenId), true);
    }

    public ProjectAuthTokenDTO revokeToken(Long projectId, Long authId, Long tokenId) {
        requireAuth(projectId, authId);
        RuleProjectAuthToken token = requireToken(projectId, authId, tokenId);
        token.setStatus(0);
        token.setRevokedTime(currentDateTime());
        updateToken(token);
        return toTokenDto(token, false);
    }

    public IPage<RuleAuthAccessLog> pageAccessLogs(Long projectId, int pageNum, int pageSize,
                                                   String authType, String authCode, String tokenCode,
                                                   Integer success, String beginTime, String endTime) {
        requireProject(projectId);
        LambdaQueryWrapper<RuleAuthAccessLog> wrapper = new LambdaQueryWrapper<RuleAuthAccessLog>()
                .eq(RuleAuthAccessLog::getProjectId, projectId);
        if (StringUtils.hasText(authType)) wrapper.eq(RuleAuthAccessLog::getAuthType, authType);
        if (StringUtils.hasText(authCode)) wrapper.like(RuleAuthAccessLog::getAuthCode, authCode);
        if (StringUtils.hasText(tokenCode)) wrapper.like(RuleAuthAccessLog::getTokenCode, tokenCode);
        if (success != null) wrapper.eq(RuleAuthAccessLog::getSuccess, success);
        if (StringUtils.hasText(beginTime)) wrapper.ge(RuleAuthAccessLog::getCreateTime, beginTime + " 00:00:00");
        if (StringUtils.hasText(endTime)) wrapper.le(RuleAuthAccessLog::getCreateTime, endTime + " 23:59:59");
        wrapper.orderByDesc(RuleAuthAccessLog::getCreateTime);
        return accessLogMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
    }

    public boolean isTokenRequestAllowed(HttpServletRequest request) {
        return tokenRateLimiter.isAllowed(resolveClientIp(request), tokenCredentialFingerprint(request));
    }

    public void recordTokenFailure(HttpServletRequest request) {
        tokenRateLimiter.recordFailure(resolveClientIp(request), tokenCredentialFingerprint(request));
    }

    public void clearTokenFailures(HttpServletRequest request) {
        tokenRateLimiter.clearFailures(resolveClientIp(request), tokenCredentialFingerprint(request));
    }

    public RuleProjectAuth saveLegacyToken(RuleProject project, String token) {
        if (project == null || project.getId() == null || !StringUtils.hasText(token)) {
            throw new IllegalArgumentException("Project and legacy token are required");
        }
        String authCode = legacyAuthCode(project.getId());
        RuleProjectAuth auth = findAuthByCode(authCode);
        if (auth == null) {
            auth = new RuleProjectAuth();
            auth.setProjectId(project.getId());
            auth.setAuthCode(authCode);
            auth.setAuthName("默认访问令牌");
            auth.setAuthType(ProjectAuthType.LEGACY_TOKEN);
            auth.setTokenTtlSeconds(DEFAULT_TOKEN_TTL_SECONDS);
            auth.setTokenGraceSeconds(DEFAULT_TOKEN_GRACE_SECONDS);
            auth.setAsyncAccessLogEnabled(1);
            auth.setStatus(1);
            setSecret(auth, token, token);
            insertAuth(auth);
        } else {
            if (!project.getId().equals(auth.getProjectId())) {
                throw new IllegalStateException("Legacy authentication code belongs to another project");
            }
            // 轮换不改变停用状态，启用必须单独通过 project-auth:status。
            setSecret(auth, token, token);
            updateAuth(auth);
        }
        return auth;
    }

    public void recordAccess(HttpServletRequest request, ProjectAuthContext context,
                             boolean success, String failureReason) {
        if (request == null) return;
        RuleAuthAccessLog accessLog = new RuleAuthAccessLog();
        if (context != null) {
            accessLog.setProjectId(context.isInstitutionAccess() ? null : context.getProjectId());
            accessLog.setInstitutionId(context.getInstitutionId());
            accessLog.setProjectCode(context.getProjectCode());
            accessLog.setAuthId(context.getAuthId());
            accessLog.setAuthCode(context.getAuthCode());
            accessLog.setAuthType(context.getAuthType());
            accessLog.setTokenId(context.getTokenId());
            accessLog.setTokenCode(context.getTokenCode());
            accessLog.setAuthPhase(context.getAuthPhase());
        }
        accessLog.setRequestMethod(truncate(request.getMethod(), 16));
        accessLog.setRequestUri(truncate(request.getRequestURI(), 1024));
        accessLog.setRequestId(resolveRequestId(request));
        accessLog.setClientIp(truncate(resolveClientIp(request), 64));
        accessLog.setSuccess(success ? 1 : 0);
        accessLog.setFailureReason(success ? null : truncate(failureReason, 512));
        if (authAccessLogAsyncWriter != null
                && (context == null || context.isAsyncAccessLogEnabled())) {
            authAccessLogAsyncWriter.offer(accessLog);
        } else {
            try {
                insertAccessLog(accessLog);
            } catch (RuntimeException e) {
                log.error("Unable to persist project authentication access log", e);
            }
        }
    }

    public void recordManagementAccess(HttpServletRequest request, Long projectId,
                                       Long authId, Long tokenId) {
        RuleProject project = requireProject(projectId);
        RuleProjectAuth auth = requireAuth(projectId, authId);
        ProjectAuthContext context;
        boolean asyncLog = !Integer.valueOf(0).equals(auth.getAsyncAccessLogEnabled());
        ProjectAccessPolicy policy = ProjectAccessPolicy.parse(auth.getAccessPolicyJson());
        if (tokenId == null) {
            context = ProjectAuthContext.direct(project.getId(), project.getProjectCode(), auth.getId(),
                    auth.getAuthCode(), auth.getAuthType(), policy, asyncLog);
        } else {
            RuleProjectAuthToken token = requireToken(projectId, authId, tokenId);
            context = ProjectAuthContext.temporary(project.getId(), project.getProjectCode(), auth.getId(),
                    auth.getAuthCode(), auth.getAuthType(), token.getId(), token.getTokenCode(),
                    "MANAGEMENT", policy, asyncLog);
        }
        recordAccess(request, context, true, null);
    }

    public void recordLegacyManagementAccess(HttpServletRequest request, Long projectId) {
        RuleProjectAuth auth = findAuthByCode(legacyAuthCode(projectId));
        if (auth != null) {
            recordManagementAccess(request, projectId, auth.getId(), null);
        }
    }

    public int migrateLegacyTokens() {
        int migrated = 0;
        for (RuleProject project : findProjectsWithLegacyToken()) {
            String token = project.getAccessToken();
            if (!StringUtils.hasText(token)) continue;
            saveLegacyToken(project, token);
            project.setAccessToken(null);
            updateProject(project);
            migrated++;
        }
        return migrated;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void migrateLegacyTokensOnStartup() {
        int migrated = migrateLegacyTokens();
        if (migrated > 0) {
            log.info("Migrated {} legacy project access tokens to encrypted authentication records", migrated);
        }
    }

    protected RuleProjectAuth findEnabledAuthByLookupKey(String lookupKey) {
        return authMapper.selectOne(new LambdaQueryWrapper<RuleProjectAuth>()
                .eq(RuleProjectAuth::getLookupKey, lookupKey)
                .eq(RuleProjectAuth::getStatus, 1));
    }

    protected RuleProjectAuth findAuthByLookupKey(String lookupKey) {
        return authMapper.selectOne(new LambdaQueryWrapper<RuleProjectAuth>()
                .eq(RuleProjectAuth::getLookupKey, lookupKey));
    }

    protected List<RuleProjectAuth> findAuthsByProject(Long projectId) {
        return authMapper.selectList(new LambdaQueryWrapper<RuleProjectAuth>()
                .eq(RuleProjectAuth::getProjectId, projectId)
                .orderByDesc(RuleProjectAuth::getCreateTime));
    }

    protected List<RuleProjectAuth> findEnabledAuthByLookupKeys(List<String> lookupKeys) {
        if (lookupKeys == null || lookupKeys.isEmpty()) return Collections.emptyList();
        return authMapper.selectList(new LambdaQueryWrapper<RuleProjectAuth>()
                .in(RuleProjectAuth::getLookupKey, lookupKeys)
                .eq(RuleProjectAuth::getStatus, 1));
    }

    protected RuleProject findProjectById(Long projectId) {
        return projectMapper.selectById(projectId);
    }

    protected List<RuleProject> findProjectsWithLegacyToken() {
        return projectMapper.selectList(new LambdaQueryWrapper<RuleProject>()
                .isNotNull(RuleProject::getAccessToken)
                .ne(RuleProject::getAccessToken, ""));
    }

    protected RuleProjectAuth findAuthByCode(String authCode) {
        return authMapper.selectOne(new LambdaQueryWrapper<RuleProjectAuth>()
                .eq(RuleProjectAuth::getAuthCode, authCode));
    }

    protected RuleProjectAuth findAuthById(Long authId) {
        return authMapper.selectById(authId);
    }

    protected RuleProjectAuthToken findEnabledTokenByLookupKey(String lookupKey) {
        return tokenMapper.selectOne(new LambdaQueryWrapper<RuleProjectAuthToken>()
                .eq(RuleProjectAuthToken::getLookupKey, lookupKey)
                .eq(RuleProjectAuthToken::getStatus, 1));
    }

    protected RuleProjectAuthToken findTokenByLookupKey(String lookupKey) {
        return tokenMapper.selectOne(new LambdaQueryWrapper<RuleProjectAuthToken>()
                .eq(RuleProjectAuthToken::getLookupKey, lookupKey));
    }

    protected RuleProjectAuthToken findTokenById(Long tokenId) {
        return tokenMapper.selectById(tokenId);
    }

    protected IPage<RuleProjectAuthToken> findTokenPage(Long projectId, Long authId,
                                                        int pageNum, int pageSize) {
        return tokenMapper.selectPage(new Page<>(pageNum, pageSize),
                new LambdaQueryWrapper<RuleProjectAuthToken>()
                        .eq(RuleProjectAuthToken::getProjectId, projectId)
                        .eq(RuleProjectAuthToken::getAuthId, authId)
                        .orderByDesc(RuleProjectAuthToken::getIssuedTime).orderByDesc(RuleProjectAuthToken::getId));
    }

    protected void insertAuth(RuleProjectAuth auth) {
        try {
            authMapper.insert(auth);
        } catch (DuplicateKeyException duplicate) {
            throw new IllegalArgumentException("鉴权编码、凭据或 SFTP 登录名已被使用");
        }
    }

    protected void updateAuth(RuleProjectAuth auth) {
        long revision = auth.getSftpRevision() == null ? 0 : auth.getSftpRevision();
        auth.setSftpRevision(revision + 1);
        try {
            if (authMapper.update(auth, new LambdaQueryWrapper<RuleProjectAuth>()
                    .eq(RuleProjectAuth::getId, auth.getId()).eq(RuleProjectAuth::getSftpRevision, revision)) != 1)
                throw new IllegalArgumentException("凭据已变更，请刷新后重试");
        } catch (DuplicateKeyException duplicate) {
            throw new IllegalArgumentException("凭据或 SFTP 登录名已被使用");
        }
    }

    protected void updateProject(RuleProject project) {
        projectMapper.updateById(project);
    }

    protected void insertAccessLog(RuleAuthAccessLog accessLog) {
        accessLogMapper.insert(accessLog);
    }

    protected void insertToken(RuleProjectAuthToken token) {
        tokenMapper.insert(token);
    }

    protected void updateToken(RuleProjectAuthToken token) {
        tokenMapper.updateById(token);
    }

    protected LocalDateTime currentDateTime() {
        return LocalDateTime.now();
    }

    protected long currentEpochSeconds() {
        return System.currentTimeMillis() / 1000L;
    }

    protected long hmacTimeWindowSeconds() {
        return properties.getHmacTimeWindowSeconds();
    }

    protected boolean claimHmacNonce(Long authId, String nonce) {
        return replayGuard.claim(authId, nonce, hmacTimeWindowSeconds() * 2L + 1L);
    }

    protected boolean claimGlobalNonce(String keyId, String nonce) {
        return replayGuard != null && replayGuard.claimGlobal(keyId, nonce,
                globalAccessTimeWindowSeconds() * 2L + 1L);
    }

    protected long globalAccessTimeWindowSeconds() {
        ProjectAuthProperties.GlobalAccess global = properties.getGlobalAccess();
        return global == null ? 300L : global.getTimeWindowSeconds();
    }

    private ProjectAuthContext authenticateGlobalSignature(HttpServletRequest request) {
        ProjectAuthProperties.GlobalAccess global = properties.getGlobalAccess();
        if (global == null || !global.isEnabled() || isTokenEndpoint(request)) return null;
        String keyId = request.getHeader(GlobalAccessSignature.KEY_ID_HEADER);
        String timestampText = request.getHeader(GlobalAccessSignature.TIMESTAMP_HEADER);
        String nonce = request.getHeader(GlobalAccessSignature.NONCE_HEADER);
        String signature = request.getHeader(GlobalAccessSignature.SIGNATURE_HEADER);
        if (!StringUtils.hasText(keyId) || !keyId.equals(global.getKeyId())
                || !StringUtils.hasText(timestampText) || !StringUtils.hasText(nonce)
                || !StringUtils.hasText(signature) || keyId.length() > 128
                || nonce.length() > 128 || signature.length() > 512) {
            return null;
        }
        long timestamp;
        try {
            timestamp = Long.parseLong(timestampText);
        } catch (NumberFormatException e) {
            return null;
        }
        long now = currentEpochSeconds();
        long window = globalAccessTimeWindowSeconds();
        if (timestamp < now - window || timestamp > now + window) return null;
        if (!GlobalAccessSignature.verify(global.getPublicKey(), request.getMethod(), request.getRequestURI(),
                request.getQueryString(), timestampText, nonce, requestBody(request), signature)) {
            return null;
        }
        if (!claimGlobalNonce(keyId, nonce)) return null;
        return ProjectAuthContext.global(keyId, new ProjectAccessPolicy());
    }

    private boolean hasGlobalSignature(HttpServletRequest request) {
        return request.getHeader(GlobalAccessSignature.KEY_ID_HEADER) != null
                || request.getHeader(GlobalAccessSignature.TIMESTAMP_HEADER) != null
                || request.getHeader(GlobalAccessSignature.NONCE_HEADER) != null
                || request.getHeader(GlobalAccessSignature.SIGNATURE_HEADER) != null;
    }

    private ProjectAuthContext authenticateBasic(String encodedCredentials) {
        try {
            String credentials = new String(Base64.getDecoder().decode(encodedCredentials), StandardCharsets.UTF_8);
            int separator = credentials.indexOf(':');
            if (separator <= 0) return null;
            return authenticateBasicCredentials(
                    credentials.substring(0, separator), credentials.substring(separator + 1));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private RuleProjectAuth presentedAuth(HttpServletRequest request, String authorization) {
        if (startsWithIgnoreCase(authorization, "Basic ")) {
            String username = basicUsername(authorization.substring(6).trim());
            return StringUtils.hasText(username) ? findAuthByLookupKey(
                    credentialCipher.lookupKey(ProjectAuthType.BASIC, username)) : null;
        }
        if (request == null) return null;
        String accessKey = request.getHeader("X-Rule-Access-Key");
        if (StringUtils.hasText(accessKey)) {
            return findAuthByLookupKey(credentialCipher.lookupKey(ProjectAuthType.HMAC_SHA256, accessKey));
        }
        for (PresentedCredential credential : collectPresentedCredentials(request)) {
            RuleProjectAuth auth = findAuthByLookupKey(
                    credentialCipher.lookupKey(ProjectAuthType.API_KEY, credential.value));
            if (auth != null) return auth;
        }
        if (isTokenEndpoint(request) && request instanceof CachedBodyHttpServletRequest) {
            try {
                JSONObject json = JSON.parseObject(new String(
                        ((CachedBodyHttpServletRequest) request).getCachedBody(), StandardCharsets.UTF_8));
                String username = json.getString("username");
                if (StringUtils.hasText(username)) {
                    return findAuthByLookupKey(credentialCipher.lookupKey(ProjectAuthType.BASIC, username));
                }
            } catch (RuntimeException ignored) {
            }
        }
        return null;
    }

    private boolean isAccountDisabled(RuleProjectAuth auth) {
        if (auth == null) return false;
        if (!Integer.valueOf(1).equals(auth.getStatus())) return true;
        if (auth.getInstitutionId() != null) return !institutionActive(auth.getInstitutionId());
        RuleProject project = findProjectById(auth.getProjectId());
        return project == null || !Integer.valueOf(1).equals(project.getStatus());
    }

    private ProjectAuthContext authenticateBasicCredentials(String username, String password) {
        if (!StringUtils.hasText(username) || password == null) return null;
        RuleProjectAuth auth = findEnabledAuthByLookupKey(
                credentialCipher.lookupKey(ProjectAuthType.BASIC, username));
        if (!isUsable(auth, ProjectAuthType.BASIC) || !matchesSecret(auth, password)) return null;
        return directContext(auth);
    }

    private ProjectAuthContext authenticateBearerToken(String tokenValue) {
        if (!StringUtils.hasText(tokenValue)) return null;
        RuleProjectAuthToken token = findEnabledTokenByLookupKey(
                credentialCipher.lookupKey(ProjectAuthType.BEARER_TOKEN, tokenValue));
        if (token == null || !matchesToken(token, tokenValue)) return null;
        RuleProjectAuth auth = findAuthById(token.getAuthId());
        if (!isUsable(auth, auth == null ? null : auth.getAuthType())
                || !Objects.equals(token.getProjectId(), auth.getProjectId())) {
            return null;
        }
        LocalDateTime now = currentDateTime();
        if (token.getExpireTime() == null || token.getGraceExpireTime() == null
                || now.isAfter(token.getGraceExpireTime())) {
            return null;
        }
        String phase = now.isAfter(token.getExpireTime()) ? "GRACE" : "VALID";
        ProjectAuthContext context = directContext(auth);
        if (context == null) return null;
        if (tokenLastUsedCoalescer != null) {
            tokenLastUsedCoalescer.touch(token.getId(), now);
        } else {
            token.setLastUsedTime(now);
            try {
                updateToken(token);
            } catch (RuntimeException e) {
                log.warn("Unable to update project token last-used time: {}", token.getTokenCode(), e);
            }
        }
        return context.withToken(token.getId(), token.getTokenCode(), phase);
    }

    private ProjectAuthContext authenticateTokenBody(HttpServletRequest request) {
        if (!isTokenEndpoint(request) || !(request instanceof CachedBodyHttpServletRequest)) return null;
        byte[] body = ((CachedBodyHttpServletRequest) request).getCachedBody();
        if (body.length == 0) return null;
        try {
            JSONObject json = JSON.parseObject(new String(body, StandardCharsets.UTF_8));
            return authenticateBasicCredentials(json.getString("username"), json.getString("password"));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private ProjectAuthContext authenticateApiKey(HttpServletRequest request) {
        List<PresentedCredential> credentials = collectPresentedCredentials(request);
        if (credentials.isEmpty()) return null;
        Set<String> lookupKeys = new LinkedHashSet<>();
        for (PresentedCredential credential : credentials) {
            lookupKeys.add(credentialCipher.lookupKey(ProjectAuthType.API_KEY, credential.value));
        }
        List<RuleProjectAuth> matches = findEnabledAuthByLookupKeys(new ArrayList<>(lookupKeys));
        for (RuleProjectAuth auth : matches) {
            if (!isUsable(auth, ProjectAuthType.API_KEY)) continue;
            for (PresentedCredential credential : credentials) {
                if (auth.getLookupKey().equals(
                        credentialCipher.lookupKey(ProjectAuthType.API_KEY, credential.value))
                        && matchesApiKeyLocation(auth, credential)
                        && matchesSecret(auth, credential.value)) {
                    return directContext(auth);
                }
            }
        }
        return null;
    }

    private ProjectAuthContext authenticateHmac(HttpServletRequest request) {
        String accessKey = request.getHeader("X-Rule-Access-Key");
        String timestampText = request.getHeader("X-Rule-Timestamp");
        String nonce = request.getHeader("X-Rule-Nonce");
        String signature = request.getHeader("X-Rule-Signature");
        if (!StringUtils.hasText(timestampText) || !StringUtils.hasText(nonce)
                || !StringUtils.hasText(signature) || accessKey.length() > 128
                || nonce.length() > 128 || signature.length() != 64) {
            return null;
        }
        long timestamp;
        try {
            timestamp = Long.parseLong(timestampText);
        } catch (NumberFormatException e) {
            return null;
        }
        long now = currentEpochSeconds();
        long window = hmacTimeWindowSeconds();
        if (timestamp < now - window || timestamp > now + window) return null;

        RuleProjectAuth auth = findEnabledAuthByLookupKey(
                credentialCipher.lookupKey(ProjectAuthType.HMAC_SHA256, accessKey));
        if (!isUsable(auth, ProjectAuthType.HMAC_SHA256)) return null;
        String expected = HmacRequestSigner.signHex(
                credentialCipher.decrypt(auth.getSecretCiphertext()),
                request.getMethod(), request.getRequestURI(), request.getQueryString(),
                timestampText, nonce, requestBody(request));
        if (!MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                signature.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8))) {
            return null;
        }
        if (!claimHmacNonce(auth.getId(), nonce)) return null;
        return directContext(auth);
    }

    /** Recheck project scope and credential status when a different server takes over accepted work. */
    ProjectAuthContext queuedContext(long projectId, ExecutionDispatch dispatch) {
        if (dispatch.globalKeyId() != null) {
            var global = properties.getGlobalAccess();
            var project = projectId > 0 ? findProjectById(projectId) : null;
            return global != null && global.isEnabled() && dispatch.globalKeyId().equals(global.getKeyId())
                    && dispatch.institutionId() == null
                    && (projectId == 0 || project != null && Integer.valueOf(1).equals(project.getStatus()))
                    ? ProjectAuthContext.global(global.getKeyId(), new ProjectAccessPolicy()) : null;
        }
        var auth = findAuthById(dispatch.authId());
        if (auth == null || !Integer.valueOf(1).equals(auth.getStatus())
                || !Objects.equals(auth.getInstitutionId(), dispatch.institutionId())) return null;
        var context = directContext(auth);
        if (context == null) return null;
        if (context.isInstitutionAccess()) {
            if (!context.canAccessResourceProject(projectId) || !enabledResourceProject(projectId)) return null;
            context = context.withExecutionProject(projectId);
        } else if (!Objects.equals(context.getProjectId(), projectId)) return null;
        if (dispatch.tokenId() == null) return context;
        var token = findTokenById(dispatch.tokenId());
        if (token == null || !Integer.valueOf(1).equals(token.getStatus()) || !auth.getId().equals(token.getAuthId())
                || !Objects.equals(auth.getProjectId(), token.getProjectId()) || token.getExpireTime() == null || token.getGraceExpireTime() == null
                || currentDateTime().isAfter(token.getGraceExpireTime())) return null;
        return context.withToken(token.getId(), token.getTokenCode(),
                currentDateTime().isAfter(token.getExpireTime()) ? "GRACE" : "VALID");
    }

    private ProjectAuthContext directContext(RuleProjectAuth auth) {
        if (auth.getInstitutionId() != null) {
            if (auth.getProjectId() != null || !institutionActive(auth.getInstitutionId())) return null;
            GlobalProjectGrant grant = authenticatedGrant(auth);
            if (grant == null) return null;
            return ProjectAuthContext.institution(auth.getInstitutionId(), auth.getId(), auth.getAuthCode(), auth.getAuthType(),
                    ProjectAccessPolicy.parse(auth.getAccessPolicyJson()), !Integer.valueOf(0).equals(auth.getAsyncAccessLogEnabled()),
                    grant);
        }
        if (auth.getProjectId() == null) return null;
        RuleProject project = findProjectById(auth.getProjectId());
        if (project == null || !Integer.valueOf(1).equals(project.getStatus())) return null;
        return ProjectAuthContext.direct(project.getId(), project.getProjectCode(), auth.getId(),
                auth.getAuthCode(), auth.getAuthType(), ProjectAccessPolicy.parse(auth.getAccessPolicyJson()),
                !Integer.valueOf(0).equals(auth.getAsyncAccessLogEnabled()));
    }

    private boolean isUsable(RuleProjectAuth auth, String expectedType) {
        return auth != null
                && expectedType.equals(auth.getAuthType())
                && Integer.valueOf(1).equals(auth.getStatus());
    }

    protected boolean institutionActive(Long id) {
        RuleAuthInstitution institution = institutions.selectById(id);
        return institution != null && Integer.valueOf(1).equals(institution.getStatus());
    }

    private GlobalProjectGrant storedGrant(RuleProjectAuth auth) {
        var mode = GlobalProjectGrant.parse(auth.getProjectAccessMode());
        return new GlobalProjectGrant(mode, mode == GlobalProjectGrant.Mode.SELECTED
                ? Set.copyOf(projectGrants.projects(auth.getId())) : Set.of());
    }

    private GlobalProjectGrant authenticatedGrant(RuleProjectAuth auth) {
        var mode = GlobalProjectGrant.parse(auth.getProjectAccessMode());
        if (mode != GlobalProjectGrant.Mode.SELECTED) return new GlobalProjectGrant(mode, Set.of());
        var rows = projectGrants.atRevision(auth.getId(), auth.getSftpRevision());
        if (rows.isEmpty()) return null;
        var projects = rows.stream().map(RuleAuthProjectGrantMapper.Grant::projectId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
        return new GlobalProjectGrant(mode, projects);
    }

    private boolean enabledResourceProject(Long projectId) {
        if (projectId == null || projectId == 0) return true;
        RuleProject project = findProjectById(projectId);
        return project != null && Integer.valueOf(1).equals(project.getStatus());
    }

    public boolean mayExecuteInProject(RuleProjectAuth auth, Long ownerId) {
        if (auth == null || auth.getInstitutionId() == null || auth.getProjectId() != null
                || !Integer.valueOf(1).equals(auth.getStatus()) || !institutionActive(auth.getInstitutionId())) return false;
        var grant = authenticatedGrant(auth);
        return grant != null && grant.allows(ownerId) && enabledResourceProject(ownerId);
    }

    private void requireGrantManager(GlobalProjectGrant grant) {
        if (grant.mode() == GlobalProjectGrant.Mode.ALL) consoleAccess.requireUnrestrictedPermissions("project-auth:grant");
        for (Long id : grant.projectIds()) {
            consoleAccess.requireProject(id);
            consoleAccess.requirePermission("project-auth:grant", id);
        }
    }

    private GlobalProjectGrant requestedGrant(RuleProjectAuth auth, ProjectAuthSaveRequest request) {
        if (request.getProjectAccessMode() == null && request.getAccessProjectIds() == null) return null;
        if (auth.getInstitutionId() == null || request.getProjectAccessMode() == null)
            throw new IllegalArgumentException("访问范围仅可在全局项目鉴权中设置，并须指定模式");
        var grant = GlobalProjectGrant.requested(request.getProjectAccessMode(), request.getAccessProjectIds());
        requireGrantManager(grant);
        if (!grant.projectIds().isEmpty()) {
            var projects = projectMapper.selectByIds(grant.projectIds());
            if (projects.size() != grant.projectIds().size() || projects.stream().anyMatch(p -> !Integer.valueOf(1).equals(p.getStatus())))
                throw new IllegalArgumentException("指定项目不存在或未启用");
        }
        auth.setProjectAccessMode(grant.mode().name());
        return grant;
    }

    private boolean matchesSecret(RuleProjectAuth auth, String presented) {
        String expected = credentialCipher.decrypt(auth.getSecretCiphertext());
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                presented.getBytes(StandardCharsets.UTF_8));
    }

    private boolean matchesToken(RuleProjectAuthToken token, String presented) {
        String expected = credentialCipher.decrypt(token.getTokenCiphertext());
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                presented.getBytes(StandardCharsets.UTF_8));
    }

    private boolean matchesApiKeyLocation(RuleProjectAuth auth, PresentedCredential credential) {
        if (!StringUtils.hasText(auth.getConfigJson())) return false;
        JSONObject config = JSON.parseObject(auth.getConfigJson());
        String placement = config.getString("placement");
        String parameterName = config.getString("parameterName");
        if (!credential.placement.equalsIgnoreCase(placement)) return false;
        return "HEADER".equalsIgnoreCase(placement)
                ? credential.name.equalsIgnoreCase(parameterName)
                : credential.name.equals(parameterName);
    }

    private List<PresentedCredential> collectPresentedCredentials(HttpServletRequest request) {
        List<PresentedCredential> credentials = new ArrayList<>();
        Enumeration<String> headerNames = request.getHeaderNames();
        while (headerNames != null && headerNames.hasMoreElements()) {
            String name = headerNames.nextElement();
            if (!isApiKeyHeaderCandidate(name)) continue;
            addCredential(credentials, "HEADER", name, request.getHeader(name));
        }
        Enumeration<String> parameterNames = request.getParameterNames();
        while (parameterNames != null && parameterNames.hasMoreElements()) {
            String name = parameterNames.nextElement();
            addCredential(credentials, "QUERY", name, request.getParameter(name));
        }
        return credentials;
    }

    private boolean isApiKeyHeaderCandidate(String name) {
        if (!StringUtils.hasText(name)
                || "Authorization".equalsIgnoreCase(name)
                || "Accept".equalsIgnoreCase(name)
                || "Connection".equalsIgnoreCase(name)
                || "Content-Length".equalsIgnoreCase(name)
                || "Content-Type".equalsIgnoreCase(name)
                || "Host".equalsIgnoreCase(name)
                || "User-Agent".equalsIgnoreCase(name)
                || "X-Request-Id".equalsIgnoreCase(name)
                || name.regionMatches(true, 0, "X-Forwarded-", 0, 12)) {
            return false;
        }
        return "X-Rule-Api-Key".equalsIgnoreCase(name)
                || !name.regionMatches(true, 0, "X-Rule-", 0, 7);
    }

    private void addCredential(List<PresentedCredential> credentials, String placement,
                               String name, String value) {
        if (StringUtils.hasText(name) && StringUtils.hasText(value)) {
            credentials.add(new PresentedCredential(placement, name, value));
        }
    }

    private String extractLegacyToken(HttpServletRequest request, String authorization) {
        String token = request.getHeader("X-Rule-Token");
        return StringUtils.hasText(token) ? token : request.getParameter("token");
    }

    private byte[] requestBody(HttpServletRequest request) {
        byte[] cachedBody = CachedBodyHttpServletRequest.cachedBody(request);
        return cachedBody == null ? new byte[0] : cachedBody;
    }

    private String resolveRequestId(HttpServletRequest request) {
        String requestId = request.getHeader("X-Request-Id");
        if (!StringUtils.hasText(requestId)) {
            Object existing = request.getAttribute("requestId");
            requestId = existing == null ? UUID.randomUUID().toString() : String.valueOf(existing);
        }
        requestId = truncate(requestId, 128);
        request.setAttribute("requestId", requestId);
        return requestId;
    }

    protected String resolveClientIp(HttpServletRequest request) {
        return clientAddressResolver == null ? request.getRemoteAddr() : clientAddressResolver.resolve(request);
    }

    private String truncate(String value, int maxLength) {
        return value == null || value.length() <= maxLength ? value : value.substring(0, maxLength);
    }

    private boolean isTokenEndpoint(HttpServletRequest request) {
        return request != null && "/api/rule/auth/token".equals(request.getRequestURI());
    }

    private int tokenTtlSeconds(RuleProjectAuth auth) {
        return auth.getTokenTtlSeconds() == null ? DEFAULT_TOKEN_TTL_SECONDS : auth.getTokenTtlSeconds();
    }

    private int tokenGraceSeconds(RuleProjectAuth auth) {
        return auth.getTokenGraceSeconds() == null ? DEFAULT_TOKEN_GRACE_SECONDS : auth.getTokenGraceSeconds();
    }

    private String generateTokenValue() {
        byte[] bytes = new byte[32];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private String tokenCredentialFingerprint(HttpServletRequest request) {
        String authorization = request.getHeader("Authorization");
        String locator = null;
        if (startsWithIgnoreCase(authorization, "Basic ")) {
            locator = basicUsername(authorization.substring(6).trim());
            if (locator != null) locator = "BASIC:" + locator;
        }
        if (locator == null && StringUtils.hasText(request.getHeader("X-Rule-Access-Key"))) {
            locator = "HMAC:" + request.getHeader("X-Rule-Access-Key");
        }
        if (locator == null && isTokenEndpoint(request) && request instanceof CachedBodyHttpServletRequest) {
            try {
                JSONObject json = JSON.parseObject(new String(
                        ((CachedBodyHttpServletRequest) request).getCachedBody(), StandardCharsets.UTF_8));
                if (StringUtils.hasText(json.getString("username"))) {
                    locator = "BASIC:" + json.getString("username");
                }
            } catch (RuntimeException ignored) {
            }
        }
        if (locator == null) {
            String token = StringUtils.hasText(authorization) ? authorization : request.getHeader("X-Rule-Token");
            if (!StringUtils.hasText(token)) token = request.getQueryString();
            if (!StringUtils.hasText(token)) token = customCredentialLocator(request);
            if (!StringUtils.hasText(token)) {
                token = HmacRequestSigner.sha256Hex(requestBody(request));
            }
            locator = "PRESENTED:" + token;
        }
        return credentialCipher.lookupKey("TOKEN_RATE", locator);
    }

    private String customCredentialLocator(HttpServletRequest request) {
        StringBuilder locator = new StringBuilder();
        Enumeration<String> headerNames = request.getHeaderNames();
        while (headerNames != null && headerNames.hasMoreElements()) {
            String name = headerNames.nextElement();
            if (name.regionMatches(true, 0, "X-", 0, 2)
                    && !"X-Forwarded-For".equalsIgnoreCase(name)
                    && !"X-Request-Id".equalsIgnoreCase(name)) {
                locator.append(name.toLowerCase(Locale.ROOT)).append('=')
                        .append(request.getHeader(name)).append('&');
            }
        }
        return locator.length() == 0 ? null : locator.toString();
    }

    private String basicUsername(String encodedCredentials) {
        try {
            String credentials = new String(Base64.getDecoder().decode(encodedCredentials), StandardCharsets.UTF_8);
            int separator = credentials.indexOf(':');
            return separator <= 0 ? null : credentials.substring(0, separator);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private boolean startsWithIgnoreCase(String value, String prefix) {
        return value != null && value.regionMatches(true, 0, prefix, 0, prefix.length());
    }

    private void applyAuthRequest(RuleProjectAuth auth, ProjectAuthSaveRequest request, boolean creating) {
        if (StringUtils.hasText(request.getAuthName())) {
            auth.setAuthName(request.getAuthName().trim());
        } else if (creating) {
            auth.setAuthName(auth.getAuthCode());
        }
        auth.setTokenTtlSeconds(resolvePositiveSeconds(request.getTokenTtlSeconds(),
                auth.getTokenTtlSeconds(), DEFAULT_TOKEN_TTL_SECONDS, "Token validity"));
        auth.setTokenGraceSeconds(resolveNonNegativeSeconds(request.getTokenGraceSeconds(),
                auth.getTokenGraceSeconds(), DEFAULT_TOKEN_GRACE_SECONDS, "Token grace period"));
        if (request.getStatus() != null) {
            if (request.getStatus() != 0 && request.getStatus() != 1) {
                throw new IllegalArgumentException("Authentication status must be 0 or 1");
            }
            auth.setStatus(request.getStatus());
        } else if (creating) {
            auth.setStatus(1);
        }
        if (request.getAccessPolicyJson() != null) {
            auth.setAccessPolicyJson(ProjectAccessPolicy.parse(request.getAccessPolicyJson()).toJson());
        } else if (creating) {
            auth.setAccessPolicyJson(null);
        }
        if (request.getAsyncAccessLogEnabled() != null) {
            if (request.getAsyncAccessLogEnabled() != 0 && request.getAsyncAccessLogEnabled() != 1) {
                throw new IllegalArgumentException("asyncAccessLogEnabled 必须为 0 或 1");
            }
            auth.setAsyncAccessLogEnabled(request.getAsyncAccessLogEnabled());
        } else if (creating) {
            auth.setAsyncAccessLogEnabled(1);
        }

        String identifier = currentIdentifier(auth, request.getIdentifier());
        String secret = currentSecret(auth, request.getSecret());
        if (ProjectAuthType.BASIC.equals(auth.getAuthType())) {
            requireText(identifier, "Basic username is required");
            requireText(secret, "Basic password is required");
            auth.setConfigJson(null);
        } else if (ProjectAuthType.HMAC_SHA256.equals(auth.getAuthType())) {
            if (!StringUtils.hasText(identifier) && creating) identifier = "AK_" + generateCredentialValue();
            if (!StringUtils.hasText(secret) && creating) secret = generateCredentialValue();
            requireText(identifier, "HMAC access key is required");
            requireText(secret, "HMAC secret is required");
            auth.setConfigJson(null);
        } else if (ProjectAuthType.API_KEY.equals(auth.getAuthType())) {
            if (!StringUtils.hasText(secret) && creating) secret = generateCredentialValue();
            requireText(secret, "API key is required");
            identifier = null;
            auth.setConfigJson(apiKeyConfig(auth.getConfigJson(), request));
        }

        String lookupIdentifier = identifier == null ? secret : identifier;
        String lookupKey = credentialCipher.lookupKey(auth.getAuthType(), lookupIdentifier);
        RuleProjectAuth existing = findAuthByLookupKey(lookupKey);
        if (existing != null && (auth.getId() == null || !auth.getId().equals(existing.getId()))) {
            throw new IllegalArgumentException("Authentication credential already exists");
        }
        auth.setLookupKey(lookupKey);
        auth.setIdentifierCiphertext(credentialCipher.encrypt(identifier));
        auth.setSecretCiphertext(credentialCipher.encrypt(secret));
        configureSftp(auth, request, identifier, secret);
    }

    private void configureSftp(RuleProjectAuth auth, ProjectAuthSaveRequest request, String identifier, String secret) {
        if (request.getSftpEnabled() != null) auth.setSftpEnabled(request.getSftpEnabled());
        if (!Boolean.TRUE.equals(auth.getSftpEnabled())) {
            auth.setSftpPasswordHash(null);
            auth.setSftpLoginHash(null);
            return;
        }
        if (ProjectAuthType.LEGACY_TOKEN.equals(auth.getAuthType()))
            throw new IllegalArgumentException("SFTP 密码登录请选择 Basic、API Key 或 HMAC 鉴权");
        if (ProjectAuthType.BASIC.equals(auth.getAuthType()) || ProjectAuthType.HMAC_SHA256.equals(auth.getAuthType())) {
            EngineSftpCredentials.validateLogin(identifier, storageLogin);
            auth.setSftpLoginHash(EngineSftpCredentials.loginHash(identifier));
        } else {
            if (auth.getSftpLogin() == null) auth.setSftpLogin("auth-" + UUID.randomUUID());
            auth.setSftpLoginHash(EngineSftpCredentials.loginHash(auth.getSftpLogin()));
        }
        if (auth.getSftpPasswordHash() == null || StringUtils.hasText(request.getSecret())) {
            auth.setSftpPasswordHash(EngineSftpCredentials.hashPassword(secret));
        }
    }

    private String normalizeAuthType(String authType) {
        if (!StringUtils.hasText(authType)) throw new IllegalArgumentException("Authentication type is required");
        String normalized = authType.trim().toUpperCase(Locale.ROOT);
        if (!ProjectAuthType.LEGACY_TOKEN.equals(normalized)
                && !ProjectAuthType.API_KEY.equals(normalized)
                && !ProjectAuthType.BASIC.equals(normalized)
                && !ProjectAuthType.HMAC_SHA256.equals(normalized)) {
            throw new IllegalArgumentException("Unsupported authentication type");
        }
        return normalized;
    }

    private String currentIdentifier(RuleProjectAuth auth, String requested) {
        if (StringUtils.hasText(requested)) return requested;
        return auth.getIdentifierCiphertext() == null ? null
                : credentialCipher.decrypt(auth.getIdentifierCiphertext());
    }

    private String currentSecret(RuleProjectAuth auth, String requested) {
        if (StringUtils.hasText(requested)) return requested;
        return auth.getSecretCiphertext() == null ? null : credentialCipher.decrypt(auth.getSecretCiphertext());
    }

    private String apiKeyConfig(String currentConfig, ProjectAuthSaveRequest request) {
        JSONObject config = StringUtils.hasText(currentConfig) ? JSON.parseObject(currentConfig) : new JSONObject();
        String placement = StringUtils.hasText(request.getPlacement())
                ? request.getPlacement().trim().toUpperCase(Locale.ROOT)
                : config.getString("placement");
        if (!StringUtils.hasText(placement)) placement = "HEADER";
        if (!"HEADER".equals(placement) && !"QUERY".equals(placement)) {
            throw new IllegalArgumentException("API key placement must be HEADER or QUERY");
        }
        String parameterName = StringUtils.hasText(request.getParameterName())
                ? request.getParameterName().trim()
                : config.getString("parameterName");
        if (!StringUtils.hasText(parameterName)) parameterName = "X-Rule-Api-Key";
        config.put("placement", placement);
        config.put("parameterName", parameterName);
        return config.toJSONString();
    }

    private ProjectAuthDTO toAuthDto(RuleProjectAuth auth, boolean full) {
        RuleAuthInstitution owner = auth.getInstitutionId() == null ? null : institutions.selectById(auth.getInstitutionId());
        var ids = auth.getInstitutionId() != null && "SELECTED".equals(auth.getProjectAccessMode())
                ? projectGrants.projects(auth.getId()) : List.<Long>of();
        return toAuthDto(auth, full, owner == null ? null : owner.getInstitutionName(), ids);
    }

    private ProjectAuthDTO toAuthDto(RuleProjectAuth auth, boolean full, String institutionName, List<Long> projects) {
        ProjectAuthDTO dto = new ProjectAuthDTO();
        dto.setId(auth.getId());
        dto.setProjectId(auth.getProjectId());
        dto.setInstitutionId(auth.getInstitutionId());
        dto.setInstitutionName(institutionName);
        if (auth.getInstitutionId() != null) {
            dto.setProjectAccessMode(GlobalProjectGrant.parse(auth.getProjectAccessMode()).name());
            dto.setAccessProjectIds(projects);
        }
        dto.setSftpEnabled(Boolean.TRUE.equals(auth.getSftpEnabled()));
        dto.setManagementProjectId(auth.getManagementProjectId());
        dto.setAuthCode(auth.getAuthCode());
        dto.setAuthName(auth.getAuthName());
        dto.setAuthType(auth.getAuthType());
        String identifier = full && auth.getIdentifierCiphertext() != null
                ? credentialCipher.decrypt(auth.getIdentifierCiphertext()) : null;
        dto.setIdentifierMasked(mask(auth.getIdentifierCiphertext()));
        if (Boolean.TRUE.equals(auth.getSftpEnabled())) {
            if (ProjectAuthType.API_KEY.equals(auth.getAuthType())) dto.setSftpLogin(auth.getSftpLogin());
            else if (full) dto.setSftpLogin(identifier);
        }
        dto.setSecretMasked(mask(auth.getSecretCiphertext()));
        if (full) {
            dto.setIdentifier(identifier);
            dto.setSecret(credentialCipher.decrypt(auth.getSecretCiphertext()));
        }
        if (StringUtils.hasText(auth.getConfigJson())) {
            JSONObject config = JSON.parseObject(auth.getConfigJson());
            dto.setPlacement(config.getString("placement"));
        dto.setParameterName(config.getString("parameterName"));
        }
        dto.setAccessPolicyJson(auth.getAccessPolicyJson());
        dto.setAsyncAccessLogEnabled(auth.getAsyncAccessLogEnabled());
        dto.setTokenTtlSeconds(auth.getTokenTtlSeconds());
        dto.setTokenGraceSeconds(auth.getTokenGraceSeconds());
        dto.setStatus(auth.getStatus());
        dto.setCreateTime(auth.getCreateTime());
        dto.setUpdateTime(auth.getUpdateTime());
        return dto;
    }

    private ProjectAuthTokenDTO toTokenDto(RuleProjectAuthToken token, boolean full) {
        ProjectAuthTokenDTO dto = new ProjectAuthTokenDTO();
        dto.setId(token.getId());
        dto.setProjectId(token.getProjectId());
        dto.setAuthId(token.getAuthId());
        dto.setTokenCode(token.getTokenCode());
        dto.setTokenMasked(mask(token.getTokenCiphertext()));
        if (full) dto.setAccessToken(credentialCipher.decrypt(token.getTokenCiphertext()));
        dto.setIssuedTime(token.getIssuedTime());
        dto.setExpireTime(token.getExpireTime());
        dto.setGraceExpireTime(token.getGraceExpireTime());
        dto.setLastUsedTime(token.getLastUsedTime());
        dto.setRevokedTime(token.getRevokedTime());
        dto.setStatus(token.getStatus());
        return dto;
    }

    private RuleProject requireProject(Long projectId) {
        RuleProject project = projectId == null ? null : findProjectById(projectId);
        if (project == null) throw new IllegalArgumentException("Project not found");
        return project;
    }

    private RuleProjectAuth requireAuth(Long projectId, Long authId) {
        if (projectId != null) requireProject(projectId);
        RuleProjectAuth auth = authId == null ? null : findAuthById(authId);
        if (auth == null || !Objects.equals(projectId, auth.getProjectId())
                || ((projectId == null) != (auth.getInstitutionId() != null))) {
            throw new IllegalArgumentException("Authentication configuration not found for project");
        }
        if (auth.getInstitutionId() != null) requireGrantManager(storedGrant(auth));
        return auth;
    }

    private RuleProjectAuthToken requireToken(Long projectId, Long authId, Long tokenId) {
        RuleProjectAuthToken token = tokenId == null ? null : findTokenById(tokenId);
        if (token == null || !projectId.equals(token.getProjectId()) || !authId.equals(token.getAuthId())) {
            throw new IllegalArgumentException("Project token not found for authentication configuration");
        }
        return token;
    }

    private int resolvePositiveSeconds(Integer requested, Integer current, int defaultValue, String label) {
        int value = requested != null ? requested : current != null ? current : defaultValue;
        if (value <= 0) throw new IllegalArgumentException(label + " must be greater than zero");
        return value;
    }

    private int resolveNonNegativeSeconds(Integer requested, Integer current, int defaultValue, String label) {
        int value = requested != null ? requested : current != null ? current : defaultValue;
        if (value < 0) throw new IllegalArgumentException(label + " cannot be negative");
        return value;
    }

    private void requireText(String value, String message) {
        if (!StringUtils.hasText(value)) throw new IllegalArgumentException(message);
    }

    private String mask(String value) {
        if (!StringUtils.hasText(value)) return null;
        return "****";
    }

    private String generateCredentialValue() {
        byte[] bytes = new byte[24];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private void setSecret(RuleProjectAuth auth, String identifier, String secret) {
        auth.setLookupKey(credentialCipher.lookupKey(auth.getAuthType(), identifier));
        auth.setIdentifierCiphertext(credentialCipher.encrypt(identifier));
        auth.setSecretCiphertext(credentialCipher.encrypt(secret));
    }

    private String legacyAuthCode(Long projectId) {
        return "LEGACY_" + projectId;
    }

    private static class PresentedCredential {
        private final String placement;
        private final String name;
        private final String value;

        private PresentedCredential(String placement, String name, String value) {
            this.placement = placement;
            this.name = name;
            this.value = value;
        }
    }
}
