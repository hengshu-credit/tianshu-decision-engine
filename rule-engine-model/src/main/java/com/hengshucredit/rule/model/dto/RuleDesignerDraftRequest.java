package com.hengshucredit.rule.model.dto;

import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 保存画布的写入契约。继承的 sourceType 和 sourceId 描述设计从哪里来，
 * 本类的 revisionId 和 lockVersion 决定覆盖哪一份草稿。
 */
@Data
@EqualsAndHashCode(callSuper = true)
public class RuleDesignerDraftRequest extends RuleDesignerCompileRequest {
    /** NEW 创建独立修订。OVERWRITE 只更新所选草稿。 */
    private String saveMode;
    /** 新建时可用 REUSE 从 VERSION 来源恢复并复用版本号，默认按新草稿处理。 */
    private String restoreMode;
    /** 仅覆盖时传目标草稿主键。若同时声明来源，须指向这份草稿。 */
    private Long revisionId;
    /** 仅覆盖时传读取到的非负锁版本。保存后改用响应 revision.lockVersion。 */
    private Integer lockVersion;
    /** 每次保存使用一个非空标识，最长 128 个字符。原样重试时复用，变更内容后应更换标识。 */
    private String requestId;
    /** 可选，指向同一规则、相同模型原文的已完成任务。省略时随保存同步编译。 */
    private String compileTaskId;
    /** 规则对外接口的映射配置 JSON 文本，与画布模型分开保存。 */
    private String openApiConfigJson;
    /** 仅 true 表示本次写入接口配置，未指定时保留原配置。 */
    private Boolean updateOpenApiConfig;
}
