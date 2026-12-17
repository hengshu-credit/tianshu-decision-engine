package com.hengshucredit.rule.server.consolelogin;

import com.hengshucredit.rule.server.security.ConsolePermissionInterceptor;
import com.hengshucredit.rule.server.security.ConsolePermissionService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** 注册控制台会话、功能权限和目标授权拦截器，与项目业务接口认证共存。 */
@Configuration
@ConditionalOnProperty(prefix = "rule-engine.console-login", name = "enabled", havingValue = "true")
public class ConsoleLoginConfiguration implements WebMvcConfigurer {

    private final ConsoleSessionAuthInterceptor consoleSessionAuthInterceptor;
    private final RuleEngineConsoleLoginProperties ruleEngineConsoleLoginProperties;

    @Autowired(required = false)
    private ConsolePermissionService consolePermissionService;
    @Autowired(required = false)
    private com.hengshucredit.rule.server.security.ConsoleTargetAuthorization consoleTargetAuthorization;

    /**
     * 为已创建的会话拦截器补入可用的数据库账户校验服务。
     *
     * @param databaseAccountService 实时复核用户和会话版本的账户服务
     */
    @Autowired(required = false)
    void setDatabaseAccountService(
            DatabaseConsoleAccountService databaseAccountService) {
        consoleSessionAuthInterceptor.setDatabaseAccountService(
                databaseAccountService);
    }

    /**
     * 按控制台登录配置建立可复用的会话校验拦截器。
     *
     * @param ruleEngineConsoleLoginProperties 登录开关、会话属性和保护路径配置
     */
    public ConsoleLoginConfiguration(RuleEngineConsoleLoginProperties ruleEngineConsoleLoginProperties) {
        this.ruleEngineConsoleLoginProperties = ruleEngineConsoleLoginProperties;
        this.consoleSessionAuthInterceptor = new ConsoleSessionAuthInterceptor(ruleEngineConsoleLoginProperties);
    }

    /**
     * 将同一会话校验器交给 Spring 容器使用。
     *
     * @return 已绑定账户配置的拦截器
     */
    @Bean
    public ConsoleSessionAuthInterceptor consoleSessionAuthInterceptor() {
        return consoleSessionAuthInterceptor;
    }

    /**
     * 按配置注册受保护路径，额外覆盖个人资料、改密与偏好等入口，排除外部回调并接入权限检查。
     *
     * @param registry 当前 MVC 应用的拦截器注册表
     */
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(consoleSessionAuthInterceptor)
                .addPathPatterns(ruleEngineConsoleLoginProperties.getIncludePatterns())
                .excludePathPatterns(ruleEngineConsoleLoginProperties.getExcludePatterns())
                .excludePathPatterns("/api/external-callback/*");
        registry.addInterceptor(consoleSessionAuthInterceptor)
                .addPathPatterns("/api/auth/console/me", "/api/auth/console/profile",
                        "/api/auth/console/profile/**", "/api/auth/console/password/change",
                        "/api/auth/console/preferences/**");
        if (consolePermissionService != null) {
            registry.addInterceptor(new ConsolePermissionInterceptor(
                            ruleEngineConsoleLoginProperties, consolePermissionService))
                    .addPathPatterns(ruleEngineConsoleLoginProperties.getIncludePatterns())
                    .excludePathPatterns(ruleEngineConsoleLoginProperties.getExcludePatterns())
                    .excludePathPatterns("/api/external-callback/*");
        }
        if (consoleTargetAuthorization != null) registry.addInterceptor(consoleTargetAuthorization)
                .addPathPatterns(ruleEngineConsoleLoginProperties.getIncludePatterns())
                .excludePathPatterns(ruleEngineConsoleLoginProperties.getExcludePatterns())
                .excludePathPatterns("/api/external-callback/*");
    }
}
