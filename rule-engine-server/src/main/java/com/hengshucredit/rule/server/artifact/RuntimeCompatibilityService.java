package com.hengshucredit.rule.server.artifact;

import com.hengshucredit.rule.server.service.ModelFileStore;

import com.hengshucredit.rule.server.service.onnx.OnnxRuntimeSessionManager;
import com.hengshucredit.rule.server.model.ModelArtifactValidator;
import com.hengshucredit.rule.server.model.ModelValidationReport;
import jakarta.annotation.Resource;
import org.springframework.context.ApplicationContext;
import org.springframework.stereotype.Service;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** 在导入或部署前对照目标运行环境核验版本、内嵌模型、外部函数与设备要求，分别汇总错误和警告。 */
@Service
public class RuntimeCompatibilityService {
    @Resource private ModelFileStore modelFiles;
    @Resource @org.springframework.context.annotation.Lazy private com.hengshucredit.rule.server.service.RuleModelService modelService;
    private static final int JAVA_MAJOR = 17;
    private static final String QL_EXPRESS_VERSION = "4.1.3";
    private static final String JPMML_VERSION = "1.7.7";
    private static final String ONNX_RUNTIME_VERSION = "1.26.0";

    @Resource
    private OnnxRuntimeSessionManager onnxRuntimeSessionManager;
    @Resource
    private ApplicationContext applicationContext;
    @Resource
    private ModelArtifactValidator modelArtifactValidator;

    /**
     * 检查 Java 及各模型引擎要求，核验 Python 绑定与节点就绪、原生函数可见性及 CUDA 能力。
     *
     * @param artifactPackage 已组装的决策制品包
     * @return 阻断错误和兼容提示组成的报告
     */
    public CompatibilityReport validate(DecisionArtifactPackage artifactPackage) {
        if (modelFiles != null) modelFiles.screenEmbeddedModels(artifactPackage);
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        Map<String, Object> metadata = artifactPackage.getMetadata();
        int requiredJava = number(metadata.get("javaMajor"), JAVA_MAJOR);
        if (requiredJava > JAVA_MAJOR) {
            errors.add("制品要求 Java " + requiredJava + "，当前运行时为 Java " + JAVA_MAJOR);
        }
        if ("4.1.0".equals(metadata.get("qlExpressVersion"))) {
            warnings.add("QLExpress 4.1.0 源码制品将在激活前由 4.1.3 重新校验与预编译");
        } else {
            requireVersion(metadata, "qlExpressVersion", QL_EXPRESS_VERSION, "QLExpress", errors);
        }
        requireVersion(metadata, "jpmmlVersion", JPMML_VERSION, "JPMML", errors);
        requireVersion(metadata, "onnxRuntimeVersion", ONNX_RUNTIME_VERSION, "ONNX Runtime", errors);

        for (DecisionArtifactPackage.Component component : artifactPackage.getComponents().values()) {
            Map<String, Object> componentMetadata = component.getMetadata();
            String resourceType = text(componentMetadata.get("resourceType"));
            var python = PythonArtifactModels.component(component);
            if (python != null) {
                try {
                    if (modelService == null) throw new IllegalArgumentException("目标环境未配置 Python Runtime");
                    if (PythonArtifactModels.isArchiveReference(component)) PythonArtifactModels.requireArchiveIdentity(component, python);
                    else if ("MODEL".equals(resourceType) && !component.digest().equals(python.getModelDigest()))
                        throw new IllegalArgumentException("Python 模型组件与已检查的文件摘要不一致");
                    modelService.verifyPythonBinding(python);
                    modelService.verifyPythonReady(python);
                } catch (RuntimeException error) { errors.add("Python 模型版本未就绪：" + error.getMessage()); }
                continue;
            }
            if ("MODEL".equals(resourceType)) {
                validateEmbeddedModel(component, errors);
            }
            if ("RUNTIME_REQUIREMENT".equals(componentMetadata.get("embeddingMode"))
                    && "FUNCTION".equals(resourceType)) {
                validateRuntimeFunction(component, errors);
            }
            Object constraints = componentMetadata.get("runtimeConstraintsJson");
            if (constraints instanceof String json && json.toUpperCase(java.util.Locale.ROOT).contains("CUDA")) {
                Map<String, Object> capabilities = onnxRuntimeSessionManager == null
                        ? Collections.emptyMap() : onnxRuntimeSessionManager.runtimeCapabilities();
                if (!Boolean.TRUE.equals(capabilities.get("cudaAvailable"))) {
                    errors.add("制品要求 ONNX CUDA Execution Provider，但目标环境不可用");
                }
            }
        }
        return new CompatibilityReport(errors, warnings);
    }

