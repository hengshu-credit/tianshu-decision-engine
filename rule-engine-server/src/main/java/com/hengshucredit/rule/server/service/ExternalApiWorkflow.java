package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BiPredicate;

/** 顺序 N 步协议；已完成步骤不会因后续失败被重新执行。所有等待共享调用截止时间。 */
public final class ExternalApiWorkflow {
    /** 定义外数接口工作流中传输的调用约定。 */
    @FunctionalInterface public interface Transport {
        /**
         * 构造当前步骤实际发送的请求。
         *
         * @param step 当前执行步骤
         * @param context 本次调用的上下文
         * @return 当前步骤实际发送的请求
         */
        Map<String, Object> request(JSONObject step, Map<String, Object> context);
    }
    /** 仅提供静态操作，禁止外部实例化。 */
    private ExternalApiWorkflow() { }

    /**
     * 按协议顺序执行步骤，恢复时复用已确认的调用结果。调用入口见 {@code ExternalApiInvokeService.doInvoke}。
     *
     * @param specification 规范
     * @param input 供本次处理读取的输入字段
     * @param transport 传输
     * @param callbacks 回调
     * @param condition 条件
     * @return 以输出字段名为键的执行结果
     * @throws java.util.concurrent.TimeoutException 本次请求已超过等待时限
     */
    public static Map<String, Object> execute(JSONObject specification, Map<String, Object> input,
            Transport transport, ExternalApiCallbackStore callbacks,
            BiPredicate<Object, Map<String, Object>> condition) throws java.util.concurrent.TimeoutException {
        return execute(specification, input, transport, callbacks, condition, (step, response) -> { });
    }

    /**
     * 按协议顺序执行步骤，恢复时复用已确认的调用结果。调用入口见 {@code ExternalApiInvokeService.doInvoke}。
     *
     * @param specification 规范
     * @param input 供本次处理读取的输入字段
     * @param transport 传输
     * @param callbacks 回调
     * @param condition 条件
     * @param observer 观察器
     * @return 以输出字段名为键的执行结果
     * @throws java.util.concurrent.TimeoutException 本次请求已超过等待时限
     */
    public static Map<String, Object> execute(JSONObject specification, Map<String, Object> input,
            Transport transport, ExternalApiCallbackStore callbacks,
            BiPredicate<Object, Map<String, Object>> condition,
            java.util.function.BiConsumer<JSONObject, Map<String, Object>> observer) throws java.util.concurrent.TimeoutException {
        return execute(specification, input, transport, callbacks, condition, observer, null);
    }

