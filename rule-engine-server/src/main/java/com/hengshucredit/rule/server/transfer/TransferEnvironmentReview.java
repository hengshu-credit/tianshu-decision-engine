package com.hengshucredit.rule.server.transfer;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 只返回检查对象和结论。目标凭据值从不进入预检结果。 */
final class TransferEnvironmentReview {
    private TransferEnvironmentReview() {}

    static List<Map<String,String>> check(List<String> requirements, Map<String,Object> effective) {
        var result = new ArrayList<Map<String,String>>();
        var configured = effective != null && effective.get("_secretConfigured") instanceof Map<?,?> map ? map : Map.of();
        for (String field : requirements) {
            Object enabled = configured.get(field);
            if (field.startsWith("/") && enabled instanceof Boolean present) {
                result.add(row(field, present ? "BOUND" : "MISSING",
                        present ? "目标生效配置已保存该凭据" : "目标生效配置标记该凭据为空"));
            } else {
                result.add(row(field, "UNKNOWN", "需在目标环境核对"));
            }
        }
        return result;
    }

    static Map<String,String> row(String field, String status, String message) {
        return Map.of("field", field, "status", status, "message", message);
    }
}