    /**
     * 在目标运行时验证模型字节与实际字段。ONNX 使用节点元数据和设备配置，校验失败时记录组件路径。
     *
     * @param component 当前处理的制品组件
     * @param errors 累计阻止制品启用的错误
     */
    private void validateEmbeddedModel(DecisionArtifactPackage.Component component,
                                       List<String> errors) {
        if (modelArtifactValidator == null) {
            errors.add("目标环境未配置模型制品校验器");
            return;
        }
        try {
            Map<String, Object> metadata = component.getMetadata();
            Map<String, Object> model = asMap(metadata.get("model"));
            String format = text(model.get("modelFormat"));
            List<String> inputs = fieldNames(metadata.get("inputFields"));
            List<String> outputs = fieldNames(metadata.get("outputFields"));
            String runtimeConfigJson = null;
            if ("ONNX".equalsIgnoreCase(format)) {
                Map<String, Object> config = parseMap(model.get("modelConfig"));
                Map<String, Object> nodeMetadata = asMap(config.get("nodeMetadata"));
                inputs = nodeNames(nodeMetadata, "inputs");
                outputs = nodeNames(nodeMetadata, "outputs");
                runtimeConfigJson = CanonicalJson.write(config);
            }
            ModelValidationReport report = modelArtifactValidator.validate(format,
                    component.getContent(), inputs, outputs, null, runtimeConfigJson);
            if (report == null || !report.isValid()) {
                errors.add("模型在目标运行时校验失败: " + component.getPath());
            }
        } catch (RuntimeException error) {
            errors.add("模型在目标运行时不兼容[" + component.getPath() + "]: "
                    + error.getMessage());
        }
    }

