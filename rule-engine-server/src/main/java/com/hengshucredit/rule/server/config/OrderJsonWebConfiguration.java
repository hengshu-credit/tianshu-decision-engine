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

/** 对执行入口保留无类型 JSON 数值的精度，避免入参绑定和订单摘要先转为 double。 */
@Configuration
public class OrderJsonWebConfiguration implements WebMvcConfigurer {
    private final ObjectMapper mapper;
    public OrderJsonWebConfiguration(ObjectMapper mapper) { this.mapper = mapper; }
    @Override public void extendMessageConverters(List<HttpMessageConverter<?>> converters) {
        var reader = mapper.copy()
                .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
        converters.add(0, new MappingJackson2HttpMessageConverter(reader) {
            @Override public boolean canRead(Type type, Class<?> controller, MediaType media) {
                return controller != null && (RuleSyncController.class.isAssignableFrom(controller)
                        || RuleRuntimeController.class.isAssignableFrom(controller) || OpenRuleController.class.isAssignableFrom(controller))
                        && super.canRead(type,controller,media);
            }
            @Override public boolean canWrite(Type type, Class<?> clazz, MediaType media) { return false; }
            @Override public boolean canWrite(Class<?> clazz, MediaType media) { return false; }
        });
    }
}
