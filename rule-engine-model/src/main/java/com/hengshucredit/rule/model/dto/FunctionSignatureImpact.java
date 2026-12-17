package com.hengshucredit.rule.model.dto;

import java.util.List;
import java.util.Map;

/**
 * 修改函数签名前的影响分析。按签名差异核对依赖项，定位需要同步调整的调用方。
 *
 * @param beforeSignature 变更前的签名
 * @param afterSignature 待保存的签名
 * @param changes 参数及返回类型等变更说明
 * @param consumers 引用本函数的资源及定位信息
 * @param message 供确认变更时展示的汇总提示
 */
public record FunctionSignatureImpact(String beforeSignature, String afterSignature,
                                      List<String> changes, List<Map<String, Object>> consumers,
                                      String message) { }
