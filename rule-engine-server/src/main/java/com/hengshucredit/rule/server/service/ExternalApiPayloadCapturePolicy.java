package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 外数调用报文留存策略。策略只处理诊断/分析副本，不改变规则实际执行对象。
 */
final class ExternalApiPayloadCapturePolicy {
    private static final int MAX_FIELD_BYTES = 50 * 1024 * 1024;
    private static final java.util.regex.Pattern SIMPLE_FIELD = java.util.regex.Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final Object WILDCARD = new Object();

    /** 仅提供静态操作，禁止外部实例化。 */
    private ExternalApiPayloadCapturePolicy() { }

    /**
     * 校验外数报文留存规则。
     *
     * @param configJson 序列化的配置内容
     */
    static void validate(String configJson) {
        parseConfig(configJson);
    }

    /** 外数接口载荷采集策略使用的存储模式枚举。 */
    enum StorageMode { LEGACY, ORIGINAL_ONLY, PROCESSED_ONLY, BOTH }

    /**
     * 确定配置指定的报文存储方式。调用入口见 {@code ExternalApiInvokeService.compactPayload}。
     *
     * @param configJson 序列化的配置内容
     * @param phase 阶段
     * @return 存储模式
     */
    static StorageMode storageMode(String configJson, String phase) {
        return mode(phaseConfig(parseConfig(configJson), phase));
    }

    /**
     * 解析留存模式。供 {@code capture} 使用。
     *
     * @param side 需要比较的一侧
     * @return 存储模式
     */
    private static StorageMode mode(JSONObject side) {
        String value = side.getString("storageMode");
        return value == null ? StorageMode.LEGACY : StorageMode.valueOf(value);
    }

    /**
     * 取得诊断副本中的原始正文。调用入口见 {@code ExternalApiInvokeService.doInvoke}。
     *
     * @param configJson 序列化的配置内容
     * @param phase 阶段
     * @param originalBody 原始请求体
     * @param capture 采集
     * @return 诊断副本中的原始正文，无可用值时返回 null
     */
    static String originalBody(String configJson, String phase, String originalBody, Capture capture) {
        if (originalBody == null) return null;
        JSONObject config = parseConfig(configJson);
        JSONObject phaseConfig = phaseConfig(config, phase);
        StorageMode mode = mode(phaseConfig);
        if (mode == StorageMode.PROCESSED_ONLY) return null;
        if (mode == StorageMode.ORIGINAL_ONLY) return capture == null ? null : capture.capturedBody();
        if (mode == StorageMode.BOTH) return sanitizeOriginalBody(phaseConfig, originalBody, capture);
        Object configured = phaseConfig.get("saveOriginal");
        boolean saveOriginal = configured == null || Boolean.TRUE.equals(configured);
        if (saveOriginal) return sanitizeOriginalBody(phaseConfig, originalBody, capture);
        if (capture != null && "FAILED".equals(String.valueOf(capture.metadata.get("status")))) {
            capture.metadata.put("originalStored", true);
            capture.metadata.put("originalStoredReason", "CAPTURE_FAILED");
            return originalBody;
        }
        return null;
    }

    /**
     * 整理允许保留的原始正文。供 {@code originalBody} 使用。
     *
     * @param phaseConfig 阶段配置
     * @param originalBody 原始请求体
     * @param capture 采集
     * @return 允许保留的原始正文，无可用值时返回 null
     */
    private static String sanitizeOriginalBody(JSONObject phaseConfig, String originalBody, Capture capture) {
        List<FieldPolicy> policies = fieldPolicies(phaseConfig.get("oversizedFields"));
        if (policies.isEmpty()) return originalBody;
        Object structured = parseJson(originalBody);
        if (structured == null) {
            if (capture != null) {
                capture.metadata.put("originalStored", false);
                capture.metadata.put("originalStoredReason", "FIELD_POLICY_REQUIRES_JSON");
            }
            return null;
        }
        Set<String> omitted = new LinkedHashSet<>();
        for (FieldPolicy policy : policies) {
            applyFieldPolicy(structured, policy, parsePath(policy.path), 0, "$", omitted, new LinkedHashSet<>());
        }
        if (capture != null && !omitted.isEmpty()) {
            capture.metadata.put("originalStored", true);
            capture.metadata.put("originalStoredReason", "FIELD_POLICY");
        }
        return JSON.toJSONString(structured);
    }

