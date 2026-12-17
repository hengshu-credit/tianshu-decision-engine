package com.hengshucredit.rule.server.consolelogin;

import com.hengshucredit.rule.model.ApiResponse;

import com.hengshucredit.rule.model.dto.ConsoleThemePreference;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 通过当前会话读取和保存本人主题偏好，始终从会话取得归属主键。 */
@RestController
@RequestMapping("/api/auth/console/preferences")
public class ConsoleThemePreferenceController {

    private final RuleEngineConsoleLoginProperties consoleLoginProperties;
    private final ConsoleThemePreferenceService themePreferenceService;

    /**
     * 绑定会话属性设置与主题读写服务。
     *
     * @param consoleLoginProperties 控制台登录及会话属性配置
     * @param themePreferenceService 负责校验和持久化偏好的服务
     */
    public ConsoleThemePreferenceController(
            RuleEngineConsoleLoginProperties consoleLoginProperties,
            ConsoleThemePreferenceService themePreferenceService) {
        this.consoleLoginProperties = consoleLoginProperties;
        this.themePreferenceService = themePreferenceService;
    }

    /**
     * 查询当前用户主题，未配置时由服务提供默认值。
     *
     * @param request 用于解析当前账户和权限范围的请求
     * @return 有效主题或认证失效错误
     */
    @GetMapping("/theme")
    public ApiResponse<ConsoleThemePreference> theme(HttpServletRequest request) {
        SessionIdentity identity = currentIdentity(request);
        if (identity == null) return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.TOKEN_INVALID, "未登录");
        return ApiResponse.ok(themePreferenceService.load(identity.userId()));
    }

    /**
     * 按当前会话身份校验并保存新的外观设置。
     *
     * @param body 前端提交的完整主题配置
     * @param request 用于解析当前账户和权限范围的请求
     * @return 实际保存的主题或无效配置提示
     */
    @PutMapping("/theme")
    public ApiResponse<ConsoleThemePreference> saveTheme(
            @RequestBody Map<String, Object> body,
            HttpServletRequest request) {
        SessionIdentity identity = currentIdentity(request);
        if (identity == null) return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.TOKEN_INVALID, "未登录");
        try {
            return ApiResponse.ok(themePreferenceService.save(
                    identity.userId(), identity.username(), body));
        } catch (IllegalArgumentException exception) {
            return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.PARAMETER_INVALID, exception.getMessage());
        }
    }

    /**
     * 同时检查账户主键和登录名，防止在身份缺失时读写偏好。
     *
     * @param request 用于解析当前账户和权限范围的请求
     * @return 已确认的会话身份，不能确认时为空
     */
    private SessionIdentity currentIdentity(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session == null) return null;
        Object userId = session.getAttribute(
                consoleLoginProperties.getSessionUserIdAttribute());
        Object username = session.getAttribute(
                consoleLoginProperties.getSessionUsernameAttribute());
        if (!(userId instanceof Number) || username == null
                || username.toString().isBlank()) {
            return null;
        }
        return new SessionIdentity(
                ((Number) userId).longValue(), username.toString());
    }

    /**
     * 保存偏好时使用的账户信息，来源限当前登录会话。
     *
     * @param userId 账户主键
     * @param username 用于记录操作人的用户名
     */
    private record SessionIdentity(Long userId, String username) {
    }
}
