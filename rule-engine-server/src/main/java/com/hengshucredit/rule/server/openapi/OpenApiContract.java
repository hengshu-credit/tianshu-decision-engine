package com.hengshucredit.rule.server.openapi;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 已发布开放接口的请求映射与统一响应模板。 */
public class OpenApiContract {

    private boolean enabled;
    private boolean recordTrace;
    private boolean returnTrace;
    /** 规则级用户幂等键配置；未启用时请求不做跨请求去重。 */
    private IdempotencyConfig idempotency = new IdempotencyConfig();
    private List<RequestMapping> requestMappings = new ArrayList<>();
    private List<ResponseMapping> responseMappings = new ArrayList<>();
    private Object successDataTemplate;
    private Object errorDataTemplate;
    private Map<String, String> responseHeaders = new LinkedHashMap<>();

    /**
     * 判断当前发布契约是否允许通过开放接口调用规则。
     *
     * @return 开放接口启用标记
     */
    public boolean isEnabled() {
        return enabled;
    }

    /**
     * 设置当前规则的开放调用开关。
     *
     * @param enabled 是否启用开放接口
     */
    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    /**
     * 查询执行过程中是否需要保存追踪信息。
     *
     * @return 规则的追踪记录开关
     */
    public boolean isRecordTrace() {
        return recordTrace;
    }

    /**
     * 设置开放调用的追踪记录选项。
     *
     * @param recordTrace 是否记录本次规则的追踪信息
     */
    public void setRecordTrace(boolean recordTrace) {
        this.recordTrace = recordTrace;
    }

    /**
     * 查询是否向接口调用方提供追踪内容。
     *
     * @return 返回追踪信息的开关
     */
    public boolean isReturnTrace() {
        return returnTrace;
    }

    /**
     * 控制响应中追踪内容的可见性。
     *
     * @param returnTrace 是否允许返回追踪信息
     */
    public void setReturnTrace(boolean returnTrace) {
        this.returnTrace = returnTrace;
    }

    /**
     * 读取规则级幂等键和重复请求的恢复策略。
     *
     * @return 当前幂等配置，默认未启用
     */
    public IdempotencyConfig getIdempotency() {
        return idempotency;
    }

    /**
     * 替换规则级幂等设置，传空时恢复缺省配置。
     *
     * @param idempotency 新的幂等键、保留时间和恢复方式
     */
    public void setIdempotency(IdempotencyConfig idempotency) {
        this.idempotency = idempotency == null ? new IdempotencyConfig() : idempotency;
    }

    /**
     * 规则级请求去重策略，可指定单个操作数或组合字段、保留期限及外数恢复方式。
     */
    public static class IdempotencyConfig {
        private boolean enabled;
        private Object operand;
        /** 多字段幂等配置；每个元素可直接是 Operand 或 {"operand": Operand}。 */
        private List<Object> components = new ArrayList<>();
        private int ttlSeconds = 86400;
        private String externalRecoveryMode = "ORIGINAL_ONLY";

        /**
         * 读取恢复幂等请求时的外数取值方式。
         *
         * @return 当前恢复策略，默认 ORIGINAL_ONLY
         */
        public String getExternalRecoveryMode() { return externalRecoveryMode; }
        /**
         * 校验并设置外数恢复策略。
         *
         * @param mode ORIGINAL_ONLY 或 CACHE_THEN_CALL，null 时恢复前者
         */
        public void setExternalRecoveryMode(String mode) {
            externalRecoveryMode = mode == null ? "ORIGINAL_ONLY" : requireRecoveryMode(mode);
        }
        /**
         * 检查外数恢复配置是否为允许的策略标识。
         *
         * @param mode 待核验的恢复方式
         * @return 原始合法标识，未提供时为 null
         */
        public static String requireRecoveryMode(String mode) {
            if (mode != null && !mode.equals("ORIGINAL_ONLY") && !mode.equals("CACHE_THEN_CALL"))
                throw new IllegalArgumentException("外数恢复方式必须为 ORIGINAL_ONLY 或 CACHE_THEN_CALL");
            return mode;
        }