    /**
     * 按留存策略生成独立的报文副本。调用入口见 {@code ExternalApiInvokeService.capturePayload}。
     *
     * @param configJson 序列化的配置内容
     * @param phase 阶段
     * @param originalBody 原始请求体
     * @param processedBody 已处理的请求体
     * @param variables 可用变量集合
     * @return 采集结果
     */
    static Capture capture(String configJson, String phase, String originalBody,
                           Object processedBody, Map<String, Object> variables) {
        try {
            JSONObject config = parseConfig(configJson);
            JSONObject phaseConfig = phaseConfig(config, phase);
            StorageMode storage = mode(phaseConfig);
            JSONObject decoder = phaseConfig.getJSONObject("decrypt");
            String defaultSource = storage == StorageMode.PROCESSED_ONLY && (decoder == null || !decoder.getBooleanValue("enabled"))
                    ? "PROCESSED" : "ORIGINAL";
            String source = text(phaseConfig.get("source"), defaultSource).toUpperCase(java.util.Locale.ROOT);
            if (storage == StorageMode.ORIGINAL_ONLY) source = "ORIGINAL";
            if (!"ORIGINAL".equals(source) && !"PROCESSED".equals(source)) {
                throw new IllegalArgumentException("报文留存 source 只能是 ORIGINAL 或 PROCESSED");
            }
            Object selected;
            if ("ORIGINAL".equals(source)) {
                if (originalBody == null) return Capture.unavailable(source);
                selected = originalBody;
            } else {
                if (processedBody == null) return Capture.unavailable(source);
                selected = deepCopy(processedBody);
            }

            Set<String> omitted = new LinkedHashSet<>();
            JSONObject decrypt = phaseConfig.getJSONObject("decrypt");
            if (storage != StorageMode.ORIGINAL_ONLY && decrypt != null && Boolean.TRUE.equals(decrypt.getBoolean("enabled"))) {
                String path = text(decrypt.get("path"), "$");
                String mode = text(decrypt.get("mode"), "BASE64").toUpperCase(java.util.Locale.ROOT);
                String key = null;
                if ("TRIPLE_DES_BASE64".equals(mode)) {
                    String keyVariable = text(decrypt.get("keyVariable"), "");
                    if (keyVariable.isBlank() || variables == null || variables.get(keyVariable) == null) {
                        throw new IllegalArgumentException("3DES报文解密必须配置有效 keyVariable");
                    }
                    key = String.valueOf(variables.get(keyVariable));
                }
                if (!"$".equals(path) && selected instanceof String) {
                    Object parsed = parseJson((String) selected);
                    if (parsed == null) throw new IllegalArgumentException("报文解密路径要求报文是 JSON");
                    selected = parsed;
                }
                selected = decryptAtPath(selected, path, mode, key);
                source = source + "+DECRYPTED";
            }

            Object structured = selected;
            if (selected instanceof String && (hasFilters(phaseConfig) || storage != StorageMode.ORIGINAL_ONLY && !"$".equals(pathOf(phaseConfig, "decrypt")))) {
                String text = (String) selected;
                Object parsed = parseJson(text);
                if (parsed != null && (!"$".equals(pathOf(phaseConfig, "decrypt")) || hasFilters(phaseConfig))) {
                    structured = parsed;
                } else if (hasFilters(phaseConfig)) {
                    throw new IllegalArgumentException("配置了字段排除，但报文不是 JSON 对象或数组");
                }
            }
            List<String> excludePaths = stringList(phaseConfig.get("excludePaths"));
            for (String path : excludePaths) {
                List<Object> tokens = parsePath(path);
                if (tokens.isEmpty()) throw new IllegalArgumentException("报文排除路径无效: " + path);
                removeAtPath(structured, tokens, 0, path, omitted);
            }
            List<FieldPolicy> fieldPolicies = fieldPolicies(phaseConfig.get("oversizedFields"));
            Set<String> preservedPaths = new LinkedHashSet<>();
            for (FieldPolicy policy : fieldPolicies) {
                applyFieldPolicy(structured, policy, parsePath(policy.path), 0, "$", omitted, preservedPaths);
            }
            int maxFieldBytes = integer(phaseConfig.get("maxFieldBytes"), 0);
            if (maxFieldBytes < 0 || maxFieldBytes > MAX_FIELD_BYTES) {
                throw new IllegalArgumentException("maxFieldBytes 必须在0到" + MAX_FIELD_BYTES + "之间");
            }
            if (maxFieldBytes > 0) trimLargeFields(structured, maxFieldBytes, "$", omitted, preservedPaths);

            String captured = structured instanceof String && excludePaths.isEmpty() && fieldPolicies.isEmpty() && maxFieldBytes == 0
                    ? (String) structured : JSON.toJSONString(structured);
            if (captured == null) return Capture.unavailable(source);
            return new Capture(captured, metadata(omitted, source,
                    omitted.isEmpty() ? "CAPTURED" : "FILTERED"));
        } catch (RuntimeException error) {
            return Capture.failed(error.getMessage());
        }
    }

