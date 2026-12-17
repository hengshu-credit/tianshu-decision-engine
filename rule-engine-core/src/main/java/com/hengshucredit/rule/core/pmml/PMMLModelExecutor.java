package com.hengshucredit.rule.core.pmml;

import com.hengshucredit.rule.core.engine.ExecutionCapacityException;

import org.jpmml.evaluator.Evaluator;
import org.jpmml.evaluator.EvaluatorUtil;
import org.jpmml.evaluator.InputField;
import org.jpmml.evaluator.LoadingModelEvaluatorBuilder;
import org.jpmml.evaluator.OutputField;
import org.jpmml.evaluator.TargetField;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.Collections;
import java.util.HexFormat;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;

/**
 * PMML 模型执行器，基于 JPMML-Evaluator 1.7.x 实现。
 * 字段名严格按 PMML 原值匹配，并缓存已经校验的线程安全 Evaluator。
 */
public class PMMLModelExecutor {

    private static final Logger log = LoggerFactory.getLogger(PMMLModelExecutor.class);

    private final Map<String, ModelContext> modelCache = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<String, FutureTask<ModelContext>> loadingModels = new HashMap<>();
    private final int maxCacheSize;
    private final Semaphore loadingPermits;

    /**
     * 按默认容量创建执行器，最多保留十个模型并限制不同模型的并发加载数。
     */
    public PMMLModelExecutor() {
        this(10);
    }

    /**
     * 根据可用资源为模型缓存和并发加载设置相同的容量上限。
     *
     * @param maxCacheSize 已完成模型的缓存容量，同时限定不同模型的并发冷加载数量。
     *                     满载时拒绝新的冷加载，不影响热命中或相同模型的加载等待。
     */
    public PMMLModelExecutor(int maxCacheSize) {
        if (maxCacheSize <= 0) {
            throw new IllegalArgumentException("PMML 模型缓存容量必须大于 0");
        }
        this.maxCacheSize = maxCacheSize;
        this.loadingPermits = new Semaphore(maxCacheSize);
    }

    /**
     * 执行 PMML 模型预测。
     *
     * @param pmmlContentBase64 Base64 编码的 PMML 文件内容
     * @param params 输入参数（字段名 -> 值）
     * @return 预测结果（字段名 -> 值）
     */
    public Map<String, Object> evaluate(String pmmlContentBase64, Map<String, Object> params) {
        return evaluateBytes(decodeContent(pmmlContentBase64), params);
    }

    /**
     * 按文件内容摘要预加载并校验模型，后续按原始字节预测时可复用。
     *
     * @param contentBytes 解码后的 PMML 文件字节
     */
    public void preload(byte[] contentBytes) {
        getOrLoadModelContext(contentDigest(contentBytes), contentBytes);
    }

    /**
     * 按内容摘要查找模型，未缓存时先加载再预测。
     *
     * @param contentBytes PMML 文件的原始字节
     * @param params 按模型字段原名提供的输入映射
     * @return 模型输出字段及对应的解码值
     */
    public Map<String, Object> evaluateBytes(byte[] contentBytes, Map<String, Object> params) {
        ModelContext ctx = getOrLoadModelContext(contentDigest(contentBytes), contentBytes);
        return evaluateModel(ctx, params);
    }

    /**
     * 执行已缓存的模型。缓存身份同时包含稳定模型 key 和内容摘要，模型内容更新后不会复用旧实例。
     *
     * @param modelKey 模型缓存 key（通常为模型 ID）
     * @param modelContentBase64 Base64 编码的 PMML 内容
     * @param params 输入参数
     * @return 预测结果
     */
    public Map<String, Object> evaluateWithKey(String modelKey, String modelContentBase64,
                                               Map<String, Object> params) {
        byte[] contentBytes = decodeContent(modelContentBase64);
        String stableKey = modelKey == null ? "" : modelKey;
        ModelContext ctx = getOrLoadModelContext(
                stableKey + ":" + contentDigest(contentBytes), contentBytes);
        return evaluateModel(ctx, params);
    }

