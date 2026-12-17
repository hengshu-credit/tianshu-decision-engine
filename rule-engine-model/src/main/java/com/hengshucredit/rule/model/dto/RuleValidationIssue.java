package com.hengshucredit.rule.model.dto;

import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** 一条可定位的规则校验问题。用错误或警告工厂生成默认标题与处理建议，再按需补充引用主键和安全诊断。 */
@Data
@NoArgsConstructor
public class RuleValidationIssue {
    /** 严重程度，ERROR 表示错误，WARNING 表示警告。 */
    private String severity;
    /** 便于程序识别的校验问题编码。 */
    private String code;
    /** 面向业务人员的校验标题，避免页面按 code 猜测文案。 */
    private String title;
    /** 出现问题的模型或字段路径。 */
    private String path;
    /** 关联资源的业务类型，可为空。 */
    private String resourceType;
    /** 按资源类型解释的目标主键，可为空。 */
    private Long resourceId;
    /** 面向本次配置的具体问题说明。 */
    private String message;
    /** 修复后应执行的下一步，例如“重新编译并提交预检”。 */
    private String nextAction;
    /** 出现问题的规则修订主键。 */
    private Long revisionId;
    /** 用于识别关联字段或模型的引用类型。 */
    private String refType;
    /** 按允许的诊断键传递定位信息，值中须排除凭据和原始报文。 */
    private Map<String, Object> details = new LinkedHashMap<>();

    /**
     * 构造基础校验问题，暂不绑定修订或引用详情。
     *
     * @param severity 严重程度，ERROR 表示错误，WARNING 表示警告
     * @param code 便于程序识别的校验问题编码
     * @param path 出现问题的模型或字段路径
     * @param resourceType 关联资源的业务类型，可为空
     * @param resourceId 按资源类型解释的目标主键，可为空
     * @param message 面向本次配置的具体问题说明
     */
    public RuleValidationIssue(String severity, String code, String path, String resourceType,
                               Long resourceId, String message) {
        this(severity, code, path, resourceType, resourceId, message,
                null, null, Collections.emptyMap());
    }

    /**
     * 构造带修订和引用定位信息的校验问题，逐个校验详情键并复制映射。
     *
     * @param severity 严重程度，ERROR 表示错误，WARNING 表示警告
     * @param code 便于程序识别的校验问题编码
     * @param path 出现问题的模型或字段路径
     * @param resourceType 关联资源的业务类型，可为空
     * @param resourceId 按资源类型解释的目标主键，可为空
     * @param message 面向本次配置的具体问题说明
     * @param revisionId 出现问题的规则修订主键
     * @param refType 用于识别关联字段或模型的引用类型
     * @param details 按允许的诊断键传递定位信息，值中须排除凭据和原始报文
     * @throws IllegalArgumentException 诊断详情键为空、包含敏感名称或不在允许范围内
     */
    public RuleValidationIssue(String severity, String code, String path, String resourceType,
                               Long resourceId, String message, Long revisionId, String refType,
                               Map<String, Object> details) {
        this.severity = severity;
        this.code = code;
        this.path = path;
        this.resourceType = resourceType;
        this.resourceId = resourceId;
        this.message = message;
        this.revisionId = revisionId;
        this.refType = refType;
        setDetails(details);
    }

    /**
     * 为指定配置路径生成阻断错误，按问题编码设置默认标题与修复建议。
     *
     * @param code 便于程序识别的校验问题编码
     * @param path 出现问题的模型或字段路径
     * @param message 面向本次配置的具体问题说明
     * @return 尚未绑定资源的错误对象
     */
    public static RuleValidationIssue error(String code, String path, String message) {
        return new RuleValidationIssue("ERROR", code, path, null, null, message)
                .withTitle(defaultTitle(code)).withNextAction(defaultNextAction(code));
    }

    /**
     * 对具体资源生成阻断错误，并补充默认标题与处理建议。
     *
     * @param code 便于程序识别的校验问题编码
     * @param path 出现问题的模型或字段路径
     * @param resourceType 关联资源的业务类型，可为空
     * @param resourceId 按资源类型解释的目标主键，可为空
     * @param message 面向本次配置的具体问题说明
     * @return 包含资源定位信息的错误对象
     */
    public static RuleValidationIssue error(String code, String path, String resourceType,
                                            Long resourceId, String message) {
        return new RuleValidationIssue("ERROR", code, path, resourceType, resourceId, message)
                .withTitle(defaultTitle(code)).withNextAction(defaultNextAction(code));
    }

    /**
     * 为指定配置路径创建提示，并按编码填入默认标题与处理建议。
     *
     * @param code 便于程序识别的校验问题编码
     * @param path 出现问题的模型或字段路径
     * @param message 面向本次配置的具体问题说明
     * @return 严重程度为 WARNING 的问题对象
     */
    public static RuleValidationIssue warning(String code, String path, String message) {
        return new RuleValidationIssue("WARNING", code, path, null, null, message)
                .withTitle(defaultTitle(code)).withNextAction(defaultNextAction(code));
    }

    /**
     * 替换面向业务人员的问题标题，保留原问题编码。
     *
     * @param title 供列表或弹窗显示的简短标题
     * @return 当前问题对象，便于继续补充定位信息
     */
    public RuleValidationIssue withTitle(String title) {
        this.title = title;
        return this;
    }

