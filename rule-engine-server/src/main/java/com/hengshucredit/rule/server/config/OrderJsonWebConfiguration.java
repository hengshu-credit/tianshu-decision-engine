package com.hengshucredit.rule.server.config;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hengshucredit.rule.server.controller.open.OpenRuleController;
import com.hengshucredit.rule.server.controller.sync.RuleRuntimeController;
import com.hengshucredit.rule.server.controller.sync.RuleSyncController;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import java.lang.reflect.Type;
import java.util.List;

/** 为业务执行入口单独保留 JSON 小数精度，避免在参数绑定或计算订单摘要之前先转换为双精度值。 */
@Configuration
public class OrderJsonWebConfiguration implements WebMvcConfigurer {
    private final ObjectMapper mapper;
    /**
     * 保存应用的对象映射配置，执行入口将在副本上启用严格解析。
     *
     * @param mapper 应用已配置的 Jackson 映射器
     */
    public OrderJsonWebConfiguration(ObjectMapper mapper) { this.mapper = mapper; }
    /**
     * 优先注册保留小数精度且拒绝重复键和尾随内容的只读转换器，其他控制器沿用原配置。
     *
     * @param converters 待扩展的 MVC 消息转换器有序列表
     */
    @Override public void extendMessageConverters(List<HttpMessageConverter<?>> converters) {
        var reader = mapper.copy()
                .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
        converters.add(0, new MappingJackson2HttpMessageConverter(reader) {
            /**
             * 限定严格读取器只接管规则同步、业务运行和开放接口控制器可解析的请求。
             *
             * @param type 请求体目标类型
             * @param controller 当前控制器类
             * @param media 请求媒体类型
             * @return 控制器及目标类型、媒体类型均匹配时为 true
             */
            @Override public boolean canRead(Type type, Class<?> controller, MediaType media) {
                return controller != null && (com.hengshucredit.rule.server.ruletest.TestRunController.class.isAssignableFrom(controller)
                        || RuleSyncController.class.isAssignableFrom(controller)
                        || RuleRuntimeController.class.isAssignableFrom(controller) || OpenRuleController.class.isAssignableFrom(controller))
                        && super.canRead(type,controller,media);
            }
            /**
             * 将带泛型的响应交还原 MVC 写出链路。
             *
             * @param type 声明的响应类型
             * @param clazz 运行时响应类
             * @param media 目标响应媒体类型
             * @return 始终为 false
             */
            @Override public boolean canWrite(Type type, Class<?> clazz, MediaType media) { return false; }
            /**
             * 禁止这个精度保护读取器参与普通响应写出。
             *
             * @param clazz 运行时响应类
             * @param media 目标媒体类型
             * @return 始终为 false
             */
            @Override public boolean canWrite(Class<?> clazz, MediaType media) { return false; }
        });
    }
}
