package com.hengshucredit.rule.server.config;

import com.hengshucredit.rule.core.engine.QLExpressEngine;
import com.hengshucredit.rule.core.engine.QLExpressScriptSecurity;
import com.alibaba.qlexpress4.InitOptions;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 提供服务端规则求值使用的 QLExpress 引擎，统一应用脚本安全范围。 */
@Configuration
public class QLExpressConfig {

    /**
     * 启用表达式轨迹并配置标准函数白名单。
     *
     * @return 用于脚本编译与执行的引擎实例
     */
    @Bean
    public QLExpressEngine qlExpressEngine() {
        InitOptions options = InitOptions.builder()
                .traceExpression(true)
                .securityStrategy(QLExpressScriptSecurity.standardFunctionWhitelist())
                .build();
        return new QLExpressEngine(options);
    }
}
