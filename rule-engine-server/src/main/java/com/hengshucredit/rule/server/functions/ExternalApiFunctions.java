package com.hengshucredit.rule.server.functions;

import com.hengshucredit.rule.server.service.ExternalApiInvokeService;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;

/** 旧 Bean 名保留迁移诊断；规则只允许通过外数变量或对象触发调用。 */
@Service("externalApiFunctions")
public class ExternalApiFunctions {
    private final ExternalApiInvokeService externalApiInvokeService;

    /**
     * 保留早期显式外数调用入口的服务依赖，实际取数通过受管资源完成。
     *
     * @param externalApiInvokeService 兼容既有构造签名的外数调用服务
     */
    public ExternalApiFunctions(ExternalApiInvokeService externalApiInvokeService) {
        this.externalApiInvokeService = externalApiInvokeService;
    }

    /**
     * 检查旧调用参数后明确拒绝直接取数，脚本应使用 API 变量或数据对象统一触发请求。
     *
     * @param apiConfigId 正整数接口配置主键
     * @param params 以字符串为键的请求参数映射
     * @return 仅保留旧函数签名，此入口始终以异常结束
     * @throws IllegalArgumentException 接口 ID 或参数结构无效
     * @throws IllegalStateException 显式外数调用已停用
     */
    @com.hengshucredit.rule.core.function.ScriptCallable
    public Map<String, Object> invoke(Object apiConfigId, Object params) {
        final long id;
        try {
            id = new BigDecimal(String.valueOf(apiConfigId)).longValueExact();
        } catch (NumberFormatException | ArithmeticException e) {
            throw new IllegalArgumentException("外数接口 ID 必须是正整数", e);
        }
        if (id <= 0) throw new IllegalArgumentException("外数接口 ID 必须是正整数");
        if (!(params instanceof Map<?, ?> values)) {
            throw new IllegalArgumentException("外数请求参数必须是映射对象");
        }
        Map<String, Object> request = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : values.entrySet()) {
            if (!(entry.getKey() instanceof String key)) {
                throw new IllegalArgumentException("外数请求参数名称必须是字符串");
            }
            request.put(key, entry.getValue());
        }
        throw new IllegalStateException("外数显式函数调用已停用，请引用 API 外数变量或数据对象，以统一请求校验和调用次数");
    }
}
