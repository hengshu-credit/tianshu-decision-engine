package com.hengshucredit.rule.server.security;

import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** 声明控制台接口或控制器需要的功能权限，由权限拦截器读取，具体目标范围仍需另行校验。 */
@Inherited
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface RequirePermission {
    /**
     * 声明接口的首选权限要求。
     *
     * @return 权限编码，空字符串表示先要求登录再由业务入口核验实际授权
     */
    String value();
    /**
     * 声明可替代首选权限的候选项。
     *
     * @return 命中任一项即可满足的权限编码数组
     */
    String[] anyOf() default {};
}
