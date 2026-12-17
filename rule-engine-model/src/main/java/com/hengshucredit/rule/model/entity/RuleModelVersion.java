package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import java.time.LocalDateTime;

/** 冻结模型原件、输入输出和执行依赖的版本快照。运行时可按快照摘要校验依赖，列表查询省略完整执行包。 */
@Data
@TableName("rule_model_version")
public class RuleModelVersion implements AccountOwnedRecord {
    /** 服务端记录的控制台账户 ID，历史归属不明时可为空。 */
    @com.baomidou.mybatisplus.annotation.TableField(fill = com.baomidou.mybatisplus.annotation.FieldFill.INSERT, updateStrategy = com.baomidou.mybatisplus.annotation.FieldStrategy.NEVER)
    private Long actorUserId;
    /** 模型版本快照主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 模型 ID。 */
    private Long modelId;
    /** 不可变模型快照序号，供冻结依赖和历史执行定位。 */
    private Integer version;
    /** 可供展示和复用的业务版本号。 */
    private Integer businessVersion;
    /**
     * 为模型版本列表和历史对比读取展示版本。
     *
     * @return 优先返回业务版本号，未记录业务版本的旧数据回退到快照序号
     */
    public Integer getDisplayVersion() { return businessVersion == null ? version : businessVersion; }
    /** 冻结版本的模型原件标识，兼容历史 Base64 内容。 */
    private String modelContent;
    /** 随本版本冻结的模型配置 JSON。 */
    private String modelConfig;
    /** 冻结的模型文件格式，PMML=预测模型标记语言，ONNX=开放神经网络交换格式，PYTHON_PACKAGE=可信 Python 模型包。 */
    private String modelFormat;
    /** 上传时的模型文件名快照。 */
    private String modelFileName;
    /** 模型文件大小，单位字节。 */
    private Long modelFileSize;
    /** 模型文件原始内容的 SHA-256 摘要。 */
    private String modelDigest;
    /** 精确输入字段结构及类型约束 JSON。 */
    private String inputSchemaJson;
    /** 精确输出字段结构及类型约束 JSON。 */
    private String outputSchemaJson;
    /** 制品或模型的校验报告 JSON。 */
    private String validationReportJson;
    /** 运行环境与依赖版本约束 JSON。 */
    private String runtimeConstraintsJson;
    /** 完整模型字段与冻结依赖执行包，不通过版本列表接口传输。 */
    private String executionSnapshotJson;
    /** 完整执行快照 SHA-256。 */
    private String executionSnapshotDigest;
    /** 模型样例验证状态，NOT_PROVIDED=未提供样例，PASSED=样例验证通过，空值表示无历史记录。 */
    private String sampleStatus;
    /** 模型版本状态，0=停用，1=启用。 */
    private Integer status;
    /** 变更说明。 */
    private String changeLog;
    /** 保存本次模型版本的操作人。 */
    private String publishBy;

    /** 发布时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime publishTime;
}