    /**
     * 清除模型缓存。已经开始的调用仍可完成，但清理前的加载不能重新填入缓存。
     */
    public void clearCache() {
        synchronized (modelCache) {
            modelCache.clear();
            loadingModels.clear();
        }
    }

    /**
     * 合并相同缓存键的并发加载。构建在锁外完成，成功后仅由仍登记的任务写入缓存，容量满时淘汰最久未访问项。
     *
     * @param cacheKey 包含内容摘要的缓存身份
     * @param contentBytes 待加载的 PMML 文件字节
     * @return 已校验、可复用的模型上下文
     * @throws ExecutionCapacityException 并发加载名额已用尽
     */
    private ModelContext getOrLoadModelContext(String cacheKey, byte[] contentBytes) {
        FutureTask<ModelContext> loading;
        boolean startsLoading = false;
        synchronized (modelCache) {
            ModelContext cached = modelCache.get(cacheKey);
            if (cached != null) {
                return cached;
            }

            loading = loadingModels.get(cacheKey);
            if (loading == null) {
                if (!loadingPermits.tryAcquire()) {
                    throw new ExecutionCapacityException(ExecutionCapacityException.Resource.PMML_MODEL_LOADING,
                            "PMML 模型加载并发已达上限: " + maxCacheSize);
                }
                loading = new FutureTask<>(() -> loadModelContext(contentBytes));
                loadingModels.put(cacheKey, loading);
                startsLoading = true;
            }
        }

        try {
            // 仅登记任务的调用方负责构建；其它调用方可中断等待，不接管或取消共享加载。
            if (startsLoading) {
                loading.run();
            }
            ModelContext ctx = loading.get();
            synchronized (modelCache) {
                if (loadingModels.remove(cacheKey, loading)) {
                    while (modelCache.size() >= maxCacheSize) {
                        Iterator<String> iter = modelCache.keySet().iterator();
                        String oldestKey = iter.next();
                        iter.remove();
                        log.debug("缓存满，移除旧模型: {}", oldestKey);
                    }
                    modelCache.put(cacheKey, ctx);
                }
            }
            return ctx;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("等待 PMML 模型加载被中断", interrupted);
        } catch (ExecutionException failure) {
            synchronized (modelCache) {
                loadingModels.remove(cacheKey, loading);
            }
            Throwable cause = failure.getCause();
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            if (cause instanceof Error) {
                throw (Error) cause;
            }
            throw new RuntimeException("PMML 模型加载失败: " + cause.getMessage(), cause);
        } finally {
            if (startsLoading) {
                // clearCache 不能释放尚未结束的加载名额；等待方中断也不能代替加载方释放。
                loadingPermits.release();
            }
        }
    }

    /**
     * 从内存字节构建 JPMML 评估器并在复用前执行模型自检。
     *
     * @param contentBytes 解码后的模型文件内容
     * @return 已通过验证的模型上下文
     * @throws RuntimeException 模型构建或验证失败
     */
    ModelContext loadModelContext(byte[] contentBytes) {
        try {
            Evaluator evaluator = new LoadingModelEvaluatorBuilder()
                    .load(new ByteArrayInputStream(contentBytes))
                    .build();
            evaluator.verify();
            log.info("PMML 模型加载成功，输入字段数: {}", evaluator.getInputFields().size());
            return new ModelContext(evaluator);
        } catch (Exception e) {
            throw new RuntimeException("PMML 模型加载失败: " + e.getMessage(), e);
        }
    }

