package com.hengshucredit.rule.server.config;

import com.hengshucredit.rule.server.governance.GovernedProjectionMutationInterceptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** 将项目凭据认证、治理写入阻断和控制台审计接入 MVC 请求处理链。 */
@Configuration
public class WebMvcConfig implements WebMvcConfigurer {
    
    @Autowired
    private TokenAuthInterceptor tokenAuthInterceptor;

    @Autowired
    private com.hengshucredit.rule.server.audit.ConsoleOperationAudit consoleOperationAudit;
    
    /**
     * 按 API 范围注册令牌认证及治理拦截器，并在控制台接口完成权限检查后接入操作审计。
     *
     * @param registry Spring MVC 的请求拦截器注册表
     */
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(tokenAuthInterceptor)
                .addPathPatterns("/api/**");
        registry.addInterceptor(new GovernedProjectionMutationInterceptor())
                .addPathPatterns("/api/rule/**");
        registry.addInterceptor(consoleOperationAudit)
                .addPathPatterns("/api/rule/**").order(100);
    }
}