    /**
     * 按留存策略生成独立的报文副本。调用入口见 {@code ExternalApiInvokeService.capturePayload}。
     *
     * @param configJson 序列化的配置内容
     * @param phase 阶段
     * @param originalBody 原始请求体
     * @param processedBody 已处理的请求体
     * @return 采集结果
     */
    static Capture capture(String configJson, String phase, String originalBody,
                           Object processedBody) {
        return capture(configJson, phase, originalBody, processedBody, Collections.emptyMap());
    }

    /**
     * 读取留存策略配置。供 {@code capture} 使用。
     *
     * @param configJson 序列化的配置内容
     * @return 留存策略配置
     */
    private static JSONObject parseConfig(String configJson) {
        if (configJson == null || configJson.isBlank()) return new JSONObject();
        try {
            JSONObject config = JSON.parseObject(configJson);
            if (config == null) throw new IllegalArgumentException("报文留存配置不能为空对象");
            phaseConfig(config, "request");
            phaseConfig(config, "response");
            return config;
        } catch (IllegalArgumentException error) {
            throw error;
        } catch (RuntimeException error) {
            throw new IllegalArgumentException("报文留存配置必须是合法 JSON", error);
        }
    }

    /**
     * 选择请求或响应阶段适用的配置。供 {@code capture} 使用。
     *
     * @param config 当前业务配置的字段和值
     * @param phase 阶段
     * @return 请求或响应阶段适用的配置
     */
    private static JSONObject phaseConfig(JSONObject config, String phase) {
        Object value = config.get(phase);
        if (value == null) return new JSONObject();
        if (!(value instanceof Map)) throw new IllegalArgumentException("报文留存 " + phase + " 配置必须是对象");
        JSONObject result;
        if (value instanceof JSONObject jsonObject) {
            result = jsonObject;
        } else {
            result = new JSONObject();
            if (value instanceof Map<?, ?> raw) {
                raw.forEach((key, item) -> {
                    if (key != null) result.put(String.valueOf(key), item);
                });
            }
        }
        mode(result);
        if (result.get("saveOriginal") != null && !(result.get("saveOriginal") instanceof Boolean)) {
            throw new IllegalArgumentException("报文留存 " + phase + " saveOriginal 必须是布尔值");
        }
        Object source = result.get("source");
        if (source != null && !Set.of("ORIGINAL", "PROCESSED").contains(String.valueOf(source).trim().toUpperCase(java.util.Locale.ROOT))) {
            throw new IllegalArgumentException("报文留存 " + phase + " source 只能是 ORIGINAL 或 PROCESSED");
        }
        stringList(result.get("excludePaths"));
        integer(result.get("maxFieldBytes"), 0);
        fieldPolicies(result.get("oversizedFields"));
        JSONObject decrypt = result.getJSONObject("decrypt");
        if (decrypt != null) {
            String mode = text(decrypt.get("mode"), "BASE64").toUpperCase(java.util.Locale.ROOT);
            String path = text(decrypt.get("path"), "$");
            if (!Set.of("BASE64", "TRIPLE_DES_BASE64").contains(mode)) {
                throw new IllegalArgumentException("报文留存 " + phase + " 解密模式不受支持");
            }
            if (parsePath(path).isEmpty()) {
                throw new IllegalArgumentException("报文留存 " + phase + " 解密路径无效: " + path);
            }
            if (Boolean.TRUE.equals(decrypt.getBoolean("enabled"))
                    && "TRIPLE_DES_BASE64".equals(mode)
                    && text(decrypt.get("keyVariable"), "").isBlank()) {
                throw new IllegalArgumentException("报文留存 " + phase + " 3DES解密必须配置 keyVariable");
            }
        }
        return result;
    }

