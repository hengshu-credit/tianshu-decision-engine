package com.hengshucredit.rule.server.governance;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 标记会直接改写生产业务表的旧管理接口，供请求拦截器识别并引导调用方改用审批草稿入口。
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface GovernedProjectionMutation {
}
