package com.hengshucredit.rule.server.transfer;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 只返回检查对象和结论。目标凭据值从不进入预检结果。 */
final class TransferEnvironmentReview {
    /**
     * 限制实例化，环境复核仅使用公开配置状态。
     */
    private TransferEnvironmentReview() {}

    /**
     * 逐项比较迁移要求和目标已配置凭据标记，缺乏证据时须人工确认。
     *
     * @param requirements 包内声明的环境要求
     * @param effective 目标生效配置的公开字段
     * @return 已绑定、缺失或待核实的环境检查明细
     */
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

    /**
     * 返回单项环境核验结论，避免暴露凭据内容。
     *
     * @param field 待核验配置名或路径
     * @param status 核验结论
     * @param message 本次处理的提示信息
     * @return 字段、状态和说明组成的记录
     */
    static Map<String,String> row(String field, String status, String message) {
        return Map.of("field", field, "status", status, "message", message);
    }
}