    /**
     * 判断是否启用了报文字段过滤。供 {@code capture} 使用。
     *
     * @param config 当前业务配置的字段和值，读取 {@code excludePaths}、{@code oversizedFields}、{@code maxFieldBytes}等字段
     * @return 是否启用了报文字段过滤
     */
    private static boolean hasFilters(JSONObject config) {
        return !stringList(config.get("excludePaths")).isEmpty()
                || !fieldPolicies(config.get("oversizedFields")).isEmpty()
                || integer(config.get("maxFieldBytes"), 0) > 0;
    }

    /**
     * 取得留存规则指向的字段路径。供 {@code capture} 使用。
     *
     * @param config 当前业务配置的字段和值
     * @param key 查找或写入时使用的键
     * @return 留存规则指向的字段路径
     */
    private static String pathOf(JSONObject config, String key) {
        JSONObject decrypt = config.getJSONObject(key);
        return decrypt == null ? "$" : text(decrypt.get("path"), "$");
    }

    /**
     * 生成报文留存情况的元数据。供 {@code failed} 使用。
     *
     * @param omitted 当前流程省略的内容
     * @param source 原始数据
     * @param status 状态值
     * @return 包含{@code status}、{@code source}、{@code omittedPaths}字段的映射
     */
    private static Map<String, Object> metadata(Set<String> omitted, String source, String status) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", status);
        result.put("source", source);
        result.put("omittedPaths", new ArrayList<>(omitted));
        return result;
    }

    /**
     * 只解密指定路径上的值。供 {@code capture} 使用。
     *
     * @param root 遍历的根节点
     * @param path 需要定位的路径
     * @param mode 处理模式
     * @param key 查找或写入时使用的键
     * @return 指定路径上的内容
     */
    private static Object decryptAtPath(Object root, String path, String mode, String key) {
        List<Object> tokens = parsePath(path);
        if (tokens.isEmpty()) throw new IllegalArgumentException("报文解密路径无效: " + path);
        if (tokens.size() == 1 && "$".equals(tokens.get(0))) return decryptValue(root, mode, key);
        Object target = readAtPath(root, tokens, 0);
        if (!(target instanceof String)) throw new IllegalArgumentException("报文解密路径必须指向字符串: " + path);
        Object decrypted = decryptValue(target, mode, key);
        if (!replaceAtPath(root, tokens, 0, decrypted)) throw new IllegalArgumentException("报文解密路径不存在: " + path);
        return root;
    }

    /**
     * 解密留存配置指定的字段。供 {@code decryptAtPath} 使用。
     *
     * @param value 待处理的原值
     * @param mode 处理模式
     * @param key 查找或写入时使用的键
     * @return 解密留存配置指定的字段
     */
    private static Object decryptValue(Object value, String mode, String key) {
        if (!(value instanceof String)) throw new IllegalArgumentException("报文解密内容必须是字符串");
        try {
            byte[] encrypted = Base64.getDecoder().decode((String) value);
            byte[] decrypted;
            if ("BASE64".equals(mode)) {
                decrypted = encrypted;
            } else if ("TRIPLE_DES_BASE64".equals(mode)) {
                byte[] keyBytes = Base64.getDecoder().decode(key);
                if (keyBytes.length != 24) throw new IllegalArgumentException("3DES密钥必须是24字节 Base64");
                Cipher cipher = Cipher.getInstance("DESede/ECB/PKCS5Padding");
                cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(keyBytes, "DESede"));
                decrypted = cipher.doFinal(encrypted);
            } else {
                throw new IllegalArgumentException("不支持的报文解密模式: " + mode);
            }
            return new String(decrypted, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException error) {
            throw error;
        } catch (Exception error) {
            throw new IllegalArgumentException("报文解密失败，请检查密文或密钥", error);
        }
    }

    /**
     * 解析可按字段处理的JSON内容。供 {@code capture} 使用。
     *
     * @param value 转换前的原始值
     * @return 可按字段处理的JSON内容，无可用值时返回 null
     */
    private static Object parseJson(String value) {
        try { return JSON.parse(value); } catch (RuntimeException ignored) { return null; }
    }

    /**
     * 递归复制嵌套值，避免后续写入影响原对象。供 {@code capture} 使用。
     *
     * @param value 待处理的原值
     * @return 深度副本，无可用值时返回 null
     */
    private static Object deepCopy(Object value) {
        if (value == null) return null;
        if (value instanceof String || value instanceof Number || value instanceof Boolean) return value;
        return JSON.parse(JSON.toJSONString(value));
    }

    /**
     * 将策略配置解析成字符串列表。供 {@code capture} 使用。
     *
     * @param value 待处理的原值
     * @return 字符串列表
     */
    private static List<String> stringList(Object value) {
        if (value == null) return Collections.emptyList();
        if (!(value instanceof JSONArray) && !(value instanceof List)) {
            throw new IllegalArgumentException("excludePaths 必须是字符串数组");
        }
        List<String> result = new ArrayList<>();
        for (Object item : (List<?>) value) {
            if (!(item instanceof String) || ((String) item).isBlank()) throw new IllegalArgumentException("excludePaths 必须只包含非空字符串");
            if (parsePath((String) item).isEmpty()) throw new IllegalArgumentException("报文排除路径无效: " + item);
            result.add((String) item);
        }
        return result;
    }

    /**
     * 读取整数形式的限制值。供 {@code capture} 使用。
     *
     * @param value 转换前的原始值
     * @param fallback 未取得有效值时的备用值
     * @return 整数形式的限制值
     * @throws IllegalArgumentException maxFieldBytes 必须是整数
     */
    private static int integer(Object value, int fallback) {
        if (value == null) return fallback;
        try { return new java.math.BigDecimal(String.valueOf(value)).intValueExact(); }
        catch (RuntimeException error) { throw new IllegalArgumentException("maxFieldBytes 必须是整数", error); }
    }

    /**
     * 拆分待处理的字段路径。供 {@code capture} 使用。
     *
     * @param value 转换前的原始值
     * @return 路径列表
     */
    private static List<Object> parsePath(String value) {
        if (value == null || value.isBlank() || !value.startsWith("$")) return Collections.emptyList();
        List<Object> tokens = new ArrayList<>();
        tokens.add("$");
        int index = 1;
        while (index < value.length()) {
            char current = value.charAt(index);
            if (current == '.') {
                int end = index + 1;
                while (end < value.length() && value.charAt(end) != '.' && value.charAt(end) != '[') end++;
                if (end == index + 1) return Collections.emptyList();
                tokens.add(value.substring(index + 1, end));
                index = end;
            } else if (current == '[') {
                if (index + 1 < value.length() && (value.charAt(index + 1) == '"' || value.charAt(index + 1) == '\'')) {
                    int start = index + 1;
                    char quote = value.charAt(start);
                    int cursor = start + 1;
                    for (; cursor < value.length(); cursor++) {
                        if (value.charAt(cursor) == '\\') cursor++;
                        else if (value.charAt(cursor) == quote) break;
                    }
                    if (cursor + 1 >= value.length() || value.charAt(cursor + 1) != ']') return Collections.emptyList();
                    try { tokens.add(JSON.parseObject(value.substring(start, cursor + 1), String.class)); }
                    catch (RuntimeException invalid) { return Collections.emptyList(); }
                    index = cursor + 2;
                    continue;
                }
                int end = value.indexOf(']', index);
                if (end < 0) return Collections.emptyList();
                String token = value.substring(index + 1, end);
                if ("*".equals(token)) tokens.add(WILDCARD);
                else if (token.matches("\\d+")) tokens.add(Integer.valueOf(token));
                else return Collections.emptyList();
                index = end + 1;
            } else return Collections.emptyList();
        }
        return tokens;
    }

    /**
     * 删除目标路径上的敏感信息。供 {@code capture} 使用。
     *
     * @param current 当前生效的值
     * @param tokens 令牌
     * @param index 当前处理位置的下标
     * @param originalPath 原始路径
     * @param omitted 当前流程省略的内容
     */
    private static void removeAtPath(Object current, List<Object> tokens, int index,
                                     String originalPath, Set<String> omitted) {
        if (index == tokens.size() - 1) return;
        Object token = tokens.get(index + 1);
        if (token == WILDCARD) {
            if (current instanceof List) {
                List<?> values = (List<?>) current;
                if (index + 1 == tokens.size() - 1) {
                    if (!values.isEmpty()) omitted.add(originalPath);
                    values.clear();
                    return;
                }
                for (int i = values.size() - 1; i >= 0; i--) {
                    removeAtPath(values.get(i), tokens, index + 1, originalPath, omitted);
                }
            }
            return;
        }
        if (index + 1 == tokens.size() - 1) {
            if (current instanceof Map && token instanceof String) {
                if (((Map<?, ?>) current).remove(token) != null) omitted.add(originalPath);
            } else if (current instanceof List && token instanceof Integer) {
                int position = (Integer) token;
                if (position >= 0 && position < ((List<?>) current).size()) { ((List<?>) current).remove(position); omitted.add(originalPath); }
            }
            return;
        }
        Object next = readChild(current, token);
        if (next != null) removeAtPath(next, tokens, index + 1, originalPath, omitted);
    }

    /**
     * 汇总逐字段的留存规则。供 {@code capture} 使用。
     *
     * @param value 待处理的原值
     * @return 字段策略列表
     */
    private static List<FieldPolicy> fieldPolicies(Object value) {
        if (value == null) return Collections.emptyList();
        if (!(value instanceof JSONArray) && !(value instanceof List)) {
            throw new IllegalArgumentException("oversizedFields 必须是数组");
        }
        List<FieldPolicy> result = new ArrayList<>();
        Set<String> paths = new LinkedHashSet<>();
        for (Object item : (List<?>) value) {
            if (!(item instanceof Map<?, ?> map)) throw new IllegalArgumentException("oversizedFields 项必须是对象");
            String path = text(map.get("path"), "");
            if (path.isBlank() || "$".equals(path) || parsePath(path).isEmpty()) {
                throw new IllegalArgumentException("超长字段路径无效: " + path);
            }
            if (!paths.add(path)) throw new IllegalArgumentException("超长字段路径不能重复: " + path);
            Object storeValue = map.get("store");
            if (storeValue != null && !(storeValue instanceof Boolean)) {
                throw new IllegalArgumentException("超长字段 store 必须是布尔值");
            }
            result.add(new FieldPolicy(path, !Boolean.FALSE.equals(storeValue)));
        }
        return result;
    }

    /**
     * 将单条策略应用到对应字段。供 {@code capture} 使用。
     *
     * @param current 当前生效的值
     * @param policy 本次生效的策略
     * @param tokens 令牌
     * @param index 当前处理位置的下标
     * @param path 需要定位的路径
     * @param omitted 当前流程省略的内容
     * @param preservedPaths 保留的路径
     */
    private static void applyFieldPolicy(Object current, FieldPolicy policy, List<Object> tokens,
                                         int index, String path, Set<String> omitted,
                                         Set<String> preservedPaths) {
        if (index + 1 >= tokens.size()) return;
        Object token = tokens.get(index + 1);
        if (token == WILDCARD) {
            if (current instanceof Map<?, ?> map) {
                for (Object key : new ArrayList<>(map.keySet())) {
                    applyFieldPolicy(map.get(key), policy, tokens, index + 1,
                            childPath(path, key), omitted, preservedPaths);
                }
            } else if (current instanceof List<?> list) {
                if (index + 1 == tokens.size() - 1) {
                    if (policy.store) preservedPaths.add(path);
                    else { list.clear(); omitted.add(policy.path); }
                    return;
                }
                for (int i = 0; i < list.size(); i++) {
                    applyFieldPolicy(list.get(i), policy, tokens, index + 1,
                            path + "[" + i + "]", omitted, preservedPaths);
                }
            }
            return;
        }
        if (index + 1 == tokens.size() - 1) {
            Object value = readChild(current, token);
            if (value == null) return;
            String actualPath = childPath(path, token);
            if (policy.store) {
                preservedPaths.add(actualPath);
            } else if (current instanceof Map<?, ?> map && token instanceof String) {
                ((Map<?, ?>) map).remove(token);
                omitted.add(actualPath);
            } else if (current instanceof List<?> list && token instanceof Integer) {
                int position = (Integer) token;
                if (position >= 0 && position < list.size()) {
                    list.remove(position);
                    omitted.add(actualPath);
                }
            }
            return;
        }
        Object next = readChild(current, token);
        if (next != null) {
            applyFieldPolicy(next, policy, tokens, index + 1,
                    childPath(path, token),
                    omitted, preservedPaths);
        }
    }

    /**
     * 限制超大字段占用的日志空间。供 {@code capture} 使用。
     *
     * @param current 当前生效的值
     * @param maxBytes 最大字节数
     * @param path 需要定位的路径
     * @param omitted 当前流程省略的内容
     * @param preservedPaths 保留的路径
     */
    private static void trimLargeFields(Object current, int maxBytes, String path,
                                        Set<String> omitted, Set<String> preservedPaths) {
        if (current instanceof Map<?, ?> map) {
            for (Object key : new ArrayList<>(map.keySet())) {
                Object value = map.get(key);
                String childPath = childPath(path, key);
                if (JSON.toJSONString(value).getBytes(StandardCharsets.UTF_8).length > maxBytes
                        && !isPreserved(childPath, preservedPaths)) { map.remove(key); omitted.add(childPath); }
                else trimLargeFields(value, maxBytes, childPath, omitted, preservedPaths);
            }
        } else if (current instanceof List<?> list) {
            for (int i = list.size() - 1; i >= 0; i--) {
                String childPath = path + "[" + i + "]";
                if (JSON.toJSONString(list.get(i)).getBytes(StandardCharsets.UTF_8).length > maxBytes
                        && !isPreserved(childPath, preservedPaths)) { list.remove(i); omitted.add(childPath); }
                else trimLargeFields(list.get(i), maxBytes, childPath, omitted, preservedPaths);
            }
        }
    }

    /**
     * 构造下一层字段的访问路径。供 {@code trimLargeFields} 使用。
     *
     * @param parent 上级
     * @param key 查找或写入时使用的键
     * @return 下一层字段的访问路径
     */
    private static String childPath(String parent, Object key) {
        if (key instanceof Integer) return parent + "[" + key + "]";
        String name = String.valueOf(key);
        return SIMPLE_FIELD.matcher(name).matches() ? parent + "." + name : parent + "[" + JSON.toJSONString(name) + "]";
    }

    /**
     * 判断当前路径是否应保留原值。供 {@code trimLargeFields} 使用。
     *
     * @param path 需要定位的路径
     * @param preservedPaths 保留的路径
     * @return 当前路径是否应保留原值
     */
    private static boolean isPreserved(String path, Set<String> preservedPaths) {
        return preservedPaths.stream().anyMatch(p -> path.equals(p) || path.startsWith(p + ".") || path.startsWith(p + "[") || p.startsWith(path + ".") || p.startsWith(path + "["));
    }

    /**
     * 按对象键或数组下标读取子项。供 {@code readAtPath} 使用。
     *
     * @param current 当前生效的值
     * @param token 用于核验访问身份的令牌
     * @return 当前对象属性或数组元素的值
     */
    private static Object readChild(Object current, Object token) {
        if (current instanceof Map && token instanceof String) return ((Map<?, ?>) current).get(token);
        if (current instanceof List && token instanceof Integer) {
            int position = (Integer) token; return position >= 0 && position < ((List<?>) current).size() ? ((List<?>) current).get(position) : null;
        }
        return null;
    }

    /**
     * 按留存配置中的路径取值。供 {@code decryptAtPath} 使用。
     *
     * @param root 遍历的根节点
     * @param tokens 令牌
     * @param index 当前处理位置的下标
     * @return 指定路径上的内容
     */
    private static Object readAtPath(Object root, List<Object> tokens, int index) {
        if (index == tokens.size() - 1) return root;
        Object next = readChild(root, tokens.get(index + 1));
        return next == null ? null : readAtPath(next, tokens, index + 1);
    }

    /**
     * 将字段替换为处理后的值。供 {@code decryptAtPath} 使用。
     *
     * @param root 遍历的根节点
     * @param tokens 令牌
     * @param index 当前处理位置的下标
     * @param value 待处理的原值
     * @return 本次操作是否成功
     */
    private static boolean replaceAtPath(Object root, List<Object> tokens, int index, Object value) {
        if (index + 1 == tokens.size() - 1) {
            Object token = tokens.get(index + 1);
            if (root instanceof JSONObject map && token instanceof String) {
                map.put((String) token, value);
                return true;
            }
            if (root instanceof JSONArray list && token instanceof Integer) {
                int position = (Integer) token;
                if (position >= 0 && position < list.size()) {
                    list.set(position, value);
                    return true;
                }
            }
            return false;
        }
        Object next = readChild(root, tokens.get(index + 1));
        return next != null && replaceAtPath(next, tokens, index + 1, value);
    }

    /**
     * 取得输入的文本表示。供 {@code pathOf} 使用。
     *
     * @param value 待检查或整理的文本，可为空
     * @param fallback 未取得有效值时的备用值
     * @return 输入的文本表示
     */
    private static String text(Object value, String fallback) { return value == null ? fallback : String.valueOf(value).trim(); }

    /**
     * 封装外数接口载荷采集策略使用的字段策略。
     *
     * @param path 需要定位的路径
     * @param store 是否存储
     */
    private record FieldPolicy(String path, boolean store) { }

    /** 外数接口载荷采集策略使用的采集结果。 */
    static final class Capture {
        private final String capturedBody;
        private final Map<String, Object> metadata;
        /**
         * 构造采集，供外数接口载荷采集策略使用。
         *
         * @param capturedBody 采集结果请求体
         * @param metadata 关联元数据
         */
        private Capture(String capturedBody, Map<String, Object> metadata) { this.capturedBody = capturedBody; this.metadata = metadata; }
        /**
         * 标记本次没有可用的原始报文。
         *
         * @param source 原始数据
         * @return 采集结果
         */
        static Capture unavailable(String source) { return new Capture(null, ExternalApiPayloadCapturePolicy.metadata(Collections.<String>emptySet(), source, "UNAVAILABLE")); }
        /**
         * 记录报文采集失败的原因。
         *
         * @param message 返回或记录的提示信息
         * @return 采集结果
         */
        static Capture failed(String message) { Map<String, Object> m = ExternalApiPayloadCapturePolicy.metadata(Collections.<String>emptySet(), "", "FAILED"); m.put("message", message == null ? "报文留存处理失败" : message); return new Capture(null, m); }
        /**
         * 返回本次已经留存的正文。
         *
         * @return 本次已经留存的正文
         */
        String capturedBody() { return capturedBody; }
        /**
         * 生成报文留存情况的元数据。
         *
         * @return 报文留存情况的元数据
         */
        Map<String, Object> metadata() { return metadata; }
    }
}