    /**
     * 从已完成步骤检查点恢复；恢复时跳过提交过的步骤，只继续当前等待步骤。
     *
     * @param specification 规范
     * @param input 供本次处理读取的输入字段
     * @param transport 传输
     * @param callbacks 回调
     * @param condition 条件
     * @param observer 观察器
     * @param resume 恢复
     * @return 以输出字段名为键的执行结果
     * @throws java.util.concurrent.TimeoutException 本次请求已超过等待时限
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> execute(JSONObject specification, Map<String, Object> input,
            Transport transport, ExternalApiCallbackStore callbacks,
            BiPredicate<Object, Map<String, Object>> condition,
            java.util.function.BiConsumer<JSONObject, Map<String, Object>> observer,
            Map<String, Object> resume) throws java.util.concurrent.TimeoutException {
        return execute(specification, input, transport, callbacks, condition, observer, resume, null);
    }

    /**
     * 按协议顺序执行步骤，恢复时复用已确认的调用结果。调用入口见 {@code ExternalApiInvokeService.doInvoke}。
     *
     * @param specification 规范
     * @param input 供本次处理读取的输入字段
     * @param transport 传输
     * @param callbacks 回调
     * @param condition 条件
     * @param observer 观察器
     * @param resume 恢复
     * @param persist 接收处理结果的回调
     * @return 当前结果
     * @throws java.util.concurrent.TimeoutException 本次请求已超过等待时限
     */
    static Map<String, Object> execute(JSONObject specification, Map<String, Object> input,
            Transport transport, ExternalApiCallbackStore callbacks, BiPredicate<Object, Map<String, Object>> condition,
            java.util.function.BiConsumer<JSONObject, Map<String, Object>> observer, Map<String, Object> resume,
            java.util.function.Consumer<Map<String, Object>> persist) throws java.util.concurrent.TimeoutException {
        if (resume != null && resume.get("blockedStepId") != null)
            throw ExternalApiWaitingException.manualReview("原外数步骤 " + resume.get("blockedStepId") + " 的受理状态未确认");
        Map<String, Object> context = new LinkedHashMap<>();
        context.putAll(input);
        context.put("input", input);
        Map<String, Object> results = new LinkedHashMap<>();
        Map<String, Object> callbackUrls = new LinkedHashMap<>();
        Map<String, String> registrations = new LinkedHashMap<>();
        boolean pending = false;
        String currentStepId = null;
        boolean resumableRead = false;
        if (resume != null) {
            Object storedResults = resume.get("results");
            if (storedResults instanceof Map<?, ?> map) map.forEach((key, value) -> {
                if (value instanceof Map<?, ?> item) {
                    Map<String, Object> copy = new LinkedHashMap<>();
                    item.forEach((itemKey, itemValue) -> copy.put(String.valueOf(itemKey), itemValue));
                    results.put(String.valueOf(key), copy);
                }
            });
            Object storedRegistrations = resume.get("registrations");
            if (storedRegistrations instanceof Map<?, ?> map) map.forEach((key, value) -> registrations.put(String.valueOf(key), String.valueOf(value)));
            Object storedCallbacks = resume.get("callbacks");
            if (storedCallbacks instanceof Map<?, ?> map) map.forEach((key, value) -> callbackUrls.put(String.valueOf(key), value));
        }
        context.put("steps", results);
        context.put("callbacks", callbackUrls);
        Map<String, Object> last = new LinkedHashMap<>();
        try {
            // 先注册回调，前面的提交请求即可引用 callbacks.<稳定步骤ID>.url。
            if (resume == null) for (Object raw : specification.getJSONArray("steps")) {
                JSONObject step = JSON.parseObject(JSON.toJSONString(raw));
                if (!"CALLBACK".equals(step.getString("type"))) continue;
                String id = step.getString("id");
                JSONObject callback = step.getJSONObject("callback");
                String invocationId = callbacks.register(callback, persist != null);
                registrations.put(id, invocationId);
                callbackUrls.put(id, Map.of("url", callback.getString("url").replace("${invocationId}", invocationId)));
            }
            for (Object raw : specification.getJSONArray("steps")) {
                ExternalApiTrialContext.check();
                JSONObject step = JSON.parseObject(JSON.toJSONString(raw));
                String id = step.getString("id");
                currentStepId = id;
                resumableRead = "CALLBACK".equals(step.getString("type")) || step.getJSONObject("poll") != null;
                if (resume != null && !id.equals(resume.get("stepId")) && results.containsKey(id)) {
                    Object stored = results.get(id);
                    if (stored instanceof Map<?, ?> map && !"SKIPPED".equals(map.get("status"))) {
                        last = new LinkedHashMap<>();
                        for (Map.Entry<?, ?> entry : map.entrySet()) {
                            last.put(String.valueOf(entry.getKey()), entry.getValue());
                        }
                    }
                    continue;
                }
                RequestDeadlineContext.check();
                if (step.get("when") != null && !condition.test(step.get("when"), context)) {
                    results.put(id, Map.of("status", "SKIPPED"));
                    continue;
                }
                Map<String, Object> response;
                int attempts = 0;
                if ("CALLBACK".equals(step.getString("type"))) {
                    String invocationId = registrations.get(id);
                    do {
                        ExternalApiTrialContext.check();
                        RequestDeadlineContext.check();
                        response = callbacks.result(invocationId);
                        if (response == null) pause(100);
                    } while (response == null);
                    JSONObject callback = step.getJSONObject("callback");
                    boolean accepted = ExternalApiExecutionConfig.hasCondition(callback.get("successCondition"))
                            ? condition.test(callback.get("successCondition"), response)
                            : String.valueOf(ExternalApiRequestPlan.read(response, callback.getString("statusPath"))).equals(callback.getString("successValue"));
                    if (!accepted || Boolean.FALSE.equals(response.get("success"))) {
                        response.put("success", false);
                        observer.accept(step, response);
                        throw new CallbackRejected(id);
                    }
                } else {
                    JSONObject poll = step.getJSONObject("poll");
                    int limit = poll == null ? 1 : ExternalApiConfigValidator.nonNegative(poll, "maxAttempts", 20);
                    boolean continueOnFailure = poll != null && "CONTINUE".equalsIgnoreCase(poll.getString("failureMode"));
                    while (true) {
                        ExternalApiTrialContext.check();
                        RequestDeadlineContext.check();
                        boolean fenced = persist != null && (poll == null || poll.get("until") == null);
                        if (fenced) {
                            var intent = checkpoint(id, results, registrations, callbackUrls);
                            intent.put("blockedStepId", id);
                            persist.accept(intent);
                        }
                        try {
                            response = transport.request(step, context);
                        } catch (ExternalApiInvokeService.ApiInvokeException failure) {
                            if (persist != null && !failure.isUnknown() && failure.getRequestIssued() != null) {
                                // Preserve earlier receipts, allowing just this confirmed failed/unsent step to be retried.
                                var retry = checkpoint(id, results, registrations, callbackUrls);
                                retry.put("manualRetry", !RequestDeadlineContext.isDeadlineExceeded(failure));
                                persist.accept(retry);
                                pending = true;
                            }
                            throw failure;
                        }
                        attempts++;
                        Map<String, Object> observed = new LinkedHashMap<>(context);
                        observed.putAll(response);
                        if (poll == null || poll.get("until") == null) break;
                        boolean failed = ExternalApiExecutionConfig.hasCondition(poll.get("failure")) && condition.test(poll.get("failure"), observed);
                        if (!failed && condition.test(poll.get("until"), observed)) break;
                        if (failed && !continueOnFailure || limit > 0 && attempts >= limit) {
                            if (persist != null) {
                                var stopped = checkpoint(id, results, registrations, callbackUrls);
                                stopped.put("manualRetry", true);
                                stopped.put("awaitingPoll", !failed || continueOnFailure);
                                persist.accept(stopped);
                                pending = true;
                            }
                            throw new IllegalStateException(failed && !continueOnFailure ? "外数步骤失败条件命中: " + id
                                    : "外数步骤轮询次数已用尽: " + id);
                        }
                        long interval = ExternalApiConfigValidator.positive(poll, "intervalMs", 1000);
                        double backoff = poll.get("backoffMultiplier") == null ? 1 : poll.getDoubleValue("backoffMultiplier");
                        long maximum = poll.get("maxIntervalMs") == null ? 60000 : poll.getLongValue("maxIntervalMs");
                        pause(Math.min(maximum, (long) (interval * Math.pow(backoff, attempts - 1))));
                    }
                }
                Map<String, Object> stored = new LinkedHashMap<>(response);
                stored.put("stepId", id);
                stored.put("pollAttempts", attempts);
                results.put(id, stored);
                Map<String, Object> checkpoint = checkpoint("__NEXT__", results, registrations, callbackUrls);
                ExternalApiTrialContext.checkpoint(checkpoint);
                if (persist != null) persist.accept(checkpoint);
                observer.accept(step, stored);
                last = response;
            }
            Map<String, Object> result = new LinkedHashMap<>(last);
            result.put("steps", results);
            result.put("success", !Boolean.FALSE.equals(last.get("success")));
            return result;
        } catch (java.util.concurrent.TimeoutException timeout) {
            if (currentStepId != null && RequestDeadlineContext.isDeadlineExceeded(timeout)) {
                pending = true;
                throw new PendingException(currentStepId, results, registrations, callbackUrls, resumableRead, timeout);
            }
            throw timeout;
        } catch (ExternalApiInvokeService.ApiInvokeException failure) {
            if (currentStepId != null && Boolean.FALSE.equals(failure.getRequestIssued())
                    && !failure.isUnknown() && RequestDeadlineContext.isDeadlineExceeded(failure)) {
                pending = true;
                throw new PendingException(currentStepId, results, registrations, callbackUrls, resumableRead, failure);
            }
            throw failure;
        } finally {
            if (!pending) for (String registration : registrations.values()) callbacks.close(registration);
        }
    }

