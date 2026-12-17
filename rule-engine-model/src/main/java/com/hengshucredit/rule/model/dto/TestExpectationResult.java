package com.hengshucredit.rule.model.dto;

import lombok.Data;
import java.util.ArrayList;
import java.util.List;

/** 将本次执行快照与测试预期比较后的结论。逐项断言和报文差异分开列出，执行成功与预期通过分别判断。 */
@Data
public class TestExpectationResult {
    /** PASSED / FAILED / NOT_CONFIGURED / INVALID / NOT_EVALUATED；与执行状态独立。 */
    private String status;
    /** 整体校验结论或未执行校验的原因。 */
    private String message;
    /** 按输出字段逐项核对的断言结果。 */
    private List<Check> checks = new ArrayList<>();
    /** 比较预期和实际响应快照得到的差异。 */
    private List<Diff> diffs = new ArrayList<>();
    /** 差异明细是否因数量限制而截断。 */
    private boolean truncated;

    /**
     * 一项输出字段断言的比较结果。按引用类型和主键定位字段，用缺失标记区分未返回与显式空值。
     *
     * @param refType 字段引用类型
     * @param refId 字段引用主键的字符串形式
     * @param label 字段的展示标签
     * @param operator 比较运算符
     * @param status 该项断言的判定结果
     * @param message 判定或失败原因
     * @param expectedJson 序列化后的预期值
     * @param actualJson 序列化后的实际值
     * @param actualMissing 实际响应中是否缺少该字段
     */
    public record Check(String refType, String refId, String label, String operator, String status,
                        String message, String expectedJson, String actualJson, boolean actualMissing) { }
    /**
     * 响应快照中的一处差异。配合两侧的缺失标记识别新增、删除或值变化。
     *
     * @param path 差异在响应中的字段路径
     * @param expectedJson 预期值的 JSON 文本
     * @param actualJson 实际值的 JSON 文本
     * @param expectedMissing 预期快照中是否缺少该位置
     * @param actualMissing 实际响应中是否缺少该位置
     */
    public record Diff(String path, String expectedJson, String actualJson,
                       boolean expectedMissing, boolean actualMissing) { }
}