        /**
         * 判断规则是否启用用户配置的跨请求去重。
         *
         * @return 幂等键启用标记
         */
        public boolean isEnabled() { return enabled; }
        /**
         * 设置是否为请求计算规则级幂等键。
         *
         * @param enabled 是否开启请求去重
         */
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        /**
         * 无组合项时读取用于计算幂等键的单个表达式。
         *
         * @return 单操作数定义
         */
        public Object getOperand() { return operand; }
        /**
         * 为单表达式幂等键保存操作数。
         *
         * @param operand 携带节点类型及引用信息的表达式
         */
        public void setOperand(Object operand) { this.operand = operand; }
        /**
         * 读取用于组合幂等键的有序字段或表达式。
         *
         * @return 计算幂等键时优先使用的组件列表
         */
        public List<Object> getComponents() { return components; }
        /**
         * 设置多字段幂等组合，传 null 时清空。
         *
         * @param components 按生成顺序提供的操作数或含 operand 的对象
         */
        public void setComponents(List<Object> components) {
            this.components = components == null ? new ArrayList<>() : components;
        }
        /**
         * 读取幂等记录保留时间。
         *
         * @return 保留秒数，默认 86400
         */
        public int getTtlSeconds() { return ttlSeconds; }
        /**
         * 设置幂等键的保留期限，由契约校验入口检查范围。
         *
         * @param ttlSeconds 保留秒数，应在 60 秒至七天之间
         */
        public void setTtlSeconds(int ttlSeconds) { this.ttlSeconds = ttlSeconds; }
    }

    /**
     * 读取外部请求到规则输入的绑定关系。
     *
     * @return 按配置顺序排列的请求映射
     */
    public List<RequestMapping> getRequestMappings() {
        return requestMappings;
    }

    /**
     * 替换请求字段映射，传 null 时恢复空列表。
     *
     * @param requestMappings 含来源、转换类型和目标身份的映射
     */
    public void setRequestMappings(List<RequestMapping> requestMappings) {
        this.requestMappings = requestMappings == null ? new ArrayList<RequestMapping>() : requestMappings;
    }

    /**
     * 读取规则结果向外部字段的映射。
     *
     * @return 按配置顺序排列的输出字段绑定
     */
    public List<ResponseMapping> getResponseMappings() {
        return responseMappings;
    }

    /**
     * 设置开放接口返回哪些规则字段。
     *
     * @param responseMappings 来源身份与外部字段名的有序映射，null 时清空
     */
    public void setResponseMappings(List<ResponseMapping> responseMappings) {
        this.responseMappings = responseMappings == null ? new ArrayList<ResponseMapping>() : responseMappings;
    }

    /**
     * 取得执行成功时用于生成 data 的模板。
     *
     * @return 成功响应的数据模板
     */
    public Object getSuccessDataTemplate() {
        return successDataTemplate;
    }

    /**
     * 设置成功响应中的数据结构。
     *
     * @param successDataTemplate 可嵌入占位符的对象、列表或标量
     */
    public void setSuccessDataTemplate(Object successDataTemplate) {
        this.successDataTemplate = successDataTemplate;
    }

    /**
     * 取得失败时用于生成 data 的模板。
     *
     * @return 失败响应的数据模板
     */
    public Object getErrorDataTemplate() {
        return errorDataTemplate;
    }

    /**
     * 设置错误响应中的业务数据部分。
     *
     * @param errorDataTemplate 引用错误码、消息等上下文的模板
     */
    public void setErrorDataTemplate(Object errorDataTemplate) {
        this.errorDataTemplate = errorDataTemplate;
    }

    /**
     * 取得自定义响应头的渲染配置。
     *
     * @return 响应头名称到模板文本的映射
     */
    public Map<String, String> getResponseHeaders() {
        return responseHeaders;
    }

    /**
     * 替换自定义响应头配置，传 null 时清空。
     *
     * @param responseHeaders 允许的响应头名及值模板
     */
    public void setResponseHeaders(Map<String, String> responseHeaders) {
        this.responseHeaders = responseHeaders == null ? new LinkedHashMap<String, String>() : responseHeaders;
    }

    /**
     * 描述从请求头或正文取值并写入已发布输入字段的绑定，附带必填、默认值和目标类型。
     */
    public static class RequestMapping {
        private Long targetVarId;
        private String targetRefType;
        private String sourceType;
        private String sourcePath;
        private boolean required;
        private String defaultValue;
        private String targetType;

        /**
         * 读取本项请求参数要写入的规则字段身份。
         *
         * @return 目标字段的稳定主键
         */
        public Long getTargetVarId() {
            return targetVarId;
        }