    /**
     * 记录已成功完成的步骤和可以安全恢复的取值。供 {@code execute} 使用。
     *
     * @param step 当前执行步骤
     * @param results 结果
     * @param registrations 注册信息
     * @param callbacks 回调
     * @return 包含{@code kind}、{@code stepId}、{@code results}、{@code registrations}等字段的映射
     */
    private static Map<String,Object> checkpoint(String step, Map<String,Object> results, Map<String,String> registrations,
                                                 Map<String,Object> callbacks) {
        var point = new LinkedHashMap<String,Object>();
        point.put("kind", "WORKFLOW");
        point.put("stepId", step);
        point.put("results", new LinkedHashMap<>(results));
        point.put("registrations", new LinkedHashMap<>(registrations));
        point.put("callbacks", new LinkedHashMap<>(callbacks));
        return point;
    }

    /** 表示当前回调不能作为本次试算的有效结果。 */
    static final class CallbackRejected extends IllegalStateException {
        /**
         * 构造回调拒绝异常，供外数接口工作流使用。
         *
         * @param stepId 步骤标识
         */
        CallbackRejected(String stepId) { super("回调步骤返回失败状态: " + stepId); }
    }

    /** 标记仍需等待外部结果的调用。 */
    public static final class PendingException extends RuntimeException {
        private final String stepId;
        private final Map<String, Object> results;
        private final Map<String, String> registrations;
        private final Map<String, Object> callbacks;
        private final boolean resumableRead;