    /**
     * 从模型字段声明提取调用名，拒绝空白字段名。
     *
     * @param value 模型输入或输出字段定义
     * @return 按声明顺序保留的字段名称列表
     */
    private List<String> fieldNames(Object value) {
        if (!(value instanceof List<?> fields)) return Collections.emptyList();
        List<String> names = new ArrayList<>();
        for (Object field : fields) {
            String name = text(asMap(field).get("fieldName"));
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("模型字段名不能为空");
            }
            names.add(name);
        }
        return names;
    }

    /**
     * 按输入或输出区段提取 ONNX 节点原名，缺失区段或非法节点名会中止校验。
     *
     * @param metadata 模型保存的节点元数据
     * @param section inputs或outputs区段名
     * @return 声明的原生节点名列表
     */
    private List<String> nodeNames(Map<String, Object> metadata, String section) {
        Object nodesValue = metadata.get(section);
        if (!(nodesValue instanceof Map<?, ?> nodes)) {
            throw new IllegalArgumentException("ONNX 元数据缺少 " + section);
        }
        List<String> names = new ArrayList<>();
        for (Object key : nodes.keySet()) {
            if (!(key instanceof String name) || name.isBlank()) {
                throw new IllegalArgumentException("ONNX 节点名称无效");
            }
            names.add(name);
        }
        return names;
    }

    /**
     * 兼容运行配置已反序列化为对象或仍为 JSON 文本的情况。
     *
     * @param value 模型配置原值
     * @return 解析后的运行参数，空值返回空映射
     */
    private Map<String, Object> parseMap(Object value) {
        if (value instanceof Map<?, ?>) return asMap(value);
        return value == null ? Collections.emptyMap() : CanonicalJson.readMap(value.toString());
    }

    /**
     * 在读取嵌套配置前取得映射视图。
     *
     * @param value 组件中的嵌套属性
     * @return 原始映射，非对象时返回空映射
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Collections.emptyMap();
    }

    /**
     * 核验目标部署能否找到指定 Java 类或 Spring Bean 及其公开方法，失败时追加兼容性问题。
     *
     * @param component 当前处理的制品组件
     * @param errors 累计阻止制品启用的错误
     */
    private void validateRuntimeFunction(DecisionArtifactPackage.Component component,
                                         List<String> errors) {
        Map<String, Object> function = CanonicalJson.readMap(component.getContent());
        String implType = text(function.get("implType"));
        String methodName = text(function.get("implMethod"));
        try {
            if ("JAVA".equals(implType)) {
                Class<?> type = Class.forName(text(function.get("implClass")));
                if (!hasMethod(type, methodName)) {
                    errors.add("JAVA 函数方法不存在: " + type.getName() + "#" + methodName);
                }
            } else if ("BEAN".equals(implType)) {
                String beanName = text(function.get("implBeanName"));
                Object bean = applicationContext == null ? null : applicationContext.getBean(beanName);
                if (bean == null || !hasMethod(bean.getClass(), methodName)) {
                    errors.add("Spring Bean 函数不可用: " + beanName + "#" + methodName);
                }
            }
        } catch (RuntimeException | ClassNotFoundException | LinkageError e) {
            errors.add("函数运行时不兼容: " + e.getMessage());
        }
    }

    /**
     * 在运行时能力检查中按名称探测公开方法，实际执行仍需单独进行绑定和授权。
     *
     * @param type 目标类或Bean运行时类
     * @param name 所需方法名称
     * @return 是否存在同名公开方法
     */
    private boolean hasMethod(Class<?> type, String name) {
        if (type == null || name == null || name.isBlank()) return false;
        for (Method method : type.getMethods()) {
            if (name.equals(method.getName())) return true;
        }
        return false;
    }

    /**
     * 如清单声明了组件版本则要求与目标一致，差异写入错误列表。
     *
     * @param metadata 制品级运行要求
     * @param key 依赖版本字段名
     * @param current 目标运行时版本
     * @param label 诊断中显示的依赖名称
     * @param errors 累计阻止制品启用的错误
     */
    private void requireVersion(Map<String, Object> metadata, String key, String current,
                                String label, List<String> errors) {
        Object required = metadata.get(key);
        if (required != null && !current.equals(required.toString())) {
            errors.add(label + " 版本不兼容，制品要求 " + required + "，当前为 " + current);
        }
    }

    /**
     * 读取清单中的版本数值，未提供数字时采用指定值。
     *
     * @param value 清单中的版本字段
     * @param fallback 后备版本数
     * @return 整型版本数或后备值
     */
    private int number(Object value, int fallback) {
        return value instanceof Number number ? number.intValue() : fallback;
    }

    /**
     * 读取可选模型和函数属性，保留缺失语义。
     *
     * @param value 待解析的元数据字段
     * @return 属性文本，原值为空时仍为空
     */
    private String text(Object value) {
        return value == null ? null : value.toString();
    }

    /** 表示一次目标运行环境兼容性检查，将阻断错误与非阻断警告分开提供。 */
    public static final class CompatibilityReport {
        private final List<String> errors;
        private final List<String> warnings;

        /**
         * 复制诊断列表以固定本次校验结论。
         *
         * @param errors 累计阻止制品启用的错误
         * @param warnings 允许继续但需关注的提示
         */
        public CompatibilityReport(List<String> errors, List<String> warnings) {
            this.errors = List.copyOf(errors);
            this.warnings = List.copyOf(warnings);
        }

        /**
         * 无需记录额外诊断时构造通过结果。
         *
         * @return 错误和警告均为空的兼容报告
         */
        public static CompatibilityReport compatible() {
            return new CompatibilityReport(Collections.emptyList(), Collections.emptyList());
        }

        /**
         * 单个阻断原因已足以拒绝部署时构造失败报告。
         *
         * @param error 导致不兼容的具体原因
         * @return 仅含该错误的报告
         */
        public static CompatibilityReport incompatible(String error) {
            return new CompatibilityReport(Collections.singletonList(error), Collections.emptyList());
        }

        /**
         * 在持久化或激活前判断能否继续，警告本身不阻止操作。
         *
         * @return 没有阻断错误时返回真
         */
        public boolean isCompatible() {
            return errors.isEmpty();
        }

        /**
         * 供调用方定位部署前必须处理的问题。
         *
         * @return 只读的兼容性错误列表
         */
        public List<String> getErrors() {
            return errors;
        }

        /**
         * 展示可接受但需要关注的运行环境差异。
         *
         * @return 只读的兼容性警告列表
         */
        public List<String> getWarnings() {
            return warnings;
        }
    }
}
