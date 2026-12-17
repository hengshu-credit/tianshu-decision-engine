package com.hengshucredit.rule.server.controller.sync;

import com.hengshucredit.rule.model.ApiResponse;

import com.hengshucredit.rule.model.dto.ProjectTokenResponse;
import com.hengshucredit.rule.server.auth.ProjectAuthContext;
import com.hengshucredit.rule.server.service.ProjectAuthService;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import jakarta.annotation.Resource;
import jakarta.servlet.http.HttpServletRequest;

/** 通过已核验的长期凭据换取临时访问令牌，拒绝使用临时令牌或全局签名继续签发。 */
@RestController
@RequestMapping("/api/rule/auth")
public class ProjectAuthTokenController {

    @Resource
    private ProjectAuthService projectAuthService;

    /**
     * 从鉴权上下文识别令牌签发主体并申请新的有效期和宽限期。
     *
     * @param request 携带基础凭据认证结果的业务请求
     * @return 令牌原文及截止时间，凭据不合格时返回鉴权错误
     */
    @PostMapping("/token")
    public ApiResponse<ProjectTokenResponse> issueToken(HttpServletRequest request) {
        ProjectAuthContext context = ProjectAuthContext.from(request);
        if (context == null || context.isTemporaryToken() || context.isGlobalAccess()) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.TOKEN_INVALID, "Base project credential is required");
        }
        try {
            return ApiResponse.ok(projectAuthService.issueToken(context));
        } catch (IllegalArgumentException e) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.TOKEN_INVALID, e.getMessage());
        }
    }
}