    /**
     * 严格核对输入字段集合，按模型声明准备参数并执行预测。无输出字段时改取已解码的目标字段。
     *
     * @param ctx 已验证的模型上下文
     * @param params 使用 PMML 原始字段名的输入
     * @return 按模型声明顺序整理的预测值
     * @throws RuntimeException 字段不匹配、输入准备或预测失败
     */
    private Map<String, Object> evaluateModel(ModelContext ctx, Map<String, Object> params) {
        Map<String, Object> result = new LinkedHashMap<>();
        Map<String, Object> inputParams = params == null ? Collections.emptyMap() : params;

        try {
            Set<String> expectedNames = new LinkedHashSet<>();
            for (InputField inputField : ctx.evaluator.getInputFields()) {
                expectedNames.add(inputField.getName());
            }
            Set<String> suppliedNames = new LinkedHashSet<>(inputParams.keySet());
            if (!expectedNames.equals(suppliedNames)) {
                Set<String> missing = new LinkedHashSet<>(expectedNames);
                missing.removeAll(suppliedNames);
                Set<String> unexpected = new LinkedHashSet<>(suppliedNames);
                unexpected.removeAll(expectedNames);
                throw new IllegalArgumentException("PMML input field names must match exactly; missing "
                        + missing + ", unexpected " + unexpected);
            }

            Map<String, Object> arguments = new LinkedHashMap<>();
            for (InputField inputField : ctx.evaluator.getInputFields()) {
                String name = inputField.getName();
                arguments.put(name, inputField.prepare(inputParams.get(name)));
            }
            log.debug("PMML 入参 arguments: {}", arguments);

            Map<String, ?> entityResult = ctx.evaluator.evaluate(arguments);
            Map<String, ?> decodedResult = EvaluatorUtil.decodeAll(entityResult);
            log.debug("PMML evaluate 成功，entityResult keys: {}", decodedResult.keySet());

            List<OutputField> outputFields = ctx.evaluator.getOutputFields();
            for (OutputField outputField : outputFields) {
                String outputName = outputField.getName();
                result.put(outputName, convertValue(decodedResult.get(outputName)));
            }

            if (result.isEmpty()) {
                List<TargetField> targetFields = ctx.evaluator.getTargetFields();
                for (TargetField targetField : targetFields) {
                    String targetName = targetField.getName();
                    if (decodedResult.containsKey(targetName)) {
                        result.put(targetName, convertValue(decodedResult.get(targetName)));
                    }
                }
            }

            log.debug("PMML 最终结果: {}", result);
            return result;
        } catch (Exception e) {
            log.error("PMML 模型执行失败: {}", e.getMessage(), e);
            String causeMsg = e.getMessage();
            if (causeMsg == null || causeMsg.isEmpty()) {
                causeMsg = e.toString();
            }
            throw new RuntimeException("PMML 模型执行失败: " + causeMsg, e);
        }
    }

    /**
     * 校验非空内容后解码 PMML 文件。
     *
     * @param contentBase64 模型文件的 Base64 文本
     * @return 用于计算摘要和构建模型的原始字节
     */
    private static byte[] decodeContent(String contentBase64) {
        if (contentBase64 == null || contentBase64.isEmpty()) {
            throw new IllegalArgumentException("PMML 模型内容为空");
        }
        try {
            return Base64.getDecoder().decode(contentBase64);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("PMML 模型内容不是有效的 Base64", e);
        }
    }

    /**
     * 以文件内容生成缓存身份的一部分，防止模型替换后误用旧实例。
     *
     * @param contentBytes PMML 文件字节
     * @return 十六进制 SHA-256 摘要
     */
    private static String contentDigest(byte[] contentBytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(contentBytes);
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("当前 JDK 不支持 SHA-256", e);
        }
    }

    /**
     * 展开单元素列表，多元素列表递归转为数组，并按整数或小数形式整理数字。
     *
     * @param value 评估器解码后的字段值
     * @return 业务结果映射使用的值
     */
    private Object convertValue(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof List) {
            List<?> list = (List<?>) value;
            if (list.size() == 1) {
                return convertValue(list.get(0));
            }
            return list.stream().map(this::convertValue).toArray();
        }
        if (value instanceof Number) {
            Number number = (Number) value;
            if (number.doubleValue() == Math.floor(number.doubleValue())
                    && !Double.isInfinite(number.doubleValue())) {
                return number.longValue();
            }
            return number.doubleValue();
        }
        return value;
    }

    /**
     * 已通过验证的 PMML 评估器封装，同一模型内容可在缓存内共享。
     */
    static class ModelContext {
        private final Evaluator evaluator;

        /**
         * 保存已构建并通过自检的评估器以便缓存复用。
         *
         * @param evaluator 本模型对应的 JPMML 评估器
         */
        private ModelContext(Evaluator evaluator) {
            this.evaluator = evaluator;
        }
    }
}
