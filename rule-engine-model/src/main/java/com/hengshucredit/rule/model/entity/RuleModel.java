package com.hengshucredit.rule.model.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;
import java.time.LocalDateTime;
import java.util.List;

/** 模型文件、输入输出契约及运行配置。导入时核验原始字段名与摘要，发布后按版本快照定位实际执行内容。 */
@Data
@TableName("rule_model")
public class RuleModel {
    /** 模型主键。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 所属项目ID（全局模型可为空） */
    private Long projectId;
    /** 所属项目编码。 */
    private String projectCode;
    /** 所属项目名称。 */
    private String projectName;

    /** 作用范围：GLOBAL-全局，PROJECT-项目级 */
    private String scope;

    /** 调用和展示使用的原始模型编码。 */
    private String modelCode;
    /** 模型名称。 */
    private String modelName;
    /** 模型大类：LR-逻辑回归/XGBOOST-XGBoost/LIGHTGBM-LightGBM/CATBOOST-CatBoost/RANDOM_FOREST-RandomForest/NEURAL_NET-神经网络/SVM-SVM */
    private String modelType;
    /** 模型文件格式，支持 PMML、ONNX 和 PYTHON_PACKAGE。 */
    private String modelFormat;
    /** 模型描述。 */
    private String description;

    /** 模型原件的存储引用，上传和兼容历史内容时可为 Base64 文本。 */
    private String modelContent;
    /** 上传时的文件名。 */
    private String modelFileName;
    /** 文件大小（字节）。 */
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

    /** 格式特有配置（JSON） */
    private String modelConfig;

    /** 是否在服务启动时预加载模型：0-否，1-是 */
    private Integer preloadOnStartup;
    /** 单次模型执行超时时间（毫秒） */
    private Integer executionTimeoutMs;

    /** 模型输入字段总数。 */
    private Integer inputFieldCount;
    /** 输出字段数量。 */
    private Integer outputFieldCount;
    /** 分类模型目标变量的类别信息。 */
    private String targetCategories;

    /** 训练信息（JSON） */
    private String trainingInfo;

    /** 模型文件自身声明的版本文本。 */
    private String modelVersion;
    /** 平台当前设计版本号。 */
    private Integer currentVersion;
    /** 控制台业务版本号；currentVersion/publishedVersion 仍定位不可变执行快照。 */
    private Integer businessVersion;
    /** 平台已发布版本号。 */
    private Integer publishedVersion;

    /** 模型状态，-1 表示已逻辑删除，0 表示停用，1 表示启用。 */
    private Integer status;
    /** 创建模型的操作人。 */
    private String createBy;
    /** 模型的创建时间。 */
    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
    /** 最近更新模型的操作人。 */
    private String updateBy;
    /** 模型最近一次更新的时间。 */
    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;

    /** 详情查询时附带的输入特征和取值映射。 */
    @TableField(exist = false)
    private List<RuleModelInputField> inputFields;

    /** 详情查询时附带的预测输出和写入映射。 */
    @TableField(exist = false)
    private List<RuleModelOutputField> outputFields;
}