        /**
         * 保留失败原因和相关上下文，供调用方识别异常并决定后续处理方式。
         *
         * @param stepId 步骤标识
         * @param results 结果
         * @param registrations 注册信息
         * @param callbacks 回调
         * @param resumableRead 是否可恢复的读取
         * @param cause 捕获的{@code Throwable}，用于保留原始失败原因
         */
        private PendingException(String stepId, Map<String, Object> results,
                                 Map<String, String> registrations, Map<String, Object> callbacks,
                                 boolean resumableRead, Throwable cause) {
            super("外数链路等待超时，待恢复步骤：" + stepId, cause);
            this.stepId = stepId;
            this.results = new LinkedHashMap<>(results);
            this.registrations = new LinkedHashMap<>(registrations);
            this.callbacks = new LinkedHashMap<>(callbacks);
            this.resumableRead = resumableRead;
        }

        /**
         * 将步骤执行现场转换为检查点可保存的字段。
         *
         * @return 当前结果
         */
        public Map<String, Object> toMap() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("kind", "WORKFLOW");
            result.put("stepId", stepId);
            result.put("results", results);
            result.put("registrations", registrations);
            result.put("callbacks", callbacks);
            if (resumableRead) result.put("awaitingPoll", true);
            return result;
        }
    }

    /**
     * 在总截止时间内等待下一次检查。供 {@code execute} 使用。
     *
     * @param milliseconds 毫秒
     * @throws IllegalStateException 外数链路等待已中断
     * @throws java.util.concurrent.TimeoutException 本次请求已超过等待时限
     */
    private static void pause(long milliseconds) throws java.util.concurrent.TimeoutException {
        RequestDeadlineContext.check();
        try {
            Thread.sleep(Math.max(1, Math.min(milliseconds, RequestDeadlineContext.remainingMillis())));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("外数链路等待已中断", e);
        }
    }
}
