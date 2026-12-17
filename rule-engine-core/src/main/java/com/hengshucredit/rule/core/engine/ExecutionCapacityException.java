package com.hengshucredit.rule.core.engine;

import java.util.Objects;
import java.util.concurrent.RejectedExecutionException;

/** 平台资源未受理执行，调用方可稍后重试；不属于模型业务计算失败。 */
public class ExecutionCapacityException extends RejectedExecutionException {
    public static final long RETRY_AFTER_MS = 1000L;
    private final Resource resource;

    /**
     * 标记具体资源容量不足导致的拒绝，供上层判断是否稍后重试。
     *
     * @param resource 已达容量限制的资源
     * @param message 拒绝本次执行的原因
     */
    public ExecutionCapacityException(Resource resource, String message) {
        super(message);
        this.resource = Objects.requireNonNull(resource, "capacity resource");
    }

    /**
     * 定位本次执行被拒绝的资源。
     *
     * @return 容量受限的资源枚举
     */
    public Resource getResource() {
        return resource;
    }

    /**
     * 沿包装异常链定位平台容量拒绝，避免将一般脚本异常归入重试。
     *
     * @param failure 执行期间捕获的异常
     * @return 首个容量异常，没有时为 null
     */
    public static ExecutionCapacityException find(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof ExecutionCapacityException capacity) return capacity;
        }
        return null;
    }

    /**
     * 可能拒绝新执行的受限资源类别，每一项对应一个可用于定位容量限制的名称。
     */
    public enum Resource {
        ONNX_SESSION_CACHE("onnx-session-cache"),
        PMML_MODEL_LOADING("pmml-model-loading"),
        MODEL_EXECUTION("model-execution"),
        DATABASE_QUERY("database-query");

        private final String limitName;

        /**
         * 将资源类别与部署中的限额名称对应。
         *
         * @param limitName 限额配置标识
         */
        Resource(String limitName) {
            this.limitName = limitName;
        }

        /**
         * 供诊断提示定位资源限额配置。
         *
         * @return 该资源的限额名称
         */
        public String getLimitName() {
            return limitName;
        }

        /**
         * 从传输中的资源枚举名恢复类别。
         *
         * @param code 待识别的资源编码
         * @return 精确匹配的资源，未知或非字符串时为 null
         */
        public static Resource fromCode(Object code) {
            if (!(code instanceof String text)) return null;
            for (Resource resource : values()) {
                if (resource.name().equals(text)) return resource;
            }
            return null;
        }
    }
}