    /**
     * 补充修复问题后应执行的下一步操作。
     *
     * @param nextAction 针对当前问题的操作建议
     * @return 更新后的当前问题对象
     */
    public RuleValidationIssue withNextAction(String nextAction) {
        this.nextAction = nextAction;
        return this;
    }

    /**
     * 将编译、字段兼容或依赖问题转换为统一标题。
     *
     * @param code 校验问题编码，可为空
     * @return 对应的业务标题，未知编码使用通用配置问题标题
     */
    private static String defaultTitle(String code) {
        if (code == null || code.isBlank()) return "配置校验问题";
        return switch (code) {
            case "COMPILE_FAILED" -> "编译未通过";
            case "BREAKING_SCHEMA_CHANGE" -> "存在破坏性字段变更";
            case "REFERENCE_MISSING", "MISSING_REFERENCE" -> "存在失效引用";
            case "DEPENDENCY_CHANGED" -> "依赖版本发生变化";
            default -> "配置校验问题";
        };
    }

    /**
     * 根据问题编码区分重新编译、修复引用和常规配置检查。
     *
     * @param code 校验问题编码，可为空
     * @return 处理当前问题的默认操作建议
     */
    private static String defaultNextAction(String code) {
        if (code != null && code.contains("COMPILE")) return "修复配置后重新编译，再执行发布前校验";
        if (code != null && (code.contains("REFERENCE") || code.contains("DEPENDENCY"))) return "按引用位置修复依赖，再执行发布前校验";
        return "按问题位置修复配置，再执行发布前校验";
    }

    /**
     * 将问题定位到具体的规则修订。
     *
     * @param revisionId 出现问题的规则修订主键
     * @return 已补充修订信息的当前对象
     */
    public RuleValidationIssue withRevisionId(Long revisionId) {
        this.revisionId = revisionId;
        return this;
    }

    /**
     * 按类型和目标主键补充引用位置，同时替换已有资源主键。
     *
     * @param refType 引用资源的类型
     * @param referenceId 引用目标主键，写入当前问题的 resourceId
     * @return 已关联引用目标的当前问题
     */
    public RuleValidationIssue withReference(String refType, Long referenceId) {
        this.refType = refType;
        this.resourceId = referenceId;
        return this;
    }

    /**
     * 接收主键在前的调用顺序，委托给按类型绑定引用的重载。
     *
     * @param referenceId 引用目标主键，写入当前问题的 resourceId
     * @param refType 引用资源的类型
     * @return 已更新引用类型和资源主键的当前问题
     */
    public RuleValidationIssue withReference(Long referenceId, String refType) {
        return withReference(refType, referenceId);
    }

    /**
     * 校验键名后向当前详情添加一项，已有同名值会被替换。值的脱敏由调用方完成。
     *
     * @param key 符合白名单的诊断键
     * @param value 可向用户展示的定位信息，避免携带原始输入或敏感值
     * @return 已补充详情的当前问题
     * @throws IllegalArgumentException 键名为空、含敏感名称或不在允许范围内
     */
    public RuleValidationIssue withSafeDetail(String key, Object value) {
        requireSafeDetailKey(key);
        if (details == null) {
            details = new LinkedHashMap<>();
        }
        details.put(key, value);
        return this;
    }

    /**
     * 以只读方式访问校验详情，新增或替换内容须经过键名检查。
     *
     * @return 只读映射视图，尚无内容时返回空映射
     */
    public Map<String, Object> getDetails() {
        if (details == null || details.isEmpty()) {
            return Collections.emptyMap();
        }
        return Collections.unmodifiableMap(details);
    }

    /**
     * 校验全部键后整体替换详情，按传入顺序浅复制，校验失败时保留原映射。
     *
     * @param details 新的定位信息，传入 null 表示清空，值由调用方脱敏
     * @throws IllegalArgumentException 任一详情键未通过校验
     */
    public void setDetails(Map<String, Object> details) {
        LinkedHashMap<String, Object> safeDetails = new LinkedHashMap<>();
        if (details != null) {
            for (Map.Entry<String, Object> entry : details.entrySet()) {
                requireSafeDetailKey(entry.getKey());
                safeDetails.put(entry.getKey(), entry.getValue());
            }
        }
        this.details = safeDetails;
    }

    /**
     * 统一大小写并忽略下划线和短横线后检查诊断键，排除敏感名称并限制为可定位的元数据。
     *
     * @param key 待写入的原始键名，校验不会修改实际存储键
     * @throws IllegalArgumentException 键名为空、包含敏感字样或不满足允许的名称规则
     */
    private static void requireSafeDetailKey(String key) {
        if (key == null || key.trim().isEmpty()) {
            throw new IllegalArgumentException("诊断详情键不能为空");
        }
        String normalized = key.replace("_", "").replace("-", "")
                .toLowerCase(Locale.ROOT);
        if (normalized.contains("token") || normalized.contains("secret")
                || normalized.contains("password") || normalized.contains("rawbody")) {
            throw new IllegalArgumentException("诊断详情禁止包含敏感信息");
        }
        if (!(normalized.endsWith("id") || normalized.endsWith("type")
                || normalized.endsWith("path") || normalized.contains("revision")
                || normalized.contains("digest") || normalized.contains("summary"))) {
            throw new IllegalArgumentException("诊断详情键不在安全白名单中");
        }
    }
}