        /**
         * 与目标引用类型一起指定规则输入。
         *
         * @param targetVarId 目标资源表内的字段主键
         */
        public void setTargetVarId(Long targetVarId) {
            this.targetVarId = targetVarId;
        }

        /**
         * 决定按哪类资源解析请求映射目标。
         *
         * @return 与目标字段 ID 配对的引用类型
         */
        public String getTargetRefType() {
            return targetRefType;
        }

        /**
         * 设置目标字段的资源类型，避免同号主键混用。
         *
         * @param targetRefType 已发布输入契约声明的引用类型
         */
        public void setTargetRefType(String targetRefType) {
            this.targetRefType = targetRefType;
        }

        /**
         * 读取外部入参的取值位置类别。
         *
         * @return BODY 或 HEADER
         */
        public String getSourceType() {
            return sourceType;
        }

        /**
         * 指定参数取自请求正文或请求头。
         *
         * @param sourceType 正文使用 BODY，请求头使用 HEADER
         */
        public void setSourceType(String sourceType) {
            this.sourceType = sourceType;
        }

        /**
         * 取得请求正文或请求头内的取值位置。
         *
         * @return 受限 JSONPath 或请求头名称
         */
        public String getSourcePath() {
            return sourcePath;
        }

        /**
         * 设置对应来源类别下的取值路径。
         *
         * @param sourcePath 正文使用以美元符号开头的确定路径，请求头使用字段名
         */
        public void setSourcePath(String sourcePath) {
            this.sourcePath = sourcePath;
        }

        /**
         * 判断应用默认值后仍缺失时是否应拒绝请求。
         *
         * @return 是否为必填入参
         */
        public boolean isRequired() {
            return required;
        }

        /**
         * 为单项请求映射配置缺失校验。
         *
         * @param required 是否要求最终取得非空值
         */
        public void setRequired(boolean required) {
            this.required = required;
        }

        /**
         * 获取来源字段缺失时的后备文本。
         *
         * @return 在目标类型转换前使用的默认值
         */
        public String getDefaultValue() {
            return defaultValue;
        }

        /**
         * 配置请求字段缺失时参与映射的后备值。
         *
         * @param defaultValue 默认值文本，null 表示不补值
         */
        public void setDefaultValue(String defaultValue) {
            this.defaultValue = defaultValue;
        }

        /**
         * 读取写入规则执行参数前要转换的类型。
         *
         * @return 接口映射声明的目标数据类型
         */
        public String getTargetType() {
            return targetType;
        }

        /**
         * 指定外部字段进入脚本前的类型转换规则。
         *
         * @param targetType 契约支持的值类型，例如 NUMBER 或 BOOLEAN
         */
        public void setTargetType(String targetType) {
            this.targetType = targetType;
        }
    }

    /**
     * 将以类型和主键标识的发布输出映射为调用方可见的响应字段名。
     */
    public static class ResponseMapping {
        private Long sourceVarId;
        private String sourceRefType;
        private String targetField;

        /**
         * 获取响应映射所读取的规则输出主键。
         *
         * @return 发布时绑定的来源字段 ID
         */
        public Long getSourceVarId() {
            return sourceVarId;
        }

        /**
         * 与来源类型一起指定参与响应的规则输出字段。
         *
         * @param sourceVarId 来源资源表中的字段主键
         */
        public void setSourceVarId(Long sourceVarId) {
            this.sourceVarId = sourceVarId;
        }

        /**
         * 确定输出字段主键所指向的资源类别。
         *
         * @return 声明的输出引用类型
         */
        public String getSourceRefType() {
            return sourceRefType;
        }

        /**
         * 设置响应来源的类型，区分相同数值的变量与模型身份。
         *
         * @param sourceRefType 已发布输出契约中的字段引用类型
         */
        public void setSourceRefType(String sourceRefType) {
            this.sourceRefType = sourceRefType;
        }

        /**
         * 取得规则输出在外部响应中的名称。
         *
         * @return 调用方可见的字段名
         */
        public String getTargetField() {
            return targetField;
        }

        /**
         * 设置响应中用于展示该输出的字段名。
         *
         * @param targetField 在响应映射中唯一的外部名称
         */
        public void setTargetField(String targetField) {
            this.targetField = targetField;
        }
    }
}
