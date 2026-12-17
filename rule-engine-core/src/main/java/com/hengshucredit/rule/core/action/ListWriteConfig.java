package com.hengshucredit.rule.core.action;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Set;

/** 设计器编译与运行时共用的名单动作配置校验。 */
public final class ListWriteConfig {
    /**
     * 限制实例化，编译器和运行时共用静态名单校验方法。
     */
    private ListWriteConfig() { }

    /**
     * 提取名单操作配置，按条目原顺序记录内容类型并在编译前校验。
     *
     * @param action 设计器中的名单写入动作
     * @return 不含动态值表达式的已校验配置
     */
    public static JSONObject fromAction(JSONObject action) {
        JSONObject config = new JSONObject(true);
        for (String key : new String[]{"listIds", "operation", "expiryMode", "duration", "durationUnit", "expireTime", "writeInTestGroup", "writeOnFailure"}) {
            if (action.containsKey(key)) config.put(key, action.get(key));
        }
        JSONArray entries = action.getJSONArray("entries");
        JSONArray types = new JSONArray();
        if (entries != null) for (Object raw : entries) types.add(((JSONObject) raw).getString("itemType"));
        config.put("itemTypes", types);
        validate(config);
        return config;
    }

    /**
     * 校验名单 ID、内容类型、操作和执行开关。移除操作无需有效期。
     *
     * @param config 编译或执行时的名单动作配置
     * @throws IllegalArgumentException 必需项缺失、类型错误或有效期无效
     */
    public static void validate(JSONObject config) {
        for (String key : new String[]{"writeInTestGroup", "writeOnFailure"}) {
            if (config.containsKey(key) && !(config.get(key) instanceof Boolean)) {
                throw new IllegalArgumentException("名单执行条件必须是布尔值");
            }
        }
        JSONArray ids = config.getJSONArray("listIds");
        if (ids == null || ids.isEmpty()) throw new IllegalArgumentException("名单落库请至少选择一个名单");
        for (Object id : ids) positiveLong(id, "名单 ID");
        if (!Set.of("MERGE", "OVERWRITE", "ADD_ONLY", "REMOVE").contains(config.getString("operation") == null ? "" : config.getString("operation"))) {
            throw new IllegalArgumentException("名单落库操作无效");
        }
        JSONArray types = config.getJSONArray("itemTypes");
        if (types == null || types.isEmpty()) throw new IllegalArgumentException("名单落库请至少添加一个内容字段");
        Set<String> allowed = Set.of("MOBILE", "ID_CARD", "ADDRESS", "IP", "DEVICE", "NAME", "GPS", "EMAIL", "BANK_CARD", "OTHER");
        for (Object type : types) if (type == null || !allowed.contains(String.valueOf(type))) throw new IllegalArgumentException("名单内容类型无效");
        if ("REMOVE".equals(config.getString("operation"))) return;
        String mode = config.getString("expiryMode");
        if ("PERMANENT".equals(mode)) return;
        if ("DURATION".equals(mode)) {
            positiveLong(config.get("duration"), "名单有效时长");
            if (!Set.of("MINUTES", "HOURS", "DAYS", "MONTHS").contains(config.getString("durationUnit") == null ? "" : config.getString("durationUnit"))) throw new IllegalArgumentException("名单有效时长单位无效");
        } else if ("UNTIL".equals(mode)) {
            try { LocalDateTime.parse(config.getString("expireTime").replace(' ', 'T')); }
            catch (RuntimeException error) { throw new IllegalArgumentException("请设置有效的名单失效时间", error); }
        } else throw new IllegalArgumentException("名单有效期配置无效");
    }

    /**
     * 精确读取名单 ID 或时长，拒绝截断小数或溢出。
     *
     * @param value 数字或可解析的数字文本
     * @param label 错误提示使用的字段名
     * @return 可由 long 表示的正整数
     * @throws IllegalArgumentException 无法转换为正整数
     */
    public static long positiveLong(Object value, String label) {
        try {
            long id = new BigDecimal(String.valueOf(value)).longValueExact();
            if (id > 0) return id;
        } catch (NumberFormatException | ArithmeticException ignored) { }
        throw new IllegalArgumentException(label + "必须是正整数");
    }

    /**
     * 名单写入时按绝对日期或相对时长计算失效时刻。
     *
     * @param config 已校验的名单动作配置
     * @param now 相对有效期起点
     * @return 本地失效时间，移除或永久有效时为 null
     */
    public static LocalDateTime expiresAt(JSONObject config, LocalDateTime now) {
        if ("REMOVE".equals(config.getString("operation")) || "PERMANENT".equals(config.getString("expiryMode"))) return null;
        if ("UNTIL".equals(config.getString("expiryMode"))) return LocalDateTime.parse(config.getString("expireTime").replace(' ', 'T'));
        long duration = positiveLong(config.get("duration"), "名单有效时长");
        return switch (config.getString("durationUnit")) {
            case "MINUTES" -> now.plusMinutes(duration);
            case "HOURS" -> now.plusHours(duration);
            case "MONTHS" -> now.plusMonths(duration);
            default -> now.plusDays(duration);
        };
    }
}
