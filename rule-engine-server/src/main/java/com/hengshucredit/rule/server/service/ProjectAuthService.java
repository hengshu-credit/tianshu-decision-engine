package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.core.trace.ServiceTrace;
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

/** 维护项目或机构访问凭据，处理授权、身份核验及令牌生命周期。 */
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

    /**
     * 初始化项目鉴权账户的运行参数。
     *
     * @param credentialCipher 凭据加密器
     */
    public ProjectAuthService(CredentialCipher credentialCipher) {
        this.credentialCipher = credentialCipher;
    }

    /**
     * 识别业务请求使用的鉴权方式，验签后返回访问身份与授权范围。
     *
     * @param request 当前HTTP请求，提供请求头、路径及已验证的身份信息
     * @return 当前请求的访问身份及授权项目，无可用值时返回 null
     */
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

    /**
     * 将鉴权失败原因转换为对外接口状态。
     *
     * @param request 当前HTTP请求，提供请求头、路径及已验证的身份信息
     * @return 开放接口状态
     */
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

    /**
     * 核对旧版项目令牌并建立兼容身份。调用入口见 {@code authenticate}。
     *
     * @param token 用于核验访问身份的令牌
     * @return 当前请求的访问身份及授权项目，无可用值时返回 null
     */
    public ProjectAuthContext authenticateLegacyToken(String token) {
        if (!StringUtils.hasText(token)) return null;
        RuleProjectAuth auth = findEnabledAuthByLookupKey(
                credentialCipher.lookupKey(ProjectAuthType.LEGACY_TOKEN, token));
        if (!isUsable(auth, ProjectAuthType.LEGACY_TOKEN) || !matchesSecret(auth, token)) {
            return null;
        }
        return directContext(auth);
    }

    /**
     * 按项目读取历史令牌。调用入口见 {@code RuleProjectService.getFullToken}。
     *
     * @param projectId 业务所属项目的主键
     * @return 旧版项目令牌，无可用值时返回 null
     */
    public String getLegacyToken(Long projectId) {
        if (projectId == null) return null;
        RuleProjectAuth auth = findAuthByCode(legacyAuthCode(projectId));
        if (auth == null || !projectId.equals(auth.getProjectId())) return null;
        return credentialCipher.decrypt(auth.getSecretCiphertext());
    }

    /**
     * 依据已验证的长期凭据签发临时访问令牌。
     *
     * @param context 已核验的调用身份、项目范围和凭据归属
     * @return 项目令牌响应
     */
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

    /**
     * 签发用于管理操作的临时令牌。
     *
     * @param projectId 业务所属项目的主键
     * @param authId 鉴权账户主键
     * @return 项目访问令牌数据对象
     */
    @Transactional
    public ProjectAuthTokenDTO issueManagementToken(Long projectId, Long authId) {
        RuleProjectAuth auth = requireEnabledTokenAuth(projectId, authId);
        return toTokenDto(persistToken(auth, generateTokenValue()), true);
    }

    /**
     * 检查目标凭据是否启用令牌签发。供 {@code issueToken} 使用。
     *
     * @param projectId 业务所属项目的主键
     * @param authId 鉴权账户主键
     * @return 项目鉴权
     */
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

    /**
     * 保存已签发令牌及其关联身份和有效期。供 {@code issueToken} 使用。
     *
     * @param auth 项目或机构访问身份的配置记录
     * @param tokenValue 令牌值
     * @return 项目鉴权令牌
     */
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

    /**
     * 列出目标项目下的鉴权配置。调用入口见 {@code RuleProjectService.exportApiDoc}。
     *
     * @param projectId 业务所属项目的主键
     * @return 项目鉴权数据对象列表
     */
    public List<ProjectAuthDTO> listAuths(Long projectId) {
        requireProject(projectId);
        List<ProjectAuthDTO> result = new ArrayList<>();
        for (RuleProjectAuth auth : findAuthsByProject(projectId)) {
            result.add(toAuthDto(auth, false));
        }
        return result;
    }

    /**
     * 创建项目鉴权账户并初始化对应凭据。
     *
     * @param projectId 业务所属项目的主键
     * @param request 项目鉴权保存请求
     * @return 项目鉴权数据对象
     * @throws IllegalArgumentException 机构凭据请在项目管理的全局项目鉴权入口创建
     */
    @Transactional
    public ProjectAuthDTO createAuth(Long projectId, ProjectAuthSaveRequest request) {
        requireProject(projectId);
        if (request != null && (request.getInstitutionId() != null || StringUtils.hasText(request.getInstitutionName())))
            throw new IllegalArgumentException("机构凭据请在项目管理的全局项目鉴权入口创建");
        return createCredential(projectId, null, request);
    }

    /**
     * 读取机构级鉴权账户及其授权范围。
     *
     * @return 项目鉴权数据对象列表
     */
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

    /**
     * 创建机构身份及其可访问的项目授权。
     *
     * @param request 项目鉴权保存请求
     * @return 项目鉴权数据对象
     */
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

    /**
     * 按选择的认证方式生成凭据内容。供 {@code createAuth} 使用。
     *
     * @param projectId 业务所属项目的主键
     * @param institutionId 机构主键
     * @param request 项目鉴权保存请求
     * @return 项目鉴权数据对象
     */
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

    /**
     * 更新鉴权配置并校验涉及的权限变更。调用入口见 {@code saveLegacyToken}。
     *
     * @param projectId 业务所属项目的主键
     * @param authId 鉴权账户主键
     * @param request 项目鉴权保存请求
     * @return 项目鉴权数据对象
     */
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

    /**
     * 删除指定鉴权配置并处理相关令牌。
     *
     * @param projectId 业务所属项目的主键
     * @param authId 鉴权账户主键
     * @param request 当前HTTP请求，提供请求头、路径及已验证的身份信息
     */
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

    /**
     * 更新鉴权账户的启用状态。
     *
     * @param projectId 业务所属项目的主键
     * @param authId 鉴权账户主键
     * @param status 状态值
     * @return 项目鉴权数据对象
     */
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

    /**
     * 重新生成所选账户的访问密钥。
     *
     * @param projectId 业务所属项目的主键
     * @param authId 鉴权账户主键
     * @return 项目鉴权数据对象
     */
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

    /**
     * 读取完整鉴权。
     *
     * @param projectId 业务所属项目的主键
     * @param authId 鉴权账户主键
     * @return 项目鉴权数据对象
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ProjectAuthDTO getFullAuth(Long projectId, Long authId) {
        return toAuthDto(requireAuth(projectId, authId), true);
    }

    /**
     * 按鉴权账户分页查看令牌。
     *
     * @param projectId 业务所属项目的主键
     * @param authId 鉴权账户主键
     * @param pageNum 查询页码
     * @param pageSize 每页返回的记录数
     * @return 项目访问令牌数据对象的当前页记录和分页信息
     */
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

    /**
     * 经访问控制后读取完整令牌。
     *
     * @param projectId 业务所属项目的主键
     * @param authId 鉴权账户主键
     * @param tokenId 令牌记录主键
     * @return 项目访问令牌数据对象
     */
    public ProjectAuthTokenDTO getFullToken(Long projectId, Long authId, Long tokenId) {
        requireAuth(projectId, authId);
        return toTokenDto(requireToken(projectId, authId, tokenId), true);
    }

    /**
     * 主动撤销已签发的临时令牌。
     *
     * @param projectId 业务所属项目的主键
     * @param authId 鉴权账户主键
     * @param tokenId 令牌记录主键
     * @return 项目访问令牌数据对象
     */
    public ProjectAuthTokenDTO revokeToken(Long projectId, Long authId, Long tokenId) {
        requireAuth(projectId, authId);
        RuleProjectAuthToken token = requireToken(projectId, authId, tokenId);
        token.setStatus(0);
        token.setRevokedTime(currentDateTime());
        updateToken(token);
        return toTokenDto(token, false);
    }

    /**
     * 按条件查询鉴权访问日志。
     *
     * @param projectId 业务所属项目的主键
     * @param pageNum 查询页码
     * @param pageSize 每页返回的记录数
     * @param authType 调用方使用的鉴权方式
     * @param authCode 鉴权账户编码
     * @param tokenCode 令牌编码
     * @param success 本次处理是否成功
     * @param beginTime 开始时间
     * @param endTime 时间范围终点
     * @return 规则鉴权访问日志的当前页记录和分页信息
     */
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

    /**
     * 判断当前认证方式是否允许申请临时令牌。
     *
     * @param request 当前HTTP请求，提供请求头、路径及已验证的身份信息
     * @return 当前认证方式是否允许申请临时令牌
     */
    public boolean isTokenRequestAllowed(HttpServletRequest request) {
        return tokenRateLimiter.isAllowed(resolveClientIp(request), tokenCredentialFingerprint(request));
    }

    /**
     * 累计令牌使用失败的次数。
     *
     * @param request 当前HTTP请求，提供请求头、路径及已验证的身份信息
     */
    public void recordTokenFailure(HttpServletRequest request) {
        tokenRateLimiter.recordFailure(resolveClientIp(request), tokenCredentialFingerprint(request));
    }

    /**
     * 清理令牌验证失败计数。
     *
     * @param request 当前HTTP请求，提供请求头、路径及已验证的身份信息
     */
    public void clearTokenFailures(HttpServletRequest request) {
        tokenRateLimiter.clearFailures(resolveClientIp(request), tokenCredentialFingerprint(request));
    }

    /**
     * 以兼容格式保存旧版令牌。调用入口见 {@code migrateLegacyTokens}。
     *
     * @param project 业务项目配置
     * @param token 用于核验访问身份的令牌
     * @return 项目鉴权
     */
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

    /**
     * 记录业务接入的鉴权结果。调用入口见 {@code deleteAuth}。
     *
     * @param request 当前HTTP请求，提供请求头、路径及已验证的身份信息
     * @param context 已核验的调用身份、项目范围和凭据归属
     * @param success 本次处理是否成功
     * @param failureReason 失败原因
     */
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

    /**
     * 登记控制台对凭据的管理操作。调用入口见 {@code deleteAuth}。
     *
     * @param request 当前HTTP请求，提供请求头、路径及已验证的身份信息
     * @param projectId 业务所属项目的主键
     * @param authId 鉴权账户主键
     * @param tokenId 令牌记录主键
     */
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

    /**
     * 记录针对历史令牌的管理操作。
     *
     * @param request 当前HTTP请求，提供请求头、路径及已验证的身份信息
     * @param projectId 业务所属项目的主键
     */
    public void recordLegacyManagementAccess(HttpServletRequest request, Long projectId) {
        RuleProjectAuth auth = findAuthByCode(legacyAuthCode(projectId));
        if (auth != null) {
            recordManagementAccess(request, projectId, auth.getId(), null);
        }
    }

    /**
     * 把原有项目令牌迁移到统一凭据配置。调用入口见 {@code migrateLegacyTokensOnStartup}。
     *
     * @return 本次完成迁移的令牌数量
     */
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

    /** 启动时检查是否有待迁移的旧令牌。应用收到相应事件后调用。 */
    @EventListener(ApplicationReadyEvent.class)
    public void migrateLegacyTokensOnStartup() {
        int migrated = migrateLegacyTokens();
        if (migrated > 0) {
            log.info("Migrated {} legacy project access tokens to encrypted authentication records", migrated);
        }
    }

    /**
     * 按查找键获取已启用的鉴权配置。供 {@code authenticateHmac} 使用。
     *
     * @param lookupKey 查询键
     * @return 项目鉴权
     */
    protected RuleProjectAuth findEnabledAuthByLookupKey(String lookupKey) {
        return authMapper.selectOne(new LambdaQueryWrapper<RuleProjectAuth>()
                .eq(RuleProjectAuth::getLookupKey, lookupKey)
                .eq(RuleProjectAuth::getStatus, 1));
    }

    /**
     * 按不可逆查找键定位长期凭据。供 {@code presentedAuth} 使用。
     *
     * @param lookupKey 查询键
     * @return 项目鉴权
     */
    protected RuleProjectAuth findAuthByLookupKey(String lookupKey) {
        return authMapper.selectOne(new LambdaQueryWrapper<RuleProjectAuth>()
                .eq(RuleProjectAuth::getLookupKey, lookupKey));
    }

    /**
     * 按项目主键取得关联的鉴权账户。供 {@code listAuths} 使用。
     *
     * @param projectId 业务所属项目的主键
     * @return 项目鉴权列表
     */
    protected List<RuleProjectAuth> findAuthsByProject(Long projectId) {
        return authMapper.selectList(new LambdaQueryWrapper<RuleProjectAuth>()
                .eq(RuleProjectAuth::getProjectId, projectId)
                .orderByDesc(RuleProjectAuth::getCreateTime));
    }

    /**
     * 查询匹配候选查找键的有效凭据。供 {@code authenticateApiKey} 使用。
     *
     * @param lookupKeys 查询键集合
     * @return 项目鉴权列表
     */
    protected List<RuleProjectAuth> findEnabledAuthByLookupKeys(List<String> lookupKeys) {
        if (lookupKeys == null || lookupKeys.isEmpty()) return Collections.emptyList();
        return authMapper.selectList(new LambdaQueryWrapper<RuleProjectAuth>()
                .in(RuleProjectAuth::getLookupKey, lookupKeys)
                .eq(RuleProjectAuth::getStatus, 1));
    }

    /**
     * 读取授权关联的项目。供 {@code directContext} 使用。
     *
     * @param projectId 业务所属项目的主键
     * @return 项目
     */
    protected RuleProject findProjectById(Long projectId) {
        return projectMapper.selectById(projectId);
    }

    /**
     * 查找仍持有旧令牌的项目。供 {@code migrateLegacyTokens} 使用。
     *
     * @return 项目列表
     */
    protected List<RuleProject> findProjectsWithLegacyToken() {
        return projectMapper.selectList(new LambdaQueryWrapper<RuleProject>()
                .isNotNull(RuleProject::getAccessToken)
                .ne(RuleProject::getAccessToken, ""));
    }

    /**
     * 按对外鉴权编码定位账户。供 {@code saveLegacyToken} 使用。
     *
     * @param authCode 鉴权账户编码
     * @return 项目鉴权
     */
    protected RuleProjectAuth findAuthByCode(String authCode) {
        return authMapper.selectOne(new LambdaQueryWrapper<RuleProjectAuth>()
                .eq(RuleProjectAuth::getAuthCode, authCode));
    }

    /**
     * 按内部主键读取鉴权配置。供 {@code requireAuth} 使用。
     *
     * @param authId 鉴权账户主键
     * @return 项目鉴权
     */
    protected RuleProjectAuth findAuthById(Long authId) {
        return authMapper.selectById(authId);
    }

    /**
     * 读取仍然生效的令牌记录。供 {@code authenticateBearerToken} 使用。
     *
     * @param lookupKey 查询键
     * @return 项目鉴权令牌
     */
    protected RuleProjectAuthToken findEnabledTokenByLookupKey(String lookupKey) {
        return tokenMapper.selectOne(new LambdaQueryWrapper<RuleProjectAuthToken>()
                .eq(RuleProjectAuthToken::getLookupKey, lookupKey)
                .eq(RuleProjectAuthToken::getStatus, 1));
    }

    /**
     * 按查找键定位临时访问令牌。供 {@code authenticationFailureStatus} 使用。
     *
     * @param lookupKey 查询键
     * @return 项目鉴权令牌
     */
    protected RuleProjectAuthToken findTokenByLookupKey(String lookupKey) {
        return tokenMapper.selectOne(new LambdaQueryWrapper<RuleProjectAuthToken>()
                .eq(RuleProjectAuthToken::getLookupKey, lookupKey));
    }

    /**
     * 按主键读取令牌记录。供 {@code requireToken} 使用。
     *
     * @param tokenId 令牌记录主键
     * @return 项目鉴权令牌
     */
    protected RuleProjectAuthToken findTokenById(Long tokenId) {
        return tokenMapper.selectById(tokenId);
    }

    /**
     * 读取一页符合条件的令牌。供 {@code pageTokens} 使用。
     *
     * @param projectId 业务所属项目的主键
     * @param authId 鉴权账户主键
     * @param pageNum 查询页码
     * @param pageSize 每页返回的记录数
     * @return 项目鉴权令牌的当前页记录和分页信息
     */
    protected IPage<RuleProjectAuthToken> findTokenPage(Long projectId, Long authId,
                                                        int pageNum, int pageSize) {
        return tokenMapper.selectPage(new Page<>(pageNum, pageSize),
                new LambdaQueryWrapper<RuleProjectAuthToken>()
                        .eq(RuleProjectAuthToken::getProjectId, projectId)
                        .eq(RuleProjectAuthToken::getAuthId, authId)
                        .orderByDesc(RuleProjectAuthToken::getIssuedTime).orderByDesc(RuleProjectAuthToken::getId));
    }

    /**
     * 写入新的鉴权账户。供 {@code saveLegacyToken} 使用。
     *
     * @param auth 项目或机构访问身份的配置记录
     * @throws IllegalArgumentException 鉴权编码、凭据或 SFTP 登录名已被使用
     */
    protected void insertAuth(RuleProjectAuth auth) {
        try {
            authMapper.insert(auth);
        } catch (DuplicateKeyException duplicate) {
            throw new IllegalArgumentException("鉴权编码、凭据或 SFTP 登录名已被使用");
        }
    }

    /**
     * 更新鉴权配置并校验涉及的权限变更。供 {@code saveLegacyToken} 使用。
     *
     * @param auth 项目或机构访问身份的配置记录
     */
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

    /**
     * 更新项目的鉴权关联。供 {@code migrateLegacyTokens} 使用。
     *
     * @param project 业务项目配置
     */
    protected void updateProject(RuleProject project) {
        projectMapper.updateById(project);
    }

    /**
     * 写入一次访问审计记录。供 {@code recordAccess} 使用。
     *
     * @param accessLog 访问日志
     */
    protected void insertAccessLog(RuleAuthAccessLog accessLog) {
        accessLogMapper.insert(accessLog);
    }

    /**
     * 新增临时令牌记录。供 {@code persistToken} 使用。
     *
     * @param token 用于核验访问身份的令牌
     */
    protected void insertToken(RuleProjectAuthToken token) {
        tokenMapper.insert(token);
    }

    /**
     * 持久化令牌状态和使用信息。供 {@code revokeToken} 使用。
     *
     * @param token 用于核验访问身份的令牌
     */
    protected void updateToken(RuleProjectAuthToken token) {
        tokenMapper.updateById(token);
    }

    /**
     * 返回本次操作使用的本地日期时间。
     *
     * @return 本次操作使用的本地日期时间
     */
    protected LocalDateTime currentDateTime() {
        return LocalDateTime.now();
    }

    /**
     * 取得当前Unix时间戳，单位为秒。
     *
     * @return 当前Unix时间戳
     */
    protected long currentEpochSeconds() {
        return System.currentTimeMillis() / 1000L;
    }

    /**
     * 取得HMAC签名允许的时间偏差。
     *
     * @return HMAC签名允许的时间偏差
     */
    protected long hmacTimeWindowSeconds() {
        return properties.getHmacTimeWindowSeconds();
    }

    /**
     * 在验签时登记随机串，防止同一签名重放。供 {@code authenticateHmac} 使用。
     *
     * @param authId 鉴权账户主键
     * @param nonce 随机串
     * @return 本次操作是否成功
     */
    protected boolean claimHmacNonce(Long authId, String nonce) {
        return replayGuard.claim(authId, nonce, hmacTimeWindowSeconds() * 2L + 1L);
    }

    /**
     * 为全局签名登记一次性随机串。供 {@code authenticateGlobalSignature} 使用。
     *
     * @param keyId 密钥标识
     * @param nonce 随机串
     * @return 本次操作是否成功
     */
    protected boolean claimGlobalNonce(String keyId, String nonce) {
        return replayGuard != null && replayGuard.claimGlobal(keyId, nonce,
                globalAccessTimeWindowSeconds() * 2L + 1L);
    }

    /**
     * 取得全局签名允许的时间偏差。供 {@code claimGlobalNonce} 使用。
     *
     * @return 全局签名允许的时间偏差
     */
    protected long globalAccessTimeWindowSeconds() {
        ProjectAuthProperties.GlobalAccess global = properties.getGlobalAccess();
        return global == null ? 300L : global.getTimeWindowSeconds();
    }

    /**
     * 校验全局调用的签名及时间窗口。供 {@code authenticate} 使用。
     *
     * @param request 当前HTTP请求，提供请求头、路径及已验证的身份信息
     * @return 当前请求的访问身份及授权项目，无可用值时返回 null
     */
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

    /**
     * 判断请求是否包含全局签名信息。供 {@code authenticate} 使用。
     *
     * @param request 当前HTTP请求，提供请求头、路径及已验证的身份信息
     * @return 请求是否包含全局签名信息
     */
    private boolean hasGlobalSignature(HttpServletRequest request) {
        return request.getHeader(GlobalAccessSignature.KEY_ID_HEADER) != null
                || request.getHeader(GlobalAccessSignature.TIMESTAMP_HEADER) != null
                || request.getHeader(GlobalAccessSignature.NONCE_HEADER) != null
                || request.getHeader(GlobalAccessSignature.SIGNATURE_HEADER) != null;
    }

    /**
     * 解析并检查HTTP基本认证信息。供 {@code authenticate} 使用。
     *
     * @param encodedCredentials 编码后的凭据
     * @return 当前请求的访问身份及授权项目，无可用值时返回 null
     */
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

    /**
     * 从请求中识别实际提交的鉴权信息。供 {@code authenticationFailureStatus} 使用。
     *
     * @param request 当前HTTP请求，提供请求头、路径及已验证的身份信息
     * @param authorization 授权
     * @return 项目鉴权，无可用值时返回 null
     */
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

    /**
     * 检查凭据所属的账户是否停用。供 {@code authenticationFailureStatus} 使用。
     *
     * @param auth 项目或机构访问身份的配置记录
     * @return 凭据所属的账户是否停用
     */
    private boolean isAccountDisabled(RuleProjectAuth auth) {
        if (auth == null) return false;
        if (!Integer.valueOf(1).equals(auth.getStatus())) return true;
        if (auth.getInstitutionId() != null) return !institutionActive(auth.getInstitutionId());
        RuleProject project = findProjectById(auth.getProjectId());
        return project == null || !Integer.valueOf(1).equals(project.getStatus());
    }

    /**
     * 核对基本认证账户和密码。供 {@code authenticateBasic} 使用。
     *
     * @param username 登录账户名
     * @param password 本次认证或配置使用的口令
     * @return 当前请求的访问身份及授权项目，无可用值时返回 null
     */
    private ProjectAuthContext authenticateBasicCredentials(String username, String password) {
        if (!StringUtils.hasText(username) || password == null) return null;
        RuleProjectAuth auth = findEnabledAuthByLookupKey(
                credentialCipher.lookupKey(ProjectAuthType.BASIC, username));
        if (!isUsable(auth, ProjectAuthType.BASIC) || !matchesSecret(auth, password)) return null;
        return directContext(auth);
    }

    /**
     * 验证Bearer令牌并还原原有项目身份。供 {@code authenticate} 使用。
     *
     * @param tokenValue 令牌值
     * @return 当前请求的访问身份及授权项目，无可用值时返回 null
     */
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

    /**
     * 解析令牌申请的请求体并验证身份。供 {@code authenticate} 使用。
     *
     * @param request 当前HTTP请求，提供请求头、路径及已验证的身份信息
     * @return 当前请求的访问身份及授权项目，无可用值时返回 null
     */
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

    /**
     * 从约定的位置读取并校验接口密钥。供 {@code authenticate} 使用。
     *
     * @param request 当前HTTP请求，提供请求头、路径及已验证的身份信息
     * @return 当前请求的访问身份及授权项目，无可用值时返回 null
     */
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

    /**
     * 核对HMAC请求签名与防重放信息。供 {@code authenticate} 使用。
     *
     * @param request 当前HTTP请求，提供请求头、路径及已验证的身份信息
     * @return 当前请求的访问身份及授权项目，无可用值时返回 null
     */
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

    /**
     * 为已入队的执行恢复可核实的访问身份。
     * Recheck project scope and credential status when a different server takes over accepted work.
     * <p>调用入口见 {@code ExecutionQueue.dispatch}。
     *
     * @param projectId 业务所属项目的主键
     * @param dispatch 分发
     * @return 当前请求的访问身份及授权项目，无可用值时返回 null
     */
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

    /**
     * 构造长期凭据直接访问时的鉴权上下文。供 {@code queuedContext} 使用。
     *
     * @param auth 项目或机构访问身份的配置记录
     * @return 当前请求的访问身份及授权项目，无可用值时返回 null
     */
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

    /**
     * 判断凭据状态是否允许本次调用。供 {@code authenticateHmac} 使用。
     *
     * @param auth 项目或机构访问身份的配置记录
     * @param expectedType 调用方期望的数据类型
     * @return 凭据状态是否允许本次调用
     */
    private boolean isUsable(RuleProjectAuth auth, String expectedType) {
        return auth != null
                && expectedType.equals(auth.getAuthType())
                && Integer.valueOf(1).equals(auth.getStatus());
    }

    /**
     * 检查机构身份是否仍生效。供 {@code directContext} 使用。
     *
     * @param id 目标记录主键
     * @return 机构身份是否仍生效
     */
    protected boolean institutionActive(Long id) {
        RuleAuthInstitution institution = institutions.selectById(id);
        return institution != null && Integer.valueOf(1).equals(institution.getStatus());
    }

    /**
     * 读取凭据已保存的项目授权。供 {@code requireAuth} 使用。
     *
     * @param auth 项目或机构访问身份的配置记录
     * @return 全局项目授权
     */
    private GlobalProjectGrant storedGrant(RuleProjectAuth auth) {
        var mode = GlobalProjectGrant.parse(auth.getProjectAccessMode());
        return new GlobalProjectGrant(mode, mode == GlobalProjectGrant.Mode.SELECTED
                ? Set.copyOf(projectGrants.projects(auth.getId())) : Set.of());
    }

    /**
     * 从通过验证的身份恢复授权范围。供 {@code directContext} 使用。
     *
     * @param auth 项目或机构访问身份的配置记录
     * @return 全局项目授权，无可用值时返回 null
     */
    private GlobalProjectGrant authenticatedGrant(RuleProjectAuth auth) {
        var mode = GlobalProjectGrant.parse(auth.getProjectAccessMode());
        if (mode != GlobalProjectGrant.Mode.SELECTED) return new GlobalProjectGrant(mode, Set.of());
        var rows = projectGrants.atRevision(auth.getId(), auth.getSftpRevision());
        if (rows.isEmpty()) return null;
        var projects = rows.stream().map(RuleAuthProjectGrantMapper.Grant::projectId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
        return new GlobalProjectGrant(mode, projects);
    }

    /**
     * 核对关联项目是否可用。供 {@code queuedContext} 使用。
     *
     * @param projectId 业务所属项目的主键
     * @return 关联项目是否可用
     */
    private boolean enabledResourceProject(Long projectId) {
        if (projectId == null || projectId == 0) return true;
        RuleProject project = findProjectById(projectId);
        return project != null && Integer.valueOf(1).equals(project.getStatus());
    }

    /**
     * 判断当前身份是否可以在指定项目执行规则。
     *
     * @param auth 项目或机构访问身份的配置记录
     * @param ownerId 所属主体主键
     * @return 当前身份是否可以在指定项目执行规则
     */
    public boolean mayExecuteInProject(RuleProjectAuth auth, Long ownerId) {
        if (auth == null || auth.getInstitutionId() == null || auth.getProjectId() != null
                || !Integer.valueOf(1).equals(auth.getStatus()) || !institutionActive(auth.getInstitutionId())) return false;
        var grant = authenticatedGrant(auth);
        return grant != null && grant.allows(ownerId) && enabledResourceProject(ownerId);
    }

    /**
     * 确认当前操作者可以调整该凭据的项目范围。供 {@code requireAuth} 使用。
     *
     * @param grant 授权
     */
    private void requireGrantManager(GlobalProjectGrant grant) {
        if (grant.mode() == GlobalProjectGrant.Mode.ALL) consoleAccess.requireUnrestrictedPermissions("project-auth:grant");
        for (Long id : grant.projectIds()) {
            consoleAccess.requireProject(id);
            consoleAccess.requirePermission("project-auth:grant", id);
        }
    }

    /**
     * 将本次申请的项目范围转换为授权配置。供 {@code updateAuth} 使用。
     *
     * @param auth 项目或机构访问身份的配置记录
     * @param request 项目鉴权保存请求
     * @return 全局项目授权，无可用值时返回 null
     */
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

    /**
     * 校验提交的密钥与保存的凭据是否匹配。供 {@code authenticateApiKey} 使用。
     *
     * @param auth 项目或机构访问身份的配置记录
     * @param presented 调用方实际提交的凭据内容
     * @return 提交的密钥与保存的凭据是否匹配
     */
    private boolean matchesSecret(RuleProjectAuth auth, String presented) {
        String expected = credentialCipher.decrypt(auth.getSecretCiphertext());
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                presented.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 核验当前令牌。供 {@code authenticateBearerToken} 使用。
     *
     * @param token 用于核验访问身份的令牌
     * @param presented 调用方实际提交的凭据内容
     * @return 本次操作是否成功
     */
    private boolean matchesToken(RuleProjectAuthToken token, String presented) {
        String expected = credentialCipher.decrypt(token.getTokenCiphertext());
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                presented.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 检查API密钥的字段名及传递位置是否符合配置。供 {@code authenticateApiKey} 使用。
     *
     * @param auth 项目或机构访问身份的配置记录
     * @param credential 凭据
     * @return API密钥的字段名及传递位置是否符合配置
     */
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

    /**
     * 收集本次请求提供的鉴权信息。供 {@code presentedAuth} 使用。
     *
     * @param request 当前HTTP请求，提供请求头、路径及已验证的身份信息
     * @return 提交的凭据列表
     */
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

    /**
     * 判断请求头是否可能携带API密钥。供 {@code collectPresentedCredentials} 使用。
     *
     * @param name 配置名称
     * @return 请求头是否可能携带API密钥
     */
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
                || ServiceTrace.HEADER.equalsIgnoreCase(name) || ServiceTrace.PARENT.equalsIgnoreCase(name)
                || name.regionMatches(true, 0, "X-Forwarded-", 0, 12)) {
            return false;
        }
        return "X-Rule-Api-Key".equalsIgnoreCase(name)
                || !name.regionMatches(true, 0, "X-Rule-", 0, 7);
    }

    /**
     * 登记本次待验证的凭据信息。供 {@code collectPresentedCredentials} 使用。
     *
     * @param credentials 凭据
     * @param placement 传递位置
     * @param name 配置名称
     * @param value 待处理的原值
     */
    private void addCredential(List<PresentedCredential> credentials, String placement,
                               String name, String value) {
        if (StringUtils.hasText(name) && StringUtils.hasText(value)) {
            credentials.add(new PresentedCredential(placement, name, value));
        }
    }

    /**
     * 从旧版请求中读取令牌。供 {@code authenticate} 使用。
     *
     * @param request 当前HTTP请求，提供请求头、路径及已验证的身份信息
     * @param authorization 授权
     * @return 旧版项目令牌
     */
    private String extractLegacyToken(HttpServletRequest request, String authorization) {
        String token = request.getHeader("X-Rule-Token");
        return StringUtils.hasText(token) ? token : request.getParameter("token");
    }

    /**
     * 读取用于签名校验的请求原文。供 {@code authenticateHmac} 使用。
     *
     * @param request 当前HTTP请求，提供请求头、路径及已验证的身份信息
     * @return 请求体的字节数组
     */
    private byte[] requestBody(HttpServletRequest request) {
        byte[] cachedBody = CachedBodyHttpServletRequest.cachedBody(request);
        return cachedBody == null ? new byte[0] : cachedBody;
    }

    /**
     * 确定本次访问的请求标识。供 {@code recordAccess} 使用。
     *
     * @param request 当前HTTP请求，提供请求头、路径及已验证的身份信息
     * @return 本次访问的请求标识
     */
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

    /**
     * 根据可信代理配置解析调用方地址。供 {@code recordAccess} 使用。
     *
     * @param request 当前HTTP请求，提供请求头、路径及已验证的身份信息
     * @return 客户端IP
     */
    protected String resolveClientIp(HttpServletRequest request) {
        return clientAddressResolver == null ? request.getRemoteAddr() : clientAddressResolver.resolve(request);
    }

    /**
     * 限制展示或记录内容的长度。供 {@code recordAccess} 使用。
     *
     * @param value 待处理的原值
     * @param maxLength 最大长度
     * @return 截断
     */
    private String truncate(String value, int maxLength) {
        return value == null || value.length() <= maxLength ? value : value.substring(0, maxLength);
    }

    /**
     * 判断调用目标是否为令牌签发接口。
     *
     * @param request 当前HTTP请求，提供请求头、路径及已验证的身份信息
     * @return 调用目标是否为令牌签发接口
     */
    private boolean isTokenEndpoint(HttpServletRequest request) {
        return request != null && "/api/rule/auth/token".equals(request.getRequestURI());
    }

    /**
     * 确定新令牌的有效秒数。供 {@code issueToken} 使用。
     *
     * @param auth 项目或机构访问身份的配置记录
     * @return 新令牌的有效秒数
     */
    private int tokenTtlSeconds(RuleProjectAuth auth) {
        return auth.getTokenTtlSeconds() == null ? DEFAULT_TOKEN_TTL_SECONDS : auth.getTokenTtlSeconds();
    }

    /**
     * 取得轮换期间旧令牌允许继续使用的时长。供 {@code issueToken} 使用。
     *
     * @param auth 项目或机构访问身份的配置记录
     * @return 轮换期间旧令牌允许继续使用的时长
     */
    private int tokenGraceSeconds(RuleProjectAuth auth) {
        return auth.getTokenGraceSeconds() == null ? DEFAULT_TOKEN_GRACE_SECONDS : auth.getTokenGraceSeconds();
    }

    /**
     * 生成新访问令牌。供 {@code issueToken} 使用。
     *
     * @return 新访问令牌
     */
    private String generateTokenValue() {
        byte[] bytes = new byte[32];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * 计算令牌关联凭据的识别摘要。供 {@code clearTokenFailures} 使用。
     *
     * @param request 当前HTTP请求，提供请求头、路径及已验证的身份信息
     * @return 令牌关联凭据的识别摘要
     */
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

    /**
     * 解析自定义鉴权参数的传递位置。供 {@code tokenCredentialFingerprint} 使用。
     *
     * @param request 当前HTTP请求，提供请求头、路径及已验证的身份信息
     * @return 自定义鉴权参数的传递位置
     */
    private String customCredentialLocator(HttpServletRequest request) {
        StringBuilder locator = new StringBuilder();
        Enumeration<String> headerNames = request.getHeaderNames();
        while (headerNames != null && headerNames.hasMoreElements()) {
            String name = headerNames.nextElement();
            if (name.regionMatches(true, 0, "X-", 0, 2)
                    && !"X-Forwarded-For".equalsIgnoreCase(name)
                    && !ServiceTrace.HEADER.equalsIgnoreCase(name) && !ServiceTrace.PARENT.equalsIgnoreCase(name)
                    && !"X-Request-Id".equalsIgnoreCase(name)) {
                locator.append(name.toLowerCase(Locale.ROOT)).append('=')
                        .append(request.getHeader(name)).append('&');
            }
        }
        return locator.length() == 0 ? null : locator.toString();
    }

    /**
     * 提取基本认证的用户名。供 {@code presentedAuth} 使用。
     *
     * @param encodedCredentials 编码后的凭据
     * @return 基本认证的用户名，无可用值时返回 null
     */
    private String basicUsername(String encodedCredentials) {
        try {
            String credentials = new String(Base64.getDecoder().decode(encodedCredentials), StandardCharsets.UTF_8);
            int separator = credentials.indexOf(':');
            return separator <= 0 ? null : credentials.substring(0, separator);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * 忽略大小写检查认证方案前缀。供 {@code authenticate} 使用。
     *
     * @param value 待处理的原值
     * @param prefix 前缀
     * @return 本次操作是否成功
     */
    private boolean startsWithIgnoreCase(String value, String prefix) {
        return value != null && value.regionMatches(true, 0, prefix, 0, prefix.length());
    }

    /**
     * 把请求中的账户设置应用到鉴权记录。供 {@code updateAuth} 使用。
     *
     * @param auth 项目或机构访问身份的配置记录
     * @param request 项目鉴权保存请求
     * @param creating 是否创建中
     */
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

    /**
     * 配置该身份的SFTP访问选项。供 {@code applyAuthRequest} 使用。
     *
     * @param auth 项目或机构访问身份的配置记录
     * @param request 项目鉴权保存请求
     * @param identifier 标识符
     * @param secret 密钥
     * @throws IllegalArgumentException SFTP 密码登录请选择 Basic、API Key 或 HMAC 鉴权
     */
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

    /**
     * 统一鉴权方式编码。供 {@code updateAuth} 使用。
     *
     * @param authType 调用方使用的鉴权方式
     * @return 鉴权方式
     */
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

    /**
     * 取得用于匹配当前凭据的标识。供 {@code applyAuthRequest} 使用。
     *
     * @param auth 项目或机构访问身份的配置记录
     * @param requested 调用方指定的值
     * @return 当前标识符
     */
    private String currentIdentifier(RuleProjectAuth auth, String requested) {
        if (StringUtils.hasText(requested)) return requested;
        return auth.getIdentifierCiphertext() == null ? null
                : credentialCipher.decrypt(auth.getIdentifierCiphertext());
    }

    /**
     * 读取操作所需的当前凭据内容。供 {@code applyAuthRequest} 使用。
     *
     * @param auth 项目或机构访问身份的配置记录
     * @param requested 调用方指定的值
     * @return 操作所需的当前凭据内容
     */
    private String currentSecret(RuleProjectAuth auth, String requested) {
        if (StringUtils.hasText(requested)) return requested;
        return auth.getSecretCiphertext() == null ? null : credentialCipher.decrypt(auth.getSecretCiphertext());
    }

    /**
     * 提取API密钥的参数名和传递位置。供 {@code applyAuthRequest} 使用。
     *
     * @param currentConfig 当前配置
     * @param request 项目鉴权保存请求
     * @return API密钥的参数名和传递位置
     */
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

    /**
     * 将鉴权记录转换成可展示的账户数据。供 {@code listAuths} 使用。
     *
     * @param auth 项目或机构访问身份的配置记录
     * @param full 是否完整
     * @return 项目鉴权数据对象
     */
    private ProjectAuthDTO toAuthDto(RuleProjectAuth auth, boolean full) {
        RuleAuthInstitution owner = auth.getInstitutionId() == null ? null : institutions.selectById(auth.getInstitutionId());
        var ids = auth.getInstitutionId() != null && "SELECTED".equals(auth.getProjectAccessMode())
                ? projectGrants.projects(auth.getId()) : List.<Long>of();
        return toAuthDto(auth, full, owner == null ? null : owner.getInstitutionName(), ids);
    }

    /**
     * 将鉴权记录转换成可展示的账户数据。供 {@code listAuths} 使用。
     *
     * @param auth 项目或机构访问身份的配置记录
     * @param full 是否完整
     * @param institutionName 机构名称
     * @param projects 项目
     * @return 项目鉴权数据对象
     */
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

    /**
     * 生成控制台可查看的令牌信息。供 {@code pageTokens} 使用。
     *
     * @param token 用于核验访问身份的令牌
     * @param full 是否完整
     * @return 项目访问令牌数据对象
     */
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

    /**
     * 读取目标项目并校验归属。供 {@code listAuths} 使用。
     *
     * @param projectId 业务所属项目的主键
     * @return 项目
     */
    private RuleProject requireProject(Long projectId) {
        RuleProject project = projectId == null ? null : findProjectById(projectId);
        if (project == null) throw new IllegalArgumentException("Project not found");
        return project;
    }

    /**
     * 检查所选身份属于可访问的鉴权配置。供 {@code deleteAuth} 使用。
     *
     * @param projectId 业务所属项目的主键
     * @param authId 鉴权账户主键
     * @return 项目鉴权
     */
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

    /**
     * 读取并检查目标令牌。供 {@code revokeToken} 使用。
     *
     * @param projectId 业务所属项目的主键
     * @param authId 鉴权账户主键
     * @param tokenId 令牌记录主键
     * @return 项目鉴权令牌
     */
    private RuleProjectAuthToken requireToken(Long projectId, Long authId, Long tokenId) {
        RuleProjectAuthToken token = tokenId == null ? null : findTokenById(tokenId);
        if (token == null || !projectId.equals(token.getProjectId()) || !authId.equals(token.getAuthId())) {
            throw new IllegalArgumentException("Project token not found for authentication configuration");
        }
        return token;
    }

    /**
     * 解析必须大于零的时间配置。供 {@code applyAuthRequest} 使用。
     *
     * @param requested 调用方指定的值
     * @param current 当前生效的值
     * @param defaultValue 未指定时采用的默认值
     * @param label 对外展示的标签
     * @return 必须大于零的时间配置
     */
    private int resolvePositiveSeconds(Integer requested, Integer current, int defaultValue, String label) {
        int value = requested != null ? requested : current != null ? current : defaultValue;
        if (value <= 0) throw new IllegalArgumentException(label + " must be greater than zero");
        return value;
    }

    /**
     * 解析允许为零的时间配置。供 {@code applyAuthRequest} 使用。
     *
     * @param requested 调用方指定的值
     * @param current 当前生效的值
     * @param defaultValue 未指定时采用的默认值
     * @param label 对外展示的标签
     * @return 允许为零的时间配置
     */
    private int resolveNonNegativeSeconds(Integer requested, Integer current, int defaultValue, String label) {
        int value = requested != null ? requested : current != null ? current : defaultValue;
        if (value < 0) throw new IllegalArgumentException(label + " cannot be negative");
        return value;
    }

    /**
     * 校验必填文本并取得有效内容。供 {@code applyAuthRequest} 使用。
     *
     * @param value 待处理的原值
     * @param message 返回或记录的提示信息
     */
    private void requireText(String value, String message) {
        if (!StringUtils.hasText(value)) throw new IllegalArgumentException(message);
    }

    /**
     * 对敏感内容进行脱敏处理。供 {@code toAuthDto} 使用。
     *
     * @param value 待处理的原值
     * @return 脱敏，无可用值时返回 null
     */
    private String mask(String value) {
        if (!StringUtils.hasText(value)) return null;
        return "****";
    }

    /**
     * 为当前鉴权方式生成新凭据。供 {@code applyAuthRequest} 使用。
     *
     * @return 凭据值
     */
    private String generateCredentialValue() {
        byte[] bytes = new byte[24];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * 将凭据写入对应配置。供 {@code saveLegacyToken} 使用。
     *
     * @param auth 项目或机构访问身份的配置记录
     * @param identifier 标识符
     * @param secret 密钥
     */
    private void setSecret(RuleProjectAuth auth, String identifier, String secret) {
        auth.setLookupKey(credentialCipher.lookupKey(auth.getAuthType(), identifier));
        auth.setIdentifierCiphertext(credentialCipher.encrypt(identifier));
        auth.setSecretCiphertext(credentialCipher.encrypt(secret));
    }

    /**
     * 生成兼容历史令牌的鉴权编码。供 {@code saveLegacyToken} 使用。
     *
     * @param projectId 业务所属项目的主键
     * @return 兼容历史令牌的鉴权编码
     */
    private String legacyAuthCode(Long projectId) {
        return "LEGACY_" + projectId;
    }

    /** 项目鉴权账户使用的提交的凭据。 */
    private static class PresentedCredential {
        private final String placement;
        private final String name;
        private final String value;

        /**
         * 构造提交的凭据，供项目鉴权账户使用。
         *
         * @param placement 传递位置
         * @param name 配置名称
         * @param value 待处理的原值
         */
        private PresentedCredential(String placement, String name, String value) {
            this.placement = placement;
            this.name = name;
            this.value = value;
        }
    }
}
