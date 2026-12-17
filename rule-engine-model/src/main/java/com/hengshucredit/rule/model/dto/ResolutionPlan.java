package com.hengshucredit.rule.model.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/** 规则、模型或变量的依赖解析结果。调用方只需准备外部输入，运行时节点由引擎取值，输出供生成结果契约。 */
@Data
public class ResolutionPlan {
    /** 需要调用方提供的外层入参。 */
    private List<ResolvedField> externalInputs = new ArrayList<>();
    /** 引擎在执行中准备的中间字段和来源节点。 */
    private List<ResolvedField> runtimeNodes = new ArrayList<>();
    /** 将返回给调用方的字段定义。 */
    private List<ResolvedField> outputs = new ArrayList<>();
    /** 解析依赖或合并字段时发现的问题。 */
    private List<String> diagnostics = new ArrayList<>();
}
