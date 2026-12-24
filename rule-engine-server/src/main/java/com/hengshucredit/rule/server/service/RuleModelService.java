package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.core.engine.ExecutionCapacityException;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.hengshucredit.rule.core.pmml.PMMLModelExecutor;
import com.hengshucredit.rule.core.function.BuiltinFunctionInvoker;
import com.hengshucredit.rule.model.entity.*;
import com.hengshucredit.rule.server.model.ModelArtifactValidator;
import com.hengshucredit.rule.server.model.ModelFileFormat;
import com.hengshucredit.rule.server.model.ModelValidationReport;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.service.python.PythonRuntimeClient;
import com.hengshucredit.rule.server.service.python.PythonInferenceTrace;
import com.hengshucredit.rule.server.service.python.PythonUploadStore;
import com.hengshucredit.rule.server.mapper.*;
import com.hengshucredit.rule.server.service.onnx.OnnxRuntimeSessionManager;
import com.hengshucredit.rule.server.service.onnx.OnnxModelExecutionService;
import com.hengshucredit.rule.server.service.onnx.OnnxRuntimeConfig;
import com.hengshucredit.rule.server.service.onnx.OnnxTaskConfig;
import com.hengshucredit.rule.server.service.onnx.OnnxTaskType;
import com.hengshucredit.rule.server.service.onnx.GenericOnnxExecutor;
import org.dmg.pmml.Model;
import org.dmg.pmml.PMML;
import org.jpmml.evaluator.*;
import org.jpmml.model.PMMLUtil;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import jakarta.annotation.Resource;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.stream.Collectors;

/**
 * 管理模型文件、输入输出契约和发布版本，为 PMML、ONNX 与受管 Python 模型提供执行入口。历史版本、审批草稿和线上推理分别绑定各自的内容与依赖。
 */
@Service
public class RuleModelService {
    @Resource private ModelFileStore modelFiles;
    @Resource private PythonRuntimeClient pythonRuntime;
    @Resource private PythonUploadStore pythonUploads;
    @Resource private com.hengshucredit.rule.server.service.python.PythonEnvironmentRegistry pythonEnvironments;
    @Resource private com.hengshucredit.rule.server.service.python.PythonModelPrivateData pythonPrivateData;
    @Resource private ModelReloadService modelReload;
    @Resource private com.hengshucredit.rule.server.security.ConsoleProjectAccess modelProjects;
    @Resource @org.springframework.context.annotation.Lazy private ResourceVersionService resourceVersions;
    @Resource @org.springframework.context.annotation.Lazy
    private ModelVersionTestService modelVersionTests;
    @Resource private ModelDraftTestService modelDraftTests;


    public static final String SCOPE_GLOBAL = "GLOBAL";
    public static final String SCOPE_PROJECT = "PROJECT";
    public static final int DEFAULT_EXECUTION_TIMEOUT_MS = 120000;
    public static final int MIN_EXECUTION_TIMEOUT_MS = 100;
    public static final int MAX_EXECUTION_TIMEOUT_MS = 1800000;
    private static final long DEFAULT_MAX_MODEL_FILE_BYTES = 256L * 1024L * 1024L;

    private final PMMLModelExecutor pmmlExecutor = new PMMLModelExecutor();

    @Resource
    private RuleModelMapper modelMapper;
    @Resource
    private RuleModelInputFieldMapper inputFieldMapper;
    @Resource
    private RuleModelOutputFieldMapper outputFieldMapper;
    @Resource
    private RuleModelVersionMapper versionMapper;
    @Resource
    private RuleModelRefMapper refMapper;
    @Resource
    private RuleProjectMapper projectMapper;
    @Resource
    private ProjectFilterService projectFilterService;
    @Resource
    private RuleVariableMapper variableMapper;
    @Resource
    private RuleDataObjectFieldMapper dataObjectFieldMapper;
    @Resource
    private ExecutionParameterBinder executionParameterBinder;
    @Resource
    private RuleFunctionService ruleFunctionService;
    @Resource
    private RuleVariableService variableService;
    @Resource
    @org.springframework.context.annotation.Lazy
    private VariableSourceResolver variableSourceResolver;
    @Resource
    private OnnxRuntimeSessionManager onnxSessionManager;
    @Resource
    private OnnxModelExecutionService onnxModelExecutionService;
    @Resource
    private ModelExecutionTimeoutExecutor modelExecutionTimeoutExecutor;
    @Resource
    private ModelArtifactValidator modelArtifactValidator;
    @Resource
    private ResourceImpactAnalysisService impactAnalysisService;
    @Value("${rule-engine.model.max-file-size-bytes:268435456}")
    private long maxModelFileBytes = DEFAULT_MAX_MODEL_FILE_BYTES;
    @Value(ModelFileFormat.PYTHON_SIZE_PROPERTY)
    private long maxPythonFileBytes = ModelFileFormat.PYTHON_MAX_BYTES;
    @Value("${rule-engine.model.max-test-params-bytes:1048576}")
    private long maxTestParamsBytes = 1024L * 1024L;
    @Value("${rule-engine.model.max-concurrent-per-model:8}")
    private int maxConcurrentPerModel = 8;
    private final ConcurrentHashMap<Long, Semaphore> modelExecutionPermits = new ConcurrentHashMap<>();

    /**
     * 创建或编辑前检查编码冲突。全局模型在全局范围内唯一，项目模型还须避免与本项目或全局模型重名。
     *
     * @param modelCode 用户填写的模型编码
     * @param scope 全局或项目范围
     * @param projectId 业务所属项目主键，空值表示全局
     * @param excludeId 检查编码冲突时排除的当前模型主键
     * @return 排除当前模型后是否仍有编码冲突
     */
    public boolean existsModelCodeConflict(String modelCode, String scope, Long projectId, Long excludeId) {
        if (modelCode == null || modelCode.trim().isEmpty()) return false;
        String trimmedCode = modelCode.trim();

        if (SCOPE_GLOBAL.equals(scope)) {
            LambdaQueryWrapper<RuleModel> wrapper = new LambdaQueryWrapper<RuleModel>()
                    .eq(RuleModel::getScope, SCOPE_GLOBAL)
                    .eq(RuleModel::getModelCode, trimmedCode);
            if (excludeId != null) wrapper.ne(RuleModel::getId, excludeId);
            Long count = modelMapper.selectCount(wrapper);
            return count != null && count > 0;
        }

        LambdaQueryWrapper<RuleModel> globalWrapper = new LambdaQueryWrapper<RuleModel>()
                .eq(RuleModel::getScope, SCOPE_GLOBAL)
                .eq(RuleModel::getModelCode, trimmedCode);
        if (excludeId != null) globalWrapper.ne(RuleModel::getId, excludeId);
        Long globalCount = modelMapper.selectCount(globalWrapper);
        if (globalCount != null && globalCount > 0) return true;

        if (projectId != null && projectId > 0) {
            LambdaQueryWrapper<RuleModel> projectWrapper = new LambdaQueryWrapper<RuleModel>()
                    .eq(RuleModel::getScope, SCOPE_PROJECT)
                    .eq(RuleModel::getProjectId, projectId)
                    .eq(RuleModel::getModelCode, trimmedCode);
            if (excludeId != null) projectWrapper.ne(RuleModel::getId, excludeId);
            Long projectCount = modelMapper.selectCount(projectWrapper);
            return projectCount != null && projectCount > 0;
        }
        return false;
    }

    /**
     * 按实际所属项目批量补充名称，并清理全局模型的项目展示字段。
     *
     * @param list 待批量补充展示信息的模型列表
     */
    private void fillProjectName(List<RuleModel> list) {
        if (list == null || list.isEmpty()) return;
        list.forEach(this::normalizeProjectOwnership);
        List<Long> projectIds = list.stream()
                .filter(m -> SCOPE_PROJECT.equals(m.getScope()))
                .filter(m -> m.getProjectId() != null && m.getProjectId() > 0)
                .map(RuleModel::getProjectId)
                .distinct()
                .collect(Collectors.toList());
        if (projectIds.isEmpty()) return;
        Map<Long, String> nameMap = projectMapper.selectByIds(projectIds).stream()
                .collect(Collectors.toMap(RuleProject::getId, RuleProject::getProjectName, (a, b) -> a));
        list.forEach(m -> {
            if (m.getProjectId() != null && m.getProjectId() > 0) {
                m.setProjectName(nameMap.get(m.getProjectId()));
            }
        });
    }

    /**
     * 批量读取出参并按模型主键归组，未配置输出的模型写入空列表。
     *
     * @param list 待批量补充展示信息的模型列表
     */
    private void fillOutputFields(List<RuleModel> list) {
        if (list == null || list.isEmpty()) return;
        List<Long> modelIds = list.stream()
                .map(RuleModel::getId)
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
        if (modelIds.isEmpty()) return;
        List<RuleModelOutputField> fields = outputFieldMapper.selectList(
                new LambdaQueryWrapper<RuleModelOutputField>()
                        .in(RuleModelOutputField::getModelId, modelIds)
                        .orderByAsc(RuleModelOutputField::getSortOrder)
                        .orderByAsc(RuleModelOutputField::getId));
        Map<Long, List<RuleModelOutputField>> byModel = fields.stream()
                .collect(Collectors.groupingBy(RuleModelOutputField::getModelId, LinkedHashMap::new, Collectors.toList()));
        list.forEach(model -> model.setOutputFields(byModel.getOrDefault(model.getId(), Collections.emptyList())));
    }

    /**
     * 按模型主键批量加载可用入参，供设计器展示绑定关系。
     *
     * @param list 待批量补充展示信息的模型列表
     */
    private void fillInputFields(List<RuleModel> list) {
        if (list == null || list.isEmpty()) return;
        List<Long> modelIds = list.stream()
                .map(RuleModel::getId)
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
        if (modelIds.isEmpty()) return;
        List<RuleModelInputField> fields = inputFieldMapper.selectList(
                new LambdaQueryWrapper<RuleModelInputField>()
                        .in(RuleModelInputField::getModelId, modelIds)
                        .and(w -> w.isNull(RuleModelInputField::getStatus).or().eq(RuleModelInputField::getStatus, 1))
                        .orderByAsc(RuleModelInputField::getSortOrder)
                        .orderByAsc(RuleModelInputField::getId));
        Map<Long, List<RuleModelInputField>> byModel = fields.stream()
                .collect(Collectors.groupingBy(RuleModelInputField::getModelId, LinkedHashMap::new, Collectors.toList()));
        list.forEach(model -> model.setInputFields(byModel.getOrDefault(model.getId(), Collections.emptyList())));
    }

    /**
     * 根据真实项目主键补充项目编码和名称，全局模型清除项目归属。
     *
     * @param model 本次处理的模型及其配置
     */
    private void fillProjectCode(RuleModel model) {
        normalizeProjectOwnership(model);
        if (model == null || model.getProjectId() == null || model.getProjectId() <= 0) return;
        RuleProject project = projectMapper.selectById(model.getProjectId());
        if (project != null) {
            model.setProjectCode(project.getProjectCode());
            model.setProjectName(project.getProjectName());
        }
    }

    /**
     * 使用默认执行时限上传并解析模型，启动时不自动预加载。
     *
     * @param file 待校验的模型上传文件
     * @param projectId 业务所属项目主键，空值表示全局
     * @param scope 全局或项目范围
     * @param modelCode 用户填写的模型编码
     * @param modelName 模型展示名称
     * @param modelType 模型的业务分类
     * @param description 模型用途说明
     * @param changeLog 本次版本的变更说明
     * @param testParams 可选的测试输入及预期JSON
     * @return 首版模型信息及其解析字段
     */
    public RuleModel uploadAndParse(MultipartFile file, Long projectId, String scope,
            String modelCode, String modelName, String modelType, String description,
            String changeLog, String testParams) {
        return uploadAndParse(file, projectId, scope, modelCode, modelName, modelType, description,
                changeLog, testParams, null, null, 0, DEFAULT_EXECUTION_TIMEOUT_MS);
    }

    /**
     * 上传时允许明确指定 ONNX 任务与设备参数，沿用默认执行时限。
     *
     * @param file 待校验的模型上传文件
     * @param projectId 业务所属项目主键，空值表示全局
     * @param scope 全局或项目范围
     * @param modelCode 用户填写的模型编码
     * @param modelName 模型展示名称
     * @param modelType 模型的业务分类
     * @param description 模型用途说明
     * @param changeLog 本次版本的变更说明
     * @param testParams 可选的测试输入及预期JSON
     * @param onnxTaskType ONNX任务类型标识
     * @param onnxConfig ONNX任务及设备选项JSON
     * @return 完成字段解析和持久化的模型摘要
     */
    public RuleModel uploadAndParse(MultipartFile file, Long projectId, String scope,
            String modelCode, String modelName, String modelType, String description,
            String changeLog, String testParams, String onnxTaskType, String onnxConfig) {
        return uploadAndParse(file, projectId, scope, modelCode, modelName, modelType, description,
                changeLog, testParams, onnxTaskType, onnxConfig, 0, DEFAULT_EXECUTION_TIMEOUT_MS);
    }

    /**
     * 校验模型并保存主记录、字段和初始版本快照。Python 模型必须通过代码治理流程上传与审批。
     *
     * @param file 待校验的模型上传文件
     * @param projectId 业务所属项目主键，空值表示全局
     * @param scope 全局或项目范围
     * @param modelCode 用户填写的模型编码
     * @param modelName 模型展示名称
     * @param modelType 模型的业务分类
     * @param description 模型用途说明
     * @param changeLog 本次版本的变更说明
     * @param testParams 可选的测试输入及预期JSON
     * @param onnxTaskType ONNX任务类型标识
     * @param onnxConfig ONNX任务及设备选项JSON
     * @param preloadOnStartup 是否在服务启动时预加载，1开启，0关闭
     * @param executionTimeoutMs 模型单次执行时限，单位毫秒
     * @return 含字段且已移除原件内容的模型
     */
    public RuleModel uploadAndParse(MultipartFile file, Long projectId, String scope,
            String modelCode, String modelName, String modelType, String description,
            String changeLog, String testParams, String onnxTaskType, String onnxConfig,
            Integer preloadOnStartup, Integer executionTimeoutMs) {
        RuleModel model = buildUploadSnapshot(file, projectId, scope,
                modelCode, modelName, modelType, description,
                testParams, onnxTaskType, onnxConfig,
                preloadOnStartup, executionTimeoutMs);
        if (ModelFileFormat.PYTHON.equals(model.getModelFormat()))
            throw new IllegalArgumentException("Python 模型必须通过治理上传、检查和审批");
        modelMapper.insert(model);
        persistModelFields(model.getId(), model.getInputFields(),
                model.getOutputFields());
        ModelValidationReport report = com.alibaba.fastjson.JSON.parseObject(
                model.getValidationReportJson(),
                ModelValidationReport.class);
        saveVersionSnapshot(model, 1, changeLog, null,
                report == null ? null : report.getSampleStatus());
        model.setModelContent(null);
        return model;
    }

    /**
     * 校验并解析上传文件，生成可送审的完整模型快照，不写入模型业务表。
     *
     * @param file 待校验的模型上传文件
     * @param projectId 业务所属项目主键，空值表示全局
     * @param scope 全局或项目范围
     * @param modelCode 用户填写的模型编码
     * @param modelName 模型展示名称
     * @param modelType 模型的业务分类
     * @param description 模型用途说明
     * @param testParams 可选的测试输入及预期JSON
     * @param onnxTaskType ONNX任务类型标识
     * @param onnxConfig ONNX任务及设备选项JSON
     * @param preloadOnStartup 是否在服务启动时预加载，1开启，0关闭
     * @param executionTimeoutMs 模型单次执行时限，单位毫秒
     * @return 包含文件引用、字段和验证报告的候选模型
     */
    public RuleModel buildUploadSnapshot(
            MultipartFile file, Long projectId, String scope,
            String modelCode, String modelName, String modelType,
            String description, String testParams, String onnxTaskType,
            String onnxConfig, Integer preloadOnStartup,
            Integer executionTimeoutMs) {
        return buildUploadSnapshot(file, projectId, scope, modelCode, modelName, modelType, description,
                testParams, onnxTaskType, onnxConfig, preloadOnStartup, executionTimeoutMs, null);
    }

    /**
     * 核查所属范围和上传权限，扫描并保存原件。PMML 和 ONNX 直接解析，Python 在取得可信模型主键后再预热。
     *
     * @param file 待校验的模型上传文件
     * @param projectId 业务所属项目主键，空值表示全局
     * @param scope 全局或项目范围
     * @param modelCode 用户填写的模型编码
     * @param modelName 模型展示名称
     * @param modelType 模型的业务分类
     * @param description 模型用途说明
     * @param testParams 可选的测试输入及预期JSON
     * @param onnxTaskType ONNX任务类型标识
     * @param onnxConfig ONNX任务及设备选项JSON
     * @param preloadOnStartup 是否在服务启动时预加载，1开启，0关闭
     * @param executionTimeoutMs 模型单次执行时限，单位毫秒
     * @param pythonConfig Python入口与冻结环境等控制配置JSON
     * @return 可交给治理流程的首版完整模型配置
     */
    public RuleModel buildUploadSnapshot(
            MultipartFile file, Long projectId, String scope, String modelCode, String modelName, String modelType,
            String description, String testParams, String onnxTaskType, String onnxConfig,
            Integer preloadOnStartup, Integer executionTimeoutMs, String pythonConfig) {
        try {
            String normalizedScope = validateModelIdentity(
                    modelCode, modelName, scope, projectId, null);
            if (modelProjects != null) {
                Long owner = SCOPE_GLOBAL.equals(normalizedScope) ? Long.valueOf(0) : projectId;
                modelProjects.requirePermission("model:upload", owner);
                modelProjects.requirePermission("model:create", owner);
            }
            validateModelFileSize(file);
            boolean python = ModelFileFormat.PYTHON.equals(detectFormat(file.getOriginalFilename()));
            Long owner = SCOPE_GLOBAL.equals(normalizedScope) ? Long.valueOf(0) : projectId;
            long limit = maxModelFileBytes > 0 ? maxModelFileBytes : DEFAULT_MAX_MODEL_FILE_BYTES;
            ValidatedModelFile parsed;
            String modelContent;
            long fileSize;
            if (python) {
                requirePythonManagement();
                requiredPythonRuntime();
                var staged = pythonUploads.accept(file, maxPythonFileBytes);
                parsed = pendingPythonFile(pythonConfig, staged.digest(), testParams);
                modelContent = modelFiles.acceptPython(owner, file.getOriginalFilename(), staged);
                fileSize = staged.size();
            } else {
                byte[] bytes = com.hengshucredit.rule.server.upload.UploadSecurity.read(file, limit);
                modelContent = modelFiles.accept(owner, file.getOriginalFilename(), bytes);
                parsed = validateModelFile(bytes, file.getOriginalFilename(), modelType, testParams, onnxTaskType, onnxConfig);
                fileSize = bytes.length;
            }
            String modelFormat = parsed.modelFormat;
            Map<String, Object> modelConfig = parsed.modelConfig;
            List<RuleModelInputField> inputFields = parsed.inputFields;
            List<RuleModelOutputField> outputFields = parsed.outputFields;
            ModelValidationReport validationReport = parsed.validationReport;
            modelType = parsed.modelType;

            String projectCode = null;
            String projectName = null;
            if (projectId != null && projectId > 0) {
                RuleProject project = projectMapper.selectById(projectId);
                if (project != null) {
                    projectCode = project.getProjectCode();
                    projectName = project.getProjectName();
                }
            }

            RuleModel model = new RuleModel();
            model.setProjectId(SCOPE_GLOBAL.equals(normalizedScope) ? null : projectId);
            model.setProjectCode(projectCode);
            model.setProjectName(projectName);
            model.setScope(normalizedScope);
            model.setModelCode(modelCode);
            model.setModelName(modelName);
            model.setModelType(modelType != null ? modelType : "ML");
            model.setModelFormat(modelFormat);
            model.setDescription(description);
            model.setModelContent(modelContent);
            model.setModelFileName(file.getOriginalFilename());
            model.setModelFileSize(fileSize);
            model.setModelDigest(validationReport.getModelDigest());
            model.setInputSchemaJson(com.alibaba.fastjson.JSON.toJSONString(validationReport.getInputSchema()));
            model.setOutputSchemaJson(com.alibaba.fastjson.JSON.toJSONString(validationReport.getOutputSchema()));
            model.setValidationReportJson(com.alibaba.fastjson.JSON.toJSONString(validationReport));
            model.setRuntimeConstraintsJson(com.alibaba.fastjson.JSON.toJSONString(
                    validationReport.getRuntimeConstraints()));
            if (!modelConfig.isEmpty()) {
                model.setModelConfig(python ? CanonicalJson.write(modelConfig) : JSON.toJSONString(modelConfig));
            }
            model.setPreloadOnStartup(normalizedPreload(preloadOnStartup));
            model.setExecutionTimeoutMs(normalizedExecutionTimeout(executionTimeoutMs));
            model.setInputFieldCount(inputFields != null ? inputFields.size() : 0);
            model.setOutputFieldCount(outputFields != null ? outputFields.size() : 0);
            model.setCurrentVersion(1);
            model.setStatus(python ? 0 : 1);
            model.setInputFields(inputFields);
            model.setOutputFields(outputFields);
            return model;
        } catch (IOException e) {
            throw new RuntimeException("读取模型文件失败: " + e.getMessage(), e);
        }
    }

    /**
     * 首次写入前以文本暂存高精度控件并标记待验证状态，避免模型主键尚未分配时过早签名。
     *
     * @param controls 原始控件JSON
     * @param digest 已扫描模型包的文件摘要
     * @param sample 可选的测试输入JSON
     * @return 尚未生成运行时字段契约的 Python 上传结果
     */
    private ValidatedModelFile pendingPythonFile(String controls, String digest, String sample) {
        JSONObject source = PythonModelContract.controls(controls == null ? null : JSON.parseObject(controls));
        // MySQL JSON 对浮点数可重新舍入。首次写入工作区尚无模型 ID，按字符串暂存精确配置，
        // 拿到 ID 后立即预热、加密并替换，在同一治理事务中完成。
        JSONObject config = new JSONObject(true);
        config.put("pendingControlsJson", CanonicalJson.write(source));
        if (sample != null && !sample.isBlank()) {
            validateSavedTestParams(sample);
            config.put("testParams", sample);
            config.put("testParamsSource", "UPLOAD_SAMPLE");
        }
        var report = new ModelValidationReport();
        report.setModelFormat(ModelFileFormat.PYTHON);
        report.setModelDigest(digest);
        report.setSampleStatus("PENDING");
        return new ValidatedModelFile(ModelFileFormat.PYTHON, PythonModelContract.MODEL_TYPE, config, List.of(), List.of(), report);
    }

    /** 对 Python 代码管理操作同时要求真实控制台账户和全局代码管理权限。 */
    public void requirePythonManagement() {
        var actor = modelProjects == null ? null : modelProjects.current();
        if (actor == null || actor.userId() == null)
            throw new com.hengshucredit.rule.server.security.ConsoleAccessDeniedException("Python 模型代码操作需要可信管理员身份");
        modelProjects.requirePermission("model:python-code", 0L);
    }

    /**
     * 管理或推理前确认受管 Python 运行时已启用。
     *
     * @return 已配置的运行时客户端，不可用时抛出异常
     */
    private PythonRuntimeClient requiredPythonRuntime() {
        if (pythonRuntime == null || !pythonRuntime.enabled()) throw new com.hengshucredit.rule.model.PlatformException(
                com.hengshucredit.rule.model.PlatformCode.SERVICE_UNAVAILABLE, "Python Runtime 未启用或不可用");
        return pythonRuntime;
    }

    /**
     * 治理流程插入停用工作区并取得可信模型主键后，核验暂存摘要、保护样例并预热。迁移场景还须匹配原契约，失败由当前事务撤回新行。
     *
     * @param modelId 模型主键
     * @param importedBindings 迁入模型的原始字段绑定，普通首次上传时可为空
     * @return 已应用冻结执行配置和字段的工作区模型
     */
    public RuleModel prepareNewPythonWorkspace(Long modelId, RuleModel importedBindings) {
        requirePythonManagement();
        RuleModel model = modelMapper.selectById(modelId);
        if (model == null || !ModelFileFormat.PYTHON.equals(model.getModelFormat())
                || !Integer.valueOf(0).equals(model.getStatus()) || model.getPublishedVersion() != null)
            throw new IllegalArgumentException("只能准备尚未发布的 Python 模型工作区");
        var original = JSON.parseObject(model.getModelConfig());
        JSONObject config = PythonModelContract.controls(original.containsKey("pendingControlsJson")
                ? JSON.parseObject(original.getString("pendingControlsJson")) : original);
        if (original.getString("testParams") != null) {
            pythonPrivateData.saveSample(model, original, original.getString("testParams"));
            model.setModelConfig(CanonicalJson.write(original));
        }
        if (!model.getModelDigest().equals(ModelFileStore.contentDigest(model.getModelContent())))
            throw new IllegalArgumentException("Python 模型文件与草稿摘要不一致");
        var prepared = requiredPythonRuntime().prepareStaged(model, model.getModelFileName(), model.getModelDigest(), config);
        String expectedContract = original.getString("pendingTransferContract");
        if (expectedContract != null) {
            if (importedBindings == null || !expectedContract.equals(prepared.getString("contractDigest"))) {
                throw new IllegalArgumentException("Python 迁移包的输入输出契约与目标环境预热结果不一致");
            }
            model.setInputFields(importedBindings.getInputFields());
            model.setOutputFields(importedBindings.getOutputFields());
        }
        PythonModelContract.apply(model, prepared);
        modelMapper.updateById(model);
        return model;
    }

    /**
     * 对已授权的治理草稿使用扫描通过的原件预热替换版本，调用方仍须按原快照摘要有条件保存。
     *
     * @param model 待替换的已授权草稿
     * @param filename 保留格式后缀的模型文件名
     * @param staged 通过上传扫描的暂存文件及其摘要
     * @param controls Python模型入口、环境与预热配置
     * @return 已更新文件引用及契约的草稿模型
     * @throws IOException 准备新的Python模型包失败
     */
    public RuleModel preparePythonReplacement(RuleModel model, String filename, PythonUploadStore.Verified staged, JSONObject controls) throws IOException {
        requirePythonManagement();
        modelProjects.requirePermission("model:replace", model.getProjectId());
        JSONObject config = PythonModelContract.controls(controls == null ? requiredPythonRuntime().managementControls(model) : controls);
        String ref = modelFiles.acceptPython(model.getProjectId(), filename, staged);
        model.setModelContent(ref);
        model.setModelFileName(filename);
        model.setModelFileSize(staged.size());
        model.setModelDigest(staged.digest());
        model.setModelFormat(ModelFileFormat.PYTHON);
        PythonModelContract.apply(model, requiredPythonRuntime().prepareStaged(model, filename, staged.digest(), config));
        return model;
    }

    /**
     * 为内存中的替换包核验格式和权限，保存新原件后用指定入口重新准备执行版本。
     *
     * @param model 本次处理的模型及其配置
     * @param filename 保留格式后缀的模型文件名
     * @param bytes 完整模型文件字节
     * @param controls Python模型入口、环境与预热配置
     * @return 绑定新模型包和契约的候选模型
     */
    public RuleModel preparePythonReplacement(RuleModel model, String filename, byte[] bytes, JSONObject controls) {
        requirePythonManagement();
        if (model == null || model.getId() == null || !ModelFileFormat.PYTHON.equals(detectFormat(filename)))
            throw new IllegalArgumentException("Python 模型替换缺少目标模型或文件格式不正确");
        modelProjects.requirePermission("model:replace", model.getProjectId());
        JSONObject config = PythonModelContract.controls(controls == null ? requiredPythonRuntime().managementControls(model) : controls);
        String reference = modelFiles.accept(model.getProjectId(), filename, bytes);
        model.setModelContent(reference);
        model.setModelFileName(filename);
        model.setModelFileSize((long) bytes.length);
        model.setModelDigest(Sha256Digests.bytes(bytes));
        model.setModelFormat(ModelFileFormat.PYTHON);
        PythonModelContract.apply(model, requiredPythonRuntime().prepare(model, filename, bytes, config));
        return model;
    }

    /**
     * 对 Python 模型要求各运行节点按精确身份就绪，其他文件格式无需检查。
     *
     * @param model 本次处理的模型及其配置
     */
    public void verifyPythonReady(RuleModel model) {
        if (model != null && ModelFileFormat.PYTHON.equals(model.getModelFormat())) requiredPythonRuntime().verifyReady(model);
    }

    /**
     * 仅切换环境，复用原件、字段绑定和私有用例，核对新环境契约后更新候选模型。预热不会切换生产版本。
     *
     * @param model 用于迁移的模型副本
     * @param targetEnvironment 已发布的目标环境版本标识
     */
    public void preparePythonEnvironmentChange(RuleModel model, String targetEnvironment) {
        requirePythonManagement();
        modelProjects.requirePermission("model:replace", model.getProjectId());
        verifyPythonBinding(model);
        var runtime = requiredPythonRuntime();
        var controls = runtime.managementControls(model);
        controls.put("environmentVersionId",targetEnvironment);
        var previous = JSON.parseObject(model.getModelConfig());
        var candidate = runtime.prepareStaged(model,model.getModelFileName(),model.getModelDigest(),
                PythonModelContract.controls(controls));
        if (!Objects.equals(previous.getString("contractDigest"),candidate.getString("contractDigest"))
                || !CanonicalJson.sameDocument(model.getInputSchemaJson(),CanonicalJson.write(candidate.get("inputSchema")))
                || !CanonicalJson.sameDocument(model.getOutputSchemaJson(),CanonicalJson.write(candidate.get("outputSchema"))))
            throw new IllegalArgumentException("目标环境改变了模型契约，请单独核对字段及绑定");
        PythonModelContract.applyRuntime(model,candidate);
        validateDraftForPublication(model);
    }

    /**
     * 导入部署时验证 Python 模型签名、项目归属、已发布历史和执行摘要，全部相符后确认节点就绪。
     *
     * @param model 制品中的Python模型
     * @param projectId 实际部署的目标项目主键
     */
    public void requireApprovedPythonArtifact(RuleModel model, Long projectId) {
        verifyPythonBinding(model);
        if (!SCOPE_GLOBAL.equals(model.getScope()) && !Objects.equals(projectId, model.getProjectId()))
            throw new IllegalArgumentException("Python 模型需要在目标项目重新准备并审批");
        RuleModelVersion version = getVersionWithContent(model.getId(), model.getCurrentVersion());
        if (version == null || !Integer.valueOf(1).equals(version.getStatus())
                || !Objects.equals(model.getModelDigest(), version.getModelDigest()) || version.getModelConfig() == null
                || !Objects.equals(JSON.parseObject(model.getModelConfig()).getString("executionDigest"),
                        JSON.parseObject(version.getModelConfig()).getString("executionDigest")))
            throw new IllegalArgumentException("导入制品中的 Python 执行版本未在目标环境完成发布审批");
        var published = ModelFileStore.checkedSnapshot(modelFiles, version.getExecutionSnapshotJson(), version.getExecutionSnapshotDigest()).get("model");
        if (!(published instanceof Map<?,?> metadata) || !model.getCurrentVersion().toString().equals(String.valueOf(metadata.get("publishedVersion"))))
            throw new IllegalArgumentException("导入制品中的 Python 模型版本尚未发布");
        verifyPythonReady(model);
    }

    /**
     * 核对 Python 模型全局或项目归属，验证包签名、执行身份与字段契约，非 Python 模型直接跳过。
     *
     * @param model 本次处理的模型及其配置
     */
    public void verifyPythonBinding(RuleModel model) {
        if (model == null || !ModelFileFormat.PYTHON.equals(model.getModelFormat())) return;
        boolean global = SCOPE_GLOBAL.equals(model.getScope()) && (model.getProjectId() == null || model.getProjectId() == 0);
        boolean project = SCOPE_PROJECT.equals(model.getScope()) && model.getProjectId() != null && model.getProjectId() > 0;
        if (!global && !project) throw new IllegalArgumentException("Python 模型的作用范围与所属项目不一致");
        requiredPythonRuntime().verifyBinding(model);
        PythonModelContract.verify(model);
    }

    /**
     * 采用完整的编码冲突检查校验模型归属和名称。
     *
     * @param modelCode 用户填写的模型编码
     * @param modelName 模型展示名称
     * @param scope 全局或项目范围
     * @param projectId 业务所属项目主键，空值表示全局
     * @param excludeId 检查编码冲突时排除的当前模型主键
     * @return 校验并规范化的作用范围
     */
    private String validateModelIdentity(String modelCode, String modelName,
                                         String scope, Long projectId, Long excludeId) {
        return validateModelIdentity(modelCode, modelName, scope, projectId, excludeId, true);
    }

    /**
     * 校验保留编码、非空名称、项目与作用范围的组合，按调用场景决定是否还需查重。
     *
     * @param modelCode 用户填写的模型编码
     * @param modelName 模型展示名称
     * @param scope 全局或项目范围
     * @param projectId 业务所属项目主键，空值表示全局
     * @param excludeId 检查编码冲突时排除的当前模型主键
     * @param checkConflict 是否执行同范围及全局编码冲突检查
     * @return 规范化的 GLOBAL 或 PROJECT 作用范围
     */
    private String validateModelIdentity(String modelCode, String modelName,
                                         String scope, Long projectId, Long excludeId,
                                         boolean checkConflict) {
        ReservedContentCode.requireAllowed(modelCode);
        if (modelCode == null || modelCode.trim().isEmpty()) {
            throw new IllegalArgumentException("模型编码不能为空");
        }
        if (modelName == null || modelName.trim().isEmpty()) {
            throw new IllegalArgumentException("模型名称不能为空");
        }
        String normalizedScope = scope == null || scope.trim().isEmpty()
                ? SCOPE_PROJECT : scope.trim().toUpperCase(Locale.ROOT);
        if (!SCOPE_PROJECT.equals(normalizedScope) && !SCOPE_GLOBAL.equals(normalizedScope)) {
            throw new IllegalArgumentException("模型作用范围仅支持 PROJECT 或 GLOBAL");
        }
        if (SCOPE_PROJECT.equals(normalizedScope) && (projectId == null || projectId <= 0)) {
            throw new IllegalArgumentException("项目级模型必须指定所属项目");
        }
        if (checkConflict && modelMapper != null && existsModelCodeConflict(modelCode, normalizedScope,
                SCOPE_PROJECT.equals(normalizedScope) ? projectId : null, excludeId)) {
            throw new IllegalArgumentException("模型编码已存在，请更换编码");
        }
        return normalizedScope;
    }

    /**
     * 上传和替换前拒绝空文件、不支持的扩展名及超过配置字节上限的原件。
     *
     * @param file 待校验的模型上传文件
     */
    private void validateModelFileSize(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("模型文件不能为空");
        }
        boolean python = ModelFileFormat.PYTHON.equals(detectFormat(file.getOriginalFilename()));
        long limit = python ? maxPythonFileBytes : (maxModelFileBytes > 0 ? maxModelFileBytes : DEFAULT_MAX_MODEL_FILE_BYTES);
        if (file.getSize() > limit) {
            throw new IllegalArgumentException("模型文件不能超过 " + (limit / 1024 / 1024) + " MB");
        }
    }

    /**
     * 根据预定义任务的逻辑输入生成字段，保留约定名称和类型并关闭默认转换。
     *
     * @param taskType 预设的ONNX任务类别
     * @return 可配置来源映射的模型入参列表
     */
    private List<RuleModelInputField> buildOnnxInputFields(OnnxTaskType taskType) {
        List<RuleModelInputField> fields = new ArrayList<>();
        for (OnnxTaskType.FieldSpec spec : taskType.getInputs()) {
            RuleModelInputField field = new RuleModelInputField();
            field.setFieldName(spec.getName());
            field.setFieldLabel(spec.getLabel());
            field.setFieldType(spec.getType());
            field.setDataType("CONTINUOUS");
            field.setTransformType("NONE");
            fields.add(field);
        }
        return fields;
    }

    /**
     * 将预设任务的对外输出转换为字段定义，供编辑目标绑定。
     *
     * @param taskType 预设的ONNX任务类别
     * @return 按任务声明顺序排列的出参列表
     */
    private List<RuleModelOutputField> buildOnnxOutputFields(OnnxTaskType taskType) {
        List<RuleModelOutputField> fields = new ArrayList<>();
        for (OnnxTaskType.FieldSpec spec : taskType.getOutputs()) {
            RuleModelOutputField field = new RuleModelOutputField();
            field.setFieldName(spec.getName());
            field.setFieldLabel(spec.getLabel());
            field.setFieldType(spec.getType());
            field.setIsProbability(0);
            fields.add(field);
        }
        return fields;
    }

    /**
     * 对 PMML 或 ONNX 原件执行格式、字段和运行校验。通用 ONNX 读取实际节点，预设任务使用逻辑字段，提供样例时校验实际输出。
     *
     * @param fileBytes 模型原始字节
     * @param fileName 上传时的原文件名
     * @param requestedModelType 上传时指定的模型业务类型
     * @param testParams 可选的测试输入及预期JSON
     * @param onnxTaskType ONNX任务类型标识
     * @param onnxConfig ONNX任务及设备选项JSON
     * @return 文件格式、解析配置、字段与验证报告的组合
     */
    private ValidatedModelFile validateModelFile(byte[] fileBytes, String fileName,
                                                  String requestedModelType, String testParams,
                                                  String onnxTaskType, String onnxConfig) {
        String modelFormat = detectFormat(fileName);
        if (ModelFileFormat.PYTHON.equals(modelFormat)) throw new IllegalArgumentException("Python 模型应由隔离运行环境完成检查");
        String modelType = requestedModelType == null || requestedModelType.isBlank()
                || PythonModelContract.MODEL_TYPE.equals(requestedModelType) ? null : requestedModelType;
        Map<String, Object> modelConfig = new LinkedHashMap<>();
        List<RuleModelInputField> inputFields;
        List<RuleModelOutputField> outputFields;

        if ("PMML".equals(modelFormat)) {
            PmmlParseResult result = parsePmml(new String(fileBytes, StandardCharsets.UTF_8));
            if (result.getModelConfig() != null) modelConfig.putAll(result.getModelConfig());
            inputFields = result.getInputFields();
            outputFields = result.getOutputFields();
            if (modelType == null || modelType.isEmpty()) modelType = result.getModelType();
        } else {
            com.alibaba.fastjson.JSONObject rawConfig;
            try {
                rawConfig = onnxConfig == null || onnxConfig.trim().isEmpty()
                        ? new com.alibaba.fastjson.JSONObject()
                        : com.alibaba.fastjson.JSON.parseObject(onnxConfig);
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("ONNX 配置不是有效 JSON", e);
            }
            rawConfig.put("onnxTaskType", onnxTaskType == null || onnxTaskType.isBlank() ? "GENERIC" : onnxTaskType);
            OnnxTaskConfig taskConfig = OnnxTaskConfig.parse(rawConfig.toJSONString());
            modelConfig.putAll(taskConfig.toJsonObject());
            Map<String, Object> metadata = onnxSessionManager.inspect(fileBytes);
            modelConfig.put("nodeMetadata", metadata);
            if (taskConfig.getTaskType() == OnnxTaskType.GENERIC) {
                inputFields = new ArrayList<>();
                for (var entry : ((Map<?, ?>) metadata.get("inputs")).entrySet()) {
                    RuleModelInputField field = new RuleModelInputField();
                    field.setFieldName((String) entry.getKey());
                    field.setFieldLabel((String) entry.getKey());
                    field.setFieldType(GenericOnnxExecutor.fieldType((Map<?, ?>) entry.getValue(), true));
                    field.setDataType("CONTINUOUS");
                    field.setTransformType("NONE");
                    inputFields.add(field);
                }
                outputFields = new ArrayList<>();
                for (var entry : ((Map<?, ?>) metadata.get("outputs")).entrySet()) {
                    RuleModelOutputField field = new RuleModelOutputField();
                    field.setFieldName((String) entry.getKey());
                    field.setFieldLabel((String) entry.getKey());
                    field.setFieldType(GenericOnnxExecutor.fieldType((Map<?, ?>) entry.getValue(), false));
                    field.setIsProbability(0);
                    outputFields.add(field);
                }
            } else {
                inputFields = buildOnnxInputFields(taskConfig.getTaskType());
                outputFields = buildOnnxOutputFields(taskConfig.getTaskType());
            }
            if (modelType == null) modelType = taskConfig.getTaskType() == OnnxTaskType.GENERIC ? "ML" : "NEURAL_NET";
        }
        if (testParams != null && !testParams.isEmpty()) {
            modelConfig.put("testParams", testParams);
            modelConfig.put("testParamsSource", "UPLOAD_SAMPLE");
        }

        validateTestParamsSize(testParams);
        Map<String, Object> sample = parseOptionalSample(testParams);
        List<String> declaredInputs = fieldNames(inputFields);
        List<String> declaredOutputs = fieldNames(outputFields);
        ModelValidationReport validationReport;
        if ("PMML".equals(modelFormat)) {
            validationReport = requiredArtifactValidator().validate(modelFormat, fileBytes,
                    declaredInputs, declaredOutputs, sample);
        } else {
            @SuppressWarnings("unchecked")
            Map<String, Object> nodeMetadata = (Map<String, Object>) modelConfig.get("nodeMetadata");
            List<String> nodeInputs = nodeNames(nodeMetadata, "inputs");
            List<String> nodeOutputs = nodeNames(nodeMetadata, "outputs");
            String runtimeConfigJson = com.alibaba.fastjson.JSON.toJSONString(modelConfig);
            validationReport = requiredArtifactValidator().validate(modelFormat, fileBytes,
                    nodeInputs, nodeOutputs, null, runtimeConfigJson);
            validationReport.setInputSchema(exactObjectSchema(declaredInputs));
            validationReport.setOutputSchema(exactObjectSchema(declaredOutputs));
            if (sample != null && !sample.isEmpty()) {
                Map<String, Object> sampleInput = sampleInput(sample);
                assertExactFieldNames("ONNX sample input", sampleInput.keySet(), declaredInputs);
                Map<String, Object> sampleResult = onnxModelExecutionService.execute(
                        fileBytes, runtimeConfigJson, sampleInput);
                assertRequiredOutputs("ONNX sample output", sampleResult, declaredOutputs);
                assertExpectedSampleOutputs(sampleExpectedOutput(sample), sampleResult, declaredOutputs);
                validationReport.setSampleStatus("PASSED");
                validationReport.getWarnings().removeIf(
                        warning -> warning.startsWith("No model sample"));
            }
        }
        return new ValidatedModelFile(modelFormat, modelType, modelConfig,
                inputFields, outputFields, validationReport);
    }

    /**
     * 按输入和输出声明顺序设置模型主键、排序和创建时间，再插入新的字段记录。
     *
     * @param modelId 模型主键
     * @param inputFields 已解析的输入字段
     * @param outputFields 已解析的输出字段
     */
    private void persistModelFields(Long modelId, List<RuleModelInputField> inputFields,
                                    List<RuleModelOutputField> outputFields) {
        if (inputFields != null) {
            for (int i = 0; i < inputFields.size(); i++) {
                RuleModelInputField inputField = inputFields.get(i);
                inputField.setId(null);
                inputField.setModelId(modelId);
                inputField.setSortOrder(i);
                inputField.setStatus(1);
                inputField.setCreateTime(LocalDateTime.now());
                inputFieldMapper.insert(inputField);
            }
        }
        if (outputFields != null) {
            for (int i = 0; i < outputFields.size(); i++) {
                RuleModelOutputField outputField = outputFields.get(i);
                outputField.setId(null);
                outputField.setModelId(modelId);
                outputField.setSortOrder(i);
                outputField.setCreateTime(LocalDateTime.now());
                outputFieldMapper.insert(outputField);
            }
        }
    }

    /**
     * 校验模型原件之前取得统一模型验证器，未配置时明确报错。
     *
     * @return 部署提供的模型制品验证器
     */
    private ModelArtifactValidator requiredArtifactValidator() {
        if (modelArtifactValidator == null) {
            throw new IllegalStateException("Model artifact validator is not configured");
        }
        return modelArtifactValidator;
    }

    /**
     * 读取上传时附带的可选样例，用于真实执行及预期输出检查。
     *
     * @param testParams 可选的测试输入及预期JSON
     * @return 样例属性映射，未提供时为空
     */
    private Map<String, Object> parseOptionalSample(String testParams) {
        if (testParams == null || testParams.isBlank()) {
            return null;
        }
        try {
            return new LinkedHashMap<>(com.alibaba.fastjson.JSON.parseObject(testParams));
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Model sample must be a valid JSON object", e);
        }
    }

    /**
     * 在保存或试运行前按 UTF-8 字节数限制模型样例大小。
     *
     * @param testParams 可选的测试输入及预期JSON
     */
    private void validateTestParamsSize(String testParams) {
        if (testParams == null) return;
        long limit = maxTestParamsBytes > 0 ? maxTestParamsBytes : 1024L * 1024L;
        if (testParams.getBytes(StandardCharsets.UTF_8).length > limit) {
            throw new IllegalArgumentException("模型测试参数不能超过 " + (limit / 1024) + " KB");
        }
    }

    /**
     * 兼容直接输入对象和同时声明输入与预期的样例，后一种形式必须明确提供输入对象。
     *
     * @param sample 完整样例对象
     * @return 可传给模型的实际输入映射
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> sampleInput(Map<String, Object> sample) {
        if (!sample.containsKey("$input") && !sample.containsKey("$expectedOutput")) return sample;
        Object input = sample.get("$input");
        if (!(input instanceof Map<?, ?>)) {
            throw new IllegalArgumentException("Model sample $input must be an object");
        }
        return (Map<String, Object>) input;
    }

    /**
     * 尝试读取样例声明的预期字段，拒绝非对象形式的预期。
     *
     * @param sample 完整样例对象
     * @return 待比对的输出映射，未配置时为空
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> sampleExpectedOutput(Map<String, Object> sample) {
        Object expected = sample.get("$expectedOutput");
        if (expected == null) return null;
        if (!(expected instanceof Map<?, ?>)) {
            throw new IllegalArgumentException("Model sample $expectedOutput must be an object");
        }
        return (Map<String, Object>) expected;
    }

    /**
     * 显式提供预期时先确认字段集合与声明完全一致，再逐字段比对实际结果。
     *
     * @param expected 样例预期输出
     * @param actual 实际推理结果
     * @param declaredOutputs 任务声明的全部输出名称
     */
    private void assertExpectedSampleOutputs(Map<String, Object> expected,
                                             Map<String, Object> actual,
                                             List<String> declaredOutputs) {
        if (expected == null) return;
        assertExactFieldNames("ONNX sample expected output", expected.keySet(), declaredOutputs);
        for (String name : declaredOutputs) {
            Object expectedValue = expected.get(name);
            Object actualValue = actual.get(name);
            if (!sampleValueEquals(expectedValue, actualValue)) {
                throw new IllegalArgumentException("ONNX sample expected output mismatch for exact field '"
                        + name + "': expected " + expectedValue + ", actual " + actualValue);
            }
        }
    }

    /**
     * 对样例中的数字按十进制数值比较，其他值按深度相等规则比较。
     *
     * @param expected 预期字段值
     * @param actual 实际字段值
     * @return 实际值是否符合预期
     */
    private boolean sampleValueEquals(Object expected, Object actual) {
        if (expected instanceof Number left && actual instanceof Number right) {
            return new java.math.BigDecimal(left.toString())
                    .compareTo(new java.math.BigDecimal(right.toString())) == 0;
        }
        return java.util.Objects.deepEquals(expected, actual);
    }

    /**
     * 读取模型入参或出参的原始名称，遇到空白及重复名称时终止校验。
     *
     * @param fields 模型输入或输出字段集合
     * @return 与字段声明顺序一致的唯一名称列表
     */
    private List<String> fieldNames(List<?> fields) {
        if (fields == null) return List.of();
        List<String> names = new ArrayList<>();
        for (Object value : fields) {
            String name = value instanceof RuleModelInputField
                    ? ((RuleModelInputField) value).getFieldName()
                    : ((RuleModelOutputField) value).getFieldName();
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("Model field name must not be blank");
            }
            names.add(name);
        }
        if (new LinkedHashSet<>(names).size() != names.size()) {
            throw new IllegalArgumentException("Model field names contain duplicates: " + names);
        }
        return names;
    }

    /**
     * 由运行时元数据中指定区段取得原生 ONNX 节点名。
     *
     * @param metadata 原始节点元数据
     * @param section 输入或输出区段名
     * @return 需要精确匹配的原节点名列表
     */
    private List<String> nodeNames(Map<String, Object> metadata, String section) {
        if (metadata == null || !(metadata.get(section) instanceof Map<?, ?> nodes)) {
            throw new IllegalArgumentException("ONNX metadata is missing " + section);
        }
        List<String> names = new ArrayList<>();
        for (Object key : nodes.keySet()) {
            if (!(key instanceof String name) || name.isBlank()) {
                throw new IllegalArgumentException("ONNX node name is invalid");
            }
            names.add(name);
        }
        return names;
    }

    /**
     * 将所有指定名称声明为必填，并关闭额外属性，供精确字段契约使用。
     *
     * @param names 模型允许的全部字段名
     * @return 顶层字段集合固定的对象 Schema
     */
    private Map<String, Object> exactObjectSchema(List<String> names) {
        Map<String, Object> properties = new LinkedHashMap<>();
        for (String name : names) properties.put(name, Map.of());
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", names);
        schema.put("additionalProperties", false);
        return schema;
    }

    /**
     * 按原名集合比较输入或预期字段，报告缺失项与多余项。
     *
     * @param label 用于区分校验对象的名称
     * @param supplied 实际提供的字段名集合
     * @param expected 契约声明的完整字段名
     */
    private void assertExactFieldNames(String label, Collection<String> supplied,
                                       List<String> expected) {
        Set<String> actual = new LinkedHashSet<>(supplied);
        Set<String> exact = new LinkedHashSet<>(expected);
        if (!actual.equals(exact)) {
            Set<String> missing = new LinkedHashSet<>(exact);
            missing.removeAll(actual);
            Set<String> unexpected = new LinkedHashSet<>(actual);
            unexpected.removeAll(exact);
            throw new IllegalArgumentException(label + " names must match exactly; missing "
                    + missing + ", unexpected " + unexpected);
        }
    }

    /**
     * 检查推理结果覆盖全部必需输出，出现缺失时列出未返回字段。
     *
     * @param label 当前校验阶段的展示名称
     * @param result 实际结果映射
     * @param expected 必须返回的字段名
     */
    private void assertRequiredOutputs(String label, Map<String, Object> result,
                                       List<String> expected) {
        if (result == null) {
            throw new IllegalArgumentException(label + " returned no result");
        }
        Set<String> missing = new LinkedHashSet<>(expected);
        missing.removeAll(result.keySet());
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException(label + " is missing exact fields: " + missing);
        }
    }

    /** 在文件解析和模型保存之间传递同一次检查确认的格式、配置、契约及报告。 */
    private static final class ValidatedModelFile {
        private final String modelFormat;
        private final String modelType;
        private final Map<String, Object> modelConfig;
        private final List<RuleModelInputField> inputFields;
        private final List<RuleModelOutputField> outputFields;
        private final ModelValidationReport validationReport;

        /**
         * 汇集文件检查结果，供上传与替换流程共用。
         *
         * @param modelFormat 模型文件格式
         * @param modelType 模型的业务分类
         * @param modelConfig 解析后的模型运行配置
         * @param inputFields 已解析的输入字段
         * @param outputFields 已解析的输出字段
         * @param validationReport 本次格式和样例核验结论
         */
        private ValidatedModelFile(String modelFormat, String modelType,
                                   Map<String, Object> modelConfig,
                                   List<RuleModelInputField> inputFields,
                                   List<RuleModelOutputField> outputFields,
                                   ModelValidationReport validationReport) {
            this.modelFormat = modelFormat;
            this.modelType = modelType;
            this.modelConfig = modelConfig;
            this.inputFields = inputFields;
            this.outputFields = outputFields;
            this.validationReport = validationReport;
        }
    }

    /**
     * 手工创建非 Python 模型并补齐初始状态。若提供模型内容则要求原始文件并交由文件存储核验。
     *
     * @param model 本次处理的模型及其配置
     * @return 持久化后带主键的模型
     */
    public RuleModel create(RuleModel model) {
        validateSupportedFormat(model);
        if (ModelFileFormat.PYTHON.equals(model.getModelFormat())) throw new IllegalArgumentException("Python 模型需要通过文件上传与审批");
        validateModelIdentity(model == null ? null : model.getModelCode(),
                model == null ? null : model.getModelName(),
                model == null ? null : model.getScope(),
                model == null ? null : model.getProjectId(), null);
        if (model.getScope() == null || model.getScope().isEmpty()) {
            model.setScope(SCOPE_PROJECT);
        }
        if (model.getCurrentVersion() == null) {
            model.setCurrentVersion(0);
        }
        if (model.getStatus() == null) {
            model.setStatus(1);
        }
        fillProjectCode(model);
        if (model.getModelContent() != null && !model.getModelContent().isBlank()) {
            if (ModelFileStore.isReference(model.getModelContent())) throw new IllegalArgumentException("创建模型需要原始文件");
            byte[] original = Base64.getDecoder().decode(model.getModelContent());
            model.setModelContent(modelFiles.accept(model.getProjectId(), model.getModelFileName(), original));
            model.setModelFileSize((long) original.length);
            model.setModelDigest(com.hengshucredit.rule.server.artifact.Sha256Digests.bytes(original));
        }
        modelMapper.insert(model);
        return model;
    }

    /**
     * 只更新名称、说明、执行参数等可编辑属性，保持文件、编码及项目等核心信息不变。
     *
     * @param model 本次处理的模型及其配置
     */
    public void update(RuleModel model) {
        RuleModel existing = modelMapper.selectOne(
                withoutModelContent().eq(RuleModel::getId, model.getId()));
        if (existing == null) {
            throw new IllegalArgumentException("模型不存在");
        }
        validateSupportedFormat(existing);
        if (model.getModelName() == null || model.getModelName().trim().isEmpty()) {
            throw new IllegalArgumentException("模型名称不能为空");
        }
        // 只更新允许变更的字段，避免覆盖文件内容等核心数据
        existing.setModelName(model.getModelName());
        existing.setDescription(model.getDescription());
        existing.setTargetCategories(model.getTargetCategories());
        existing.setModelVersion(model.getModelVersion());
        if (model.getPreloadOnStartup() != null) {
            existing.setPreloadOnStartup(normalizedPreload(model.getPreloadOnStartup()));
        }
        if (model.getExecutionTimeoutMs() != null) {
            existing.setExecutionTimeoutMs(normalizedExecutionTimeout(model.getExecutionTimeoutMs()));
        }
        if ("ONNX".equals(existing.getModelFormat())
                && model.getModelConfig() != null && !model.getModelConfig().trim().isEmpty()) {
            existing.setModelConfig(mergeOnnxRuntimeConfig(existing.getModelConfig(), model.getModelConfig()));
        }
        modelMapper.updateById(existing);
    }

    /**
     * 将校验后的 ONNX 设备参数合并到旧配置，保留任务和节点定义。
     *
     * @param existingConfig 已有模型配置
     * @param requestedConfig 提交的运行参数配置
     * @return 只替换运行参数后的 JSON 文本
     */
    private String mergeOnnxRuntimeConfig(String existingConfig, String requestedConfig) {
        try {
            com.alibaba.fastjson.JSONObject existing = existingConfig == null || existingConfig.trim().isEmpty()
                    ? new com.alibaba.fastjson.JSONObject()
                    : com.alibaba.fastjson.JSON.parseObject(existingConfig);
            com.alibaba.fastjson.JSONObject requested = com.alibaba.fastjson.JSON.parseObject(requestedConfig);
            OnnxRuntimeConfig.from(requested).applyTo(existing);
            return existing.toJSONString();
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("ONNX 运行配置不是有效 JSON", e);
        }
    }

    /**
     * 汇总部署支持的运行库、Python 可用状态、执行容量和 ONNX 实际设备，供管理页选取运行选项。
     *
     * @return 当前模型运行能力和已配置模型状态
     */
    public Map<String, Object> runtimeCapabilities() {
        Map<String, Object> result = new LinkedHashMap<>(onnxSessionManager.runtimeCapabilities());
        result.put("pythonEnabled", pythonRuntime != null && pythonRuntime.enabled());
        if (modelExecutionTimeoutExecutor != null) {
            result.put("modelExecution", modelExecutionTimeoutExecutor.snapshot());
        }
        List<Map<String, Object>> states = new ArrayList<>();
        List<RuleModel> models = modelMapper.selectList(withoutModelContent()
                .eq(RuleModel::getModelFormat, "ONNX")
                .ne(RuleModel::getStatus, -1));
        if (models != null) {
            for (RuleModel model : models) {
                if (model == null || !"ONNX".equalsIgnoreCase(model.getModelFormat())) continue;
                states.add(modelRuntimeState(model));
            }
        }
        result.put("modelRuntimeStates", states);
        return result;
    }

    /**
     * 用单个模型的文件摘要及设备参数查询实际运行状态，配置异常时记录有限长度的原因。
     *
     * @param model 本次处理的模型及其配置
     * @return 请求设备、实际设备和运行诊断
     */
    private Map<String, Object> modelRuntimeState(RuleModel model) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("modelId", model.getId());
        try {
            com.alibaba.fastjson.JSONObject configJson =
                    model.getModelConfig() == null || model.getModelConfig().trim().isEmpty()
                            ? new com.alibaba.fastjson.JSONObject()
                            : com.alibaba.fastjson.JSON.parseObject(model.getModelConfig());
            OnnxRuntimeConfig config = OnnxRuntimeConfig.from(configJson);
            result.put("configuredProvider", config.getExecutionProvider());
            result.putAll(onnxSessionManager.runtimeState(model.getModelDigest(), config));
        } catch (RuntimeException e) {
            result.put("configuredProvider", configuredProvider(model.getModelConfig()));
            result.put("effectiveProvider", null);
            result.put("state", "UNKNOWN");
            result.put("reason", safeRuntimeReason(e));
        }
        return result;
    }

    /**
     * 在尚未加载或配置缺省时识别预期运行设备。
     *
     * @param modelConfig 保存的模型配置文本
     * @return 规范化的设备标识，缺省为 CPU
     */
    private String configuredProvider(String modelConfig) {
        try {
            if (modelConfig == null || modelConfig.trim().isEmpty()) return OnnxRuntimeConfig.CPU;
            String provider = com.alibaba.fastjson.JSON.parseObject(modelConfig)
                    .getString("executionProvider");
            return provider == null || provider.trim().isEmpty()
                    ? OnnxRuntimeConfig.CPU : provider.trim().toUpperCase(Locale.ROOT);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /**
     * 将运行库异常压缩为单行诊断，最多保留五百个字符。
     *
     * @param failure 设备或模型配置异常
     * @return 可在管理端展示的失败原因
     */
    private String safeRuntimeReason(Throwable failure) {
        String reason = failure == null ? null : failure.getMessage();
        if (reason == null || reason.trim().isEmpty()) {
            reason = failure == null ? "未知错误" : failure.getClass().getSimpleName();
        }
        reason = reason.replaceAll("[\\r\\n]+", " ").trim();
        return reason.length() <= 500 ? reason : reason.substring(0, 500);
    }

    /**
     * 拒绝缺少影响分析确认令牌的直接删除，调用方须使用带令牌的重载。
     *
     * @param modelId 模型主键
     */
    public void delete(Long modelId) {
        throw new IllegalArgumentException("Impact analysis token is required before model deletion");
    }

    /**
     * 核验针对当前模型的删除影响分析后逻辑删除并清除发布版本。
     *
     * @param modelId 模型主键
     * @param impactToken 与当前模型影响分析结论匹配的确认令牌
     */
    @Transactional
    public void delete(Long modelId, String impactToken) {
        impactAnalysisService.assertCurrent(impactToken, "MODEL", modelId, "DELETE");
        RuleModel model = modelMapper.selectById(modelId);
        if (model == null) throw new IllegalArgumentException("模型不存在");
        model.setStatus(-1);
        model.setPublishedVersion(null);
        model.setUpdateTime(LocalDateTime.now());
        modelMapper.updateById(model);
    }

    /**
     * 复核依赖影响和文件权限后替换非 Python 文件，重新验证字段与样例，Python 替换须使用审批草稿。
     *
     * @param modelId 模型主键
     * @param file 待校验的模型上传文件
     * @param changeLog 本次版本的变更说明
     * @param testParams 可选的测试输入及预期JSON
     * @param onnxTaskType ONNX任务类型标识
     * @param onnxConfig ONNX任务及设备选项JSON
     * @param impactToken 与当前模型影响分析结论匹配的确认令牌
     * @return 应用新原件及解析配置后的模型
     */
    @Transactional
    public RuleModel replaceFile(Long modelId, MultipartFile file, String changeLog,
                                 String testParams, String onnxTaskType, String onnxConfig,
                                 String impactToken) {
        impactAnalysisService.assertCurrent(impactToken, "MODEL", modelId, "REPLACE");
        RuleModel model = modelMapper.selectById(modelId);
        if (model == null) throw new IllegalArgumentException("模型不存在");
        if (ModelFileFormat.PYTHON.equals(model.getModelFormat()) || file != null && ModelFileFormat.PYTHON.equals(detectFormat(file.getOriginalFilename())))
            throw new IllegalArgumentException("Python 模型只能通过治理草稿替换");
        try {
            if (modelProjects != null) {
                modelProjects.requirePermission("model:edit", model.getProjectId());
                modelProjects.requirePermission("model:replace", model.getProjectId());
            }
            validateModelFileSize(file);
            byte[] fileBytes = com.hengshucredit.rule.server.upload.UploadSecurity.read(file, maxModelFileBytes > 0 ? maxModelFileBytes : DEFAULT_MAX_MODEL_FILE_BYTES);
            String modelContent = modelFiles.accept(model.getProjectId(), file.getOriginalFilename(), fileBytes);
            ValidatedModelFile parsed = validateModelFile(fileBytes, file.getOriginalFilename(),
                    model.getModelType(), testParams, onnxTaskType, onnxConfig);
            ModelValidationReport report = parsed.validationReport;
            int newVersion = (model.getCurrentVersion() == null ? 0 : model.getCurrentVersion()) + 1;

            model.setModelType(parsed.modelType == null ? model.getModelType() : parsed.modelType);
            model.setModelFormat(parsed.modelFormat);
            model.setModelContent(modelContent);
            model.setModelFileName(file.getOriginalFilename());
            model.setModelFileSize((long) fileBytes.length);
            model.setModelDigest(report.getModelDigest());
            model.setInputSchemaJson(com.alibaba.fastjson.JSON.toJSONString(report.getInputSchema()));
            model.setOutputSchemaJson(com.alibaba.fastjson.JSON.toJSONString(report.getOutputSchema()));
            model.setValidationReportJson(com.alibaba.fastjson.JSON.toJSONString(report));
            model.setRuntimeConstraintsJson(com.alibaba.fastjson.JSON.toJSONString(
                    report.getRuntimeConstraints()));
            model.setModelConfig(com.alibaba.fastjson.JSON.toJSONString(parsed.modelConfig));
            model.setInputFieldCount(parsed.inputFields.size());
            model.setOutputFieldCount(parsed.outputFields.size());
            model.setCurrentVersion(newVersion);
            model.setStatus(1);
            model.setUpdateTime(LocalDateTime.now());
            modelMapper.updateById(model);

            inputFieldMapper.delete(new LambdaQueryWrapper<RuleModelInputField>()
                    .eq(RuleModelInputField::getModelId, modelId));
            outputFieldMapper.delete(new LambdaQueryWrapper<RuleModelOutputField>()
                    .eq(RuleModelOutputField::getModelId, modelId));
            persistModelFields(modelId, parsed.inputFields, parsed.outputFields);
            saveVersionSnapshot(model, newVersion, changeLog, null, report.getSampleStatus());
            model.setModelContent(null);
            model.setInputFields(parsed.inputFields);
            model.setOutputFields(parsed.outputFields);
            return model;
        } catch (IOException e) {
            throw new RuntimeException("读取模型文件失败: " + e.getMessage(), e);
        }
    }

    /**
     * 校验替换文件并构造完整的模型送审快照，当前生效模型保持原样。
     *
     * @param modelId 模型主键
     * @param file 待校验的模型上传文件
     * @param testParams 可选的测试输入及预期JSON
     * @param onnxTaskType ONNX任务类型标识
     * @param onnxConfig ONNX任务及设备选项JSON
     * @param impactToken 与当前模型影响分析结论匹配的确认令牌
     * @return 可提交审批的替换候选
     */
    public RuleModel buildReplacementSnapshot(
            Long modelId, MultipartFile file, String testParams,
            String onnxTaskType, String onnxConfig,
            String impactToken) {
        return buildReplacementSnapshot(modelId, file, testParams, onnxTaskType, onnxConfig, impactToken, null);
    }

    /**
     * 复核替换令牌，在模型副本上准备新文件及字段。Python 包沿用原绑定并由隔离运行时重新预热。
     *
     * @param modelId 模型主键
     * @param file 待校验的模型上传文件
     * @param testParams 可选的测试输入及预期JSON
     * @param onnxTaskType ONNX任务类型标识
     * @param onnxConfig ONNX任务及设备选项JSON
     * @param impactToken 与当前模型影响分析结论匹配的确认令牌
     * @param pythonConfig Python入口与冻结环境等控制配置JSON
     * @return 与候选原件、运行契约相符的模型快照
     */
    public RuleModel buildReplacementSnapshot(Long modelId, MultipartFile file, String testParams,
            String onnxTaskType, String onnxConfig, String impactToken, String pythonConfig) {
        impactAnalysisService.assertCurrent(
                impactToken, "MODEL", modelId, "REPLACE");
        RuleModel model = modelMapper.selectById(modelId);
        if (model == null) throw new IllegalArgumentException("模型不存在");
        try {
            if (modelProjects != null) {
                modelProjects.requirePermission("model:edit", model.getProjectId());
                modelProjects.requirePermission("model:replace", model.getProjectId());
            }
            validateModelFileSize(file);
            if (ModelFileFormat.PYTHON.equals(detectFormat(file.getOriginalFilename()))) {
                requirePythonManagement();
                var staged = pythonUploads.accept(file, maxPythonFileBytes);
                model.setInputFields(listInputFields(modelId));
                model.setOutputFields(listOutputFields(modelId));
                if (testParams != null && !testParams.isBlank()) {
                    validateSavedTestParams(testParams);
                    JSONObject config = model.getModelConfig() == null ? new JSONObject() : JSON.parseObject(model.getModelConfig());
                    pythonPrivateData.saveSample(model,config,testParams);
                    config.put("testParamsSource", "UPLOAD_SAMPLE");
                    model.setModelConfig(CanonicalJson.write(config));
                }
                return preparePythonReplacement(model, file.getOriginalFilename(), staged,
                        pythonConfig == null || pythonConfig.isBlank() ? null : JSON.parseObject(pythonConfig));
            }
            if (ModelFileFormat.PYTHON.equals(model.getModelFormat())) requirePythonManagement();
            byte[] fileBytes = com.hengshucredit.rule.server.upload.UploadSecurity.read(file, maxModelFileBytes > 0 ? maxModelFileBytes : DEFAULT_MAX_MODEL_FILE_BYTES);
            String modelContent = modelFiles.accept(model.getProjectId(), file.getOriginalFilename(), fileBytes);
            ValidatedModelFile parsed = validateModelFile(
                    fileBytes, file.getOriginalFilename(),
                    model.getModelType(), testParams,
                    onnxTaskType, onnxConfig);
            ModelValidationReport report = parsed.validationReport;
            model.setModelType(parsed.modelType == null
                    ? model.getModelType() : parsed.modelType);
            model.setModelFormat(parsed.modelFormat);
            model.setModelContent(modelContent);
            model.setModelFileName(file.getOriginalFilename());
            model.setModelFileSize((long) fileBytes.length);
            model.setModelDigest(report.getModelDigest());
            model.setInputSchemaJson(
                    com.alibaba.fastjson.JSON.toJSONString(
                            report.getInputSchema()));
            model.setOutputSchemaJson(
                    com.alibaba.fastjson.JSON.toJSONString(
                            report.getOutputSchema()));
            model.setValidationReportJson(
                    com.alibaba.fastjson.JSON.toJSONString(report));
            model.setRuntimeConstraintsJson(
                    com.alibaba.fastjson.JSON.toJSONString(
                            report.getRuntimeConstraints()));
            model.setModelConfig(
                    com.alibaba.fastjson.JSON.toJSONString(
                            parsed.modelConfig));
            model.setInputFieldCount(parsed.inputFields.size());
            model.setOutputFieldCount(parsed.outputFields.size());
            model.setCurrentVersion((model.getCurrentVersion() == null
                    ? 0 : model.getCurrentVersion()) + 1);
            model.setInputFields(parsed.inputFields);
            model.setOutputFields(parsed.outputFields);
            return model;
        } catch (IOException e) {
            throw new RuntimeException(
                    "读取模型文件失败: " + e.getMessage(), e);
        }
    }

    /**
     * 发布当前模型配置，分配新的业务版本并生成独立的执行快照。
     *
     * @param modelId 模型主键
     * @param changeLog 本次版本的变更说明
     * @param publishBy 发布操作者
     */
    @Transactional
    public void publish(Long modelId, String changeLog, String publishBy) {
        publishWithBusinessVersion(modelId, changeLog, publishBy, null, true);
    }

    /** 生成供固定引用的执行快照，治理事务恢复原投影后不广播生产热加载。 */
    @Transactional
    public void publishIndependent(Long modelId, String changeLog, String actor) {
        publishWithBusinessVersion(modelId, changeLog, actor, null, false);
    }

    /**
     * 核验指定业务版本已有可执行内容，保留业务版本号并发布新的内部快照。
     *
     * @param modelId 模型主键
     * @param businessVersion 页面展示的业务版本号
     * @param changeLog 本次版本的变更说明
     * @param actor 记录本次变更的操作者
     */
    @Transactional
    public void publishReusingVersion(Long modelId, Integer businessVersion, String changeLog, String actor) {
        publishReusingVersion(modelId, businessVersion, changeLog, actor, true);
    }

    /** 只有覆盖生产指向的版本才广播热加载。 */
    @Transactional
    public void publishReusingVersion(Long modelId, Integer businessVersion, String changeLog, String actor, boolean updateLatest) {
        RuleModelVersion anchor = listVersions(modelId).stream()
                .filter(version -> java.util.Objects.equals(version.getDisplayVersion(), businessVersion)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("目标模型业务版本不存在"));
        RuleModelVersion source = getVersionWithContent(modelId, anchor.getVersion());
        // 先验证历史执行包的归属与摘要；修改后的内容另存不可变快照。
        modelVersionTests.executableModel(source);
        publishWithBusinessVersion(modelId, changeLog, actor, businessVersion, updateLatest);
    }

    /**
     * 核验发布字段和 Python 环境，将原件迁至目标归属，更新发布指针并为提交后的模型加载登记版本。
     *
     * @param modelId 模型主键
     * @param changeLog 本次版本的变更说明
     * @param publishBy 发布操作者
     * @param businessVersion 页面展示的业务版本号
     */
    private void publishWithBusinessVersion(Long modelId, String changeLog, String publishBy, Integer businessVersion, boolean updateLatest) {
        RuleModel model = modelMapper.selectById(modelId);
        if (model == null) throw new IllegalArgumentException("模型不存在");
        validateSupportedFormat(model);
        validatePublishFields(modelId);
        if (ModelFileFormat.PYTHON.equals(model.getModelFormat())) {
            com.hengshucredit.rule.server.governance.PythonModelRollouts.requireReadyDecision(model);
            pythonEnvironments.requirePublication(model);
        }
        if (modelFiles != null) {
            String fileName = model.getModelFileName() == null ? "model." + model.getModelFormat().toLowerCase(Locale.ROOT) : model.getModelFileName();
            model.setModelContent(modelFiles.relocate(model.getProjectId(), fileName, model.getModelContent(), model.getModelDigest()));
        }

        int newVersion = nextVersionNumber(modelId);
        Integer maximum = versionMapper.maxBusinessVersion(modelId);
        model.setBusinessVersion(businessVersion == null ? (maximum == null ? 1 : Math.addExact(maximum, 1)) : businessVersion);
        model.setPublishedVersion(newVersion);
        model.setCurrentVersion(newVersion);
        model.setStatus(1);
        modelMapper.updateById(model);

        saveVersionSnapshot(model, newVersion, changeLog, publishBy,
                sampleStatus(model.getValidationReportJson()));
        if (updateLatest && modelReload != null) modelReload.afterPublication(model.getId(), newVersion);
    }

    /** 切换既有模型时核对文件、执行快照和运行环境，按实际内部版本刷新缓存。 */
    public void selectPublishedVersion(Long id, Integer businessVersion) {
        RuleModel model = modelMapper.selectById(id);
        if (model == null || model.getPublishedVersion() == null || !businessVersion.equals(model.getBusinessVersion())
                || !model.getPublishedVersion().equals(model.getCurrentVersion()))
            throw new IllegalArgumentException("模型生产版本与目标文件快照不一致");
        var source = getVersionWithContent(id, model.getPublishedVersion());
        if (!businessVersion.equals(source.getDisplayVersion())) throw new IllegalArgumentException("模型业务版本与执行快照不匹配");
        modelVersionTests.executableModel(source);
        if (ModelFileFormat.PYTHON.equals(model.getModelFormat())) {
            com.hengshucredit.rule.server.governance.PythonModelRollouts.requireReadyDecision(model);
            pythonEnvironments.requirePublication(model);
        }
        if (modelReload != null) modelReload.afterPublication(id, model.getPublishedVersion());
    }

    /**
     * 拒绝未提供影响分析确认令牌的下线请求，调用方应先核对引用影响。
     *
     * @param modelId 模型主键
     */
    public void unpublish(Long modelId) {
        throw new IllegalArgumentException("Impact analysis token is required before model offline");
    }

    /**
     * 核验本次下线的影响分析令牌后清空发布指针并停用模型，保留历史记录。
     *
     * @param modelId 模型主键
     * @param impactToken 与当前模型影响分析结论匹配的确认令牌
     */
    @Transactional
    public void unpublish(Long modelId, String impactToken) {
        impactAnalysisService.assertCurrent(impactToken, "MODEL", modelId, "OFFLINE");
        RuleModel model = modelMapper.selectById(modelId);
        if (model == null) throw new IllegalArgumentException("模型不存在");

        model.setPublishedVersion(null);
        model.setStatus(0);
        modelMapper.updateById(model);
    }

    /**
     * 按模型查询历史版本并清除大文件和执行快照正文，适合列表展示。
     *
     * @param modelId 模型主键
     * @return 不含原件正文的版本记录
     */
    public List<RuleModelVersion> listVersions(Long modelId) {
        List<RuleModelVersion> versions = versionMapper.selectList(withoutVersionContent()
                .eq(RuleModelVersion::getModelId, modelId)
                .orderByDesc(RuleModelVersion::getVersion));
        clearVersionContent(versions);
        return versions;
    }

    /**
     * 查询单个历史版本的元数据，避免携带文件和完整执行快照。
     *
     * @param modelId 模型主键
     * @param version 模型内部快照序号
     * @return 模型内部版本对应的简要记录
     */
    public RuleModelVersion getVersion(Long modelId, Integer version) {
        RuleModelVersion snapshot = versionMapper.selectOne(withoutVersionContent()
                .eq(RuleModelVersion::getModelId, modelId)
                .eq(RuleModelVersion::getVersion, version));
        if (snapshot != null) { snapshot.setModelContent(null); snapshot.setExecutionSnapshotJson(null); }
        return snapshot;
    }

    /**
     * 为试算、恢复和内容比对取得指定模型的完整版本。
     *
     * @param modelId 模型主键
     * @param version 模型内部快照序号
     * @return 含原件引用和执行快照的版本记录
     */
    private RuleModelVersion getVersionWithContent(Long modelId, Integer version) {
        return versionMapper.selectOne(new LambdaQueryWrapper<RuleModelVersion>()
                .eq(RuleModelVersion::getModelId, modelId)
                .eq(RuleModelVersion::getVersion, version));
    }

    /**
     * 在治理事务内锁定模型，按实际落库字段和新主键冻结配置，已有发布指针同步推进。
     *
     * @param modelId 模型主键
     * @param changeLog 本次版本的变更说明
     * @param actor 记录本次变更的操作者
     */
    @Transactional
    public void recordAppliedConfiguration(Long modelId, String changeLog, String actor) {
        RuleModel model = modelMapper.selectOne(new LambdaQueryWrapper<RuleModel>()
                .eq(RuleModel::getId, modelId).last("FOR UPDATE"));
        if (model == null) throw new IllegalArgumentException("模型不存在");
        int version = nextVersionNumber(modelId);
        model.setCurrentVersion(version);
        if (model.getPublishedVersion() != null) model.setPublishedVersion(version);
        saveVersionSnapshot(model, version, changeLog, actor, sampleStatus(model.getValidationReportJson()));
        if (modelMapper.updateById(model) != 1) throw new IllegalStateException("模型配置版本未确认写入");
    }

    /**
     * 依据该模型已有的最大内部序号分配新的快照序号。
     *
     * @param modelId 模型主键
     * @return 从 1 开始且不复用的历史序号
     */
    private int nextVersionNumber(Long modelId) {
        RuleModelVersion latest = versionMapper.selectOne(withoutVersionContent()
                .eq(RuleModelVersion::getModelId, modelId).orderByDesc(RuleModelVersion::getVersion).last("LIMIT 1"));
        return latest == null ? 1 : Math.addExact(latest.getVersion(), 1);
    }

    /**
     * 在界面或审批逻辑中读取模型当前保存的业务版本号。
     *
     * @param modelId 模型主键
     * @return 业务版本号，模型不存在时为空
     */
    public Integer publishedBusinessVersion(Long modelId) {
        RuleModel model = modelMapper.selectById(modelId);
        return model == null ? null : model.getBusinessVersion();
    }

    /**
     * 取得所选历史版本的试算配置及字段，模型已删除时禁止继续执行。
     *
     * @param modelId 模型主键
     * @param version 模型内部快照序号
     * @return 指定快照的试算上下文
     */
    public Map<String, Object> versionTestContext(Long modelId, Integer version) {
        Map<String, Object> context = modelVersionTests.context(requireTestVersion(modelId, version));
        RuleModel current = modelMapper.selectOne(withoutModelContent().eq(RuleModel::getId, modelId));
        if (current == null || Integer.valueOf(-1).equals(current.getStatus())) throw new IllegalArgumentException("模型已删除，不能执行其历史版本");
        context.put("currentVersion", current.getCurrentVersion());
        return context;
    }

    /**
     * 在指定历史模型的冻结输入、函数和文件上下文中试算。
     *
     * @param modelId 模型主键
     * @param version 模型内部快照序号
     * @param params 本次调用的模型输入及可用上下文
     * @return 该历史版本的执行结果
     */
    public Map<String, Object> executeVersion(Long modelId, Integer version, Map<String, Object> params) {
        return modelVersionTests.execute(requireTestVersion(modelId, version), params);
    }

    /**
     * 为读取版本文件和控件还原指定历史的可执行模型。
     *
     * @param modelId 模型主键
     * @param version 模型内部快照序号
     * @return 按所选版本快照构造的模型实体
     */
    public RuleModel executableVersion(Long modelId, Integer version) {
        return modelVersionTests.executableModel(requireTestVersion(modelId, version));
    }

    /**
     * 核对操作者与待审草稿归属，Python 草稿额外要求代码管理权限。
     *
     * @param modelId 模型主键
     * @param draftId 模型审批草稿主键
     * @param actor 记录本次变更的操作者
     * @return 草稿试算需要的配置和校验身份
     */
    public Map<String, Object> draftTestContext(Long modelId, Long draftId, String actor) {
        var draft = modelDraftTests.load(modelId, draftId, actor);
        if (ModelFileFormat.PYTHON.equals(draft.model().getModelFormat())) requirePythonManagement();
        return modelVersionTests.draftContext(draft);
    }

    /**
     * 在执行前核对审批草稿与配置摘要，阻止按过期测试表单调用已变更内容。
     *
     * @param modelId 模型主键
     * @param draftId 模型审批草稿主键
     * @param actor 记录本次变更的操作者
     * @param configurationDigest 打开试算界面时的配置摘要
     * @param params 本次调用的模型输入及可用上下文
     * @return 当前草稿对应的测试结果
     */
    public Map<String, Object> executeDraft(Long modelId, Long draftId, String actor, String configurationDigest,
                                           Map<String, Object> params) {
        if (configurationDigest == null || configurationDigest.isBlank())
            throw new IllegalArgumentException("缺少草稿配置摘要，请重新打开测试");
        var draft = modelDraftTests.load(modelId, draftId, actor);
        if (ModelFileFormat.PYTHON.equals(draft.model().getModelFormat())) requirePythonManagement();
        return modelVersionTests.executeDraft(draft, configurationDigest, params);
    }

    /**
     * 检查版本主键组合和模型状态，拒绝已删除或不属于该模型的历史记录。
     *
     * @param modelId 模型主键
     * @param version 模型内部快照序号
     * @return 可交给版本试算服务的完整快照
     */
    private RuleModelVersion requireTestVersion(Long modelId, Integer version) {
        if (version == null || version <= 0) throw new IllegalArgumentException("请选择有效的模型版本");
        RuleModelVersion snapshot = getVersionWithContent(modelId, version);
        if (snapshot == null || !modelId.equals(snapshot.getModelId()) || !version.equals(snapshot.getVersion())) {
            throw new IllegalArgumentException("模型版本不存在或不属于当前模型");
        }
        if (resourceVersions != null) resourceVersions.assertNativeVersionAvailable("MODEL", modelId, snapshot.getBusinessVersion(), snapshot.getId());
        RuleModel model = modelMapper.selectOne(withoutModelContent().eq(RuleModel::getId, modelId));
        if (model == null || Integer.valueOf(-1).equals(model.getStatus())) throw new IllegalArgumentException("模型已删除，不能执行其历史版本");
        return modelVersionTests.businessRuntime(snapshot);
    }

    /**
     * 保存模型测试输入前检查实际字节长度，并确保内容是有效 JSON 对象。
     *
     * @param testParams 可选的测试输入及预期JSON
     */
    public void validateSavedTestParams(String testParams) {
        validateTestParamsSize(testParams);
        new RuleTestExpectationService().readJsonObject(testParams, "测试参数");
    }

    /**
     * 在创建审批草稿的同一事务内锁定当前模型，禁止把历史版本用例挂到已变更的配置。
     *
     * @param modelId 模型主键
     * @param version 模型内部快照序号
     * @param testParams 可选的测试输入及预期JSON
     * @return 包含新测试参数与现有字段绑定的模型草稿
     */
    public RuleModel prepareVersionSampleDraft(Long modelId, Integer version, String testParams) {
        validateSavedTestParams(testParams);
        RuleModel model = modelMapper.selectOne(new LambdaQueryWrapper<RuleModel>()
                .eq(RuleModel::getId, modelId).last("FOR UPDATE"));
        if (model == null || Integer.valueOf(-1).equals(model.getStatus())) throw new IllegalArgumentException("模型不存在或已删除");
        if (!java.util.Objects.equals(version, model.getCurrentVersion())) {
            throw new IllegalArgumentException("模型当前版本已变化，不能把历史版本样例覆盖到当前配置");
        }
        modelVersionTests.context(requireTestVersion(modelId, version));
        com.alibaba.fastjson.JSONObject config = emptyText(model.getModelConfig())
                ? new com.alibaba.fastjson.JSONObject() : com.alibaba.fastjson.JSON.parseObject(model.getModelConfig());
        storeTestSample(model,config,testParams);
        model.setModelConfig(ModelFileFormat.PYTHON.equals(model.getModelFormat()) ? CanonicalJson.write(config) : config.toJSONString());
        model.setInputFields(listInputFields(modelId));
        model.setOutputFields(listOutputFields(modelId));
        return model;
    }

    /**
     * 先按摘要或旧版原件比较模型内容，再比较配置，返回前移除两侧文件和执行快照正文。
     *
     * @param modelId 模型主键
     * @param leftVersion 左侧内部版本序号
     * @param rightVersion 右侧内部版本序号
     * @return 两份版本资料及内容和配置变更标记
     */
    public Map<String, Object> compareVersions(Long modelId, Integer leftVersion, Integer rightVersion) {
        RuleModelVersion left = getVersionWithContent(modelId, leftVersion);
        RuleModelVersion right = getVersionWithContent(modelId, rightVersion);
        if (left == null || right == null) {
            throw new IllegalArgumentException("Version not found");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        boolean modelContentChanged = left.getModelDigest() != null && right.getModelDigest() != null
                ? !left.getModelDigest().equalsIgnoreCase(right.getModelDigest())
                : !equalsText(left.getModelContent(), right.getModelContent());
        left.setModelContent(null);
        left.setExecutionSnapshotJson(null);
        right.setModelContent(null);
        right.setExecutionSnapshotJson(null);
        result.put("left", left);
        result.put("right", right);
        result.put("modelContentChanged", modelContentChanged);
        result.put("modelConfigChanged", !equalsText(left.getModelConfig(), right.getModelConfig()));
        return result;
    }

    /**
     * 拒绝绕过审批直接恢复旧模型，调用方须先构造历史恢复快照。
     *
     * @param modelId 模型主键
     * @param version 模型内部快照序号
     */
    public void rollbackToVersion(Long modelId, Integer version) {
        throw new IllegalArgumentException("模型版本恢复必须通过审批，不能直接覆盖当前模型");
    }

    /**
     * 从选定历史版本构造完整审批快照，恢复申请本身不覆盖当前业务记录。
     *
     * @param modelId 模型主键
     * @param version 模型内部快照序号
     * @return 可交给恢复审批的模型配置
     */
    public RuleModel buildRestoreSnapshot(Long modelId, Integer version) {
        return buildRestoreSnapshot(modelId, version, false);
    }

    /**
     * 校验模型存在及版本归属，再按恢复场景决定是否保留原字段主键。
     *
     * @param modelId 模型主键
     * @param version 模型内部快照序号
     * @param preserveFieldIds 是否在还原时沿用旧字段主键
     * @return 由冻结快照还原的模型
     */
    public RuleModel buildRestoreSnapshot(Long modelId, Integer version, boolean preserveFieldIds) {
        RuleModel current = modelMapper.selectOne(withoutModelContent().eq(RuleModel::getId, modelId));
        if (current == null) throw new IllegalArgumentException("模型不存在");
        RuleModelVersion snapshot = getVersionWithContent(modelId, version);
        if (snapshot == null || !modelId.equals(snapshot.getModelId())) throw new IllegalArgumentException("模型版本不存在或不属于当前模型");
        if (resourceVersions != null) resourceVersions.assertNativeVersionAvailable("MODEL", modelId, snapshot.getBusinessVersion(), snapshot.getId());
        return modelVersionTests.restoreModel(snapshot, preserveFieldIds);
    }

    /**
     * 比对两个版本的配置或原件文本，空值只与空值相等。
     *
     * @param left 左侧内容
     * @param right 右侧内容
     * @return 两侧内容是否完全一致
     */
    private boolean equalsText(String left, String right) {
        if (left == null) {
            return right == null;
        }
        return left.equals(right);
    }

    /**
     * 组合项目、模型类别、文件格式和名称条件分页查询，补充项目名并排除模型原件。
     *
     * @param pageNum 从1开始的页码
     * @param pageSize 每页记录数，最大100条
     * @param projectId 项目主键筛选
     * @param scope 全局或项目范围
     * @param modelType 模型的业务分类
     * @param modelFormat 模型文件格式
     * @param modelCode 模型编码筛选
     * @param modelName 模型名称筛选
     * @param projectCode 项目编码筛选
     * @param projectName 项目名称筛选
     * @return 可直接用于管理列表的模型摘要页
     */
    public IPage<RuleModel> pageList(int pageNum, int pageSize, Long projectId,
            String scope, String modelType, String modelFormat, String modelCode,
            String modelName, String projectCode, String projectName) {
        ProjectFilterService.ProjectMatches projectMatches = null;
        if ((projectCode != null && !projectCode.isEmpty())
                || (projectName != null && !projectName.isEmpty())) {
            projectMatches = projectFilterService.resolve(projectCode, projectName);
            if (projectMatches.isEmpty()) {
                return new Page<>(pageNum, pageSize);
            }
        }
        LambdaQueryWrapper<RuleModel> wrapper = modelListProjection();
        wrapper.ne(RuleModel::getStatus, -1);

        if (scope != null && !scope.isEmpty()) {
            wrapper.eq(RuleModel::getScope, scope);
        }

        if (projectId != null && projectId > 0) {
            if (scope == null || scope.isEmpty()) {
                wrapper.and(w -> w
                        .eq(RuleModel::getScope, SCOPE_GLOBAL)
                        .or()
                        .eq(RuleModel::getScope, SCOPE_PROJECT)
                        .eq(RuleModel::getProjectId, projectId));
            } else if (SCOPE_PROJECT.equals(scope)) {
                wrapper.eq(RuleModel::getProjectId, projectId);
            }
        }

        // 历史 Python 包曾沿用 ML 或用户选择的算法分类。分页和计数都按文件格式归入独立大类。
        if (PythonModelContract.MODEL_TYPE.equals(modelType)) {
            wrapper.eq(RuleModel::getModelFormat, ModelFileFormat.PYTHON);
        } else if (modelType != null && !modelType.isEmpty()) {
            wrapper.eq(RuleModel::getModelType, modelType)
                    .ne(RuleModel::getModelFormat, ModelFileFormat.PYTHON);
        }

        if (modelFormat != null && !modelFormat.isEmpty()) {
            wrapper.eq(RuleModel::getModelFormat, modelFormat);
        }

        if (modelCode != null && !modelCode.isEmpty()) {
            wrapper.like(RuleModel::getModelCode, modelCode);
        }

        if (modelName != null && !modelName.isEmpty()) {
            wrapper.like(RuleModel::getModelName, modelName);
        }

        if (projectMatches != null) {
            wrapper.eq(RuleModel::getScope, SCOPE_PROJECT)
                    .in(RuleModel::getProjectId, projectMatches.getProjectIds());
        }

        wrapper.orderByDesc(RuleModel::getId);
        IPage<RuleModel> result = modelMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
        fillProjectName(result.getRecords());
        clearModelContent(result.getRecords());
        return result;
    }

    /**
     * 读取配置和按序排列的输入输出字段，补充字段数并隐藏原始模型文件。
     *
     * @param modelId 模型主键
     * @return 模型详情，未找到时为空
     */
    public RuleModel getDetail(Long modelId) {
        RuleModel model = modelMapper.selectOne(withoutModelContent().eq(RuleModel::getId, modelId));
        if (model == null) return null;
        normalizeProjectOwnership(model);

        model.setInputFields(inputFieldMapper.selectList(
                new LambdaQueryWrapper<RuleModelInputField>()
                        .eq(RuleModelInputField::getModelId, modelId)
                        .orderByAsc(RuleModelInputField::getSortOrder)));

        model.setOutputFields(outputFieldMapper.selectList(
                new LambdaQueryWrapper<RuleModelOutputField>()
                        .eq(RuleModelOutputField::getModelId, modelId)
                        .orderByAsc(RuleModelOutputField::getSortOrder)));

        model.setInputFieldCount(model.getInputFields().size());
        model.setOutputFieldCount(model.getOutputFields().size());
        clearModelContent(model);
        return model;
    }

    /**
     * 为设计器列出项目可用的已启用发布模型，批量加载字段并移除原件。
     *
     * @param projectId 业务所属项目主键，空值表示全局
     * @return 模型与输入输出字段的非分页列表
     */
    public List<RuleModel> listByProject(Long projectId) {
        LambdaQueryWrapper<RuleModel> wrapper = modelListProjection();
        if (projectId != null && projectId > 0) {
            wrapper.and(w -> w
                    .eq(RuleModel::getScope, SCOPE_GLOBAL)
                    .or()
                    .eq(RuleModel::getScope, SCOPE_PROJECT)
                    .eq(RuleModel::getProjectId, projectId));
        } else {
            wrapper.eq(RuleModel::getScope, SCOPE_GLOBAL);
        }
        wrapper.eq(RuleModel::getStatus, 1)
               .gt(RuleModel::getPublishedVersion, 0)
               .orderByAsc(RuleModel::getModelCode);
        List<RuleModel> models = modelMapper.selectList(wrapper);
        models.forEach(this::normalizeProjectOwnership);
        fillInputFields(models);
        fillOutputFields(models);
        clearModelContent(models);
        return models;
    }

    // 列表与详情均统计已配置的字段行。历史导入的汇总列可能为空，也可能已过期。
    /**
     * 为模型列表构造轻量查询，同时在数据库计算两侧字段数量。
     *
     * @return 已限定返回列和字段计数的查询构造器
     */
    private LambdaQueryWrapper<RuleModel> modelListProjection() {
        String columns = TableInfoHelper.getTableInfo(RuleModel.class).chooseSelect(field ->
                !Set.of("modelContent", "inputFieldCount", "outputFieldCount").contains(field.getProperty()));
        return new QueryWrapper<RuleModel>().select(columns,
                "(SELECT COUNT(*) FROM rule_model_input_field mi WHERE mi.model_id = rule_model.id) AS input_field_count",
                "(SELECT COUNT(*) FROM rule_model_output_field mo WHERE mo.model_id = rule_model.id) AS output_field_count").lambda();
    }

    /**
     * 查询基本配置和列表前排除大体积模型文件列。
     *
     * @return 不读取 modelContent 的模型查询条件
     */
    private LambdaQueryWrapper<RuleModel> withoutModelContent() {
        return new LambdaQueryWrapper<RuleModel>()
                .select(RuleModel.class, field -> !"modelContent".equals(field.getProperty()));
    }

    /**
     * 查询历史版本列表时排除原件和执行快照正文。
     *
     * @return 只读取版本说明及配置等轻量信息的查询条件
     */
    private LambdaQueryWrapper<RuleModelVersion> withoutVersionContent() {
        return new LambdaQueryWrapper<RuleModelVersion>()
                .select(RuleModelVersion.class, field -> !"modelContent".equals(field.getProperty())
                        && !"executionSnapshotJson".equals(field.getProperty()));
    }

    /**
     * 返回管理页面前逐项清除模型原始文件内容。
     *
     * @param models 需要清理原件字段的模型列表
     */
    private void clearModelContent(List<RuleModel> models) {
        if (models == null) return;
        models.forEach(this::clearModelContent);
    }

    /** 仅规范返回的模型元数据，不回写历史制品或冻结快照。 */
    private void clearModelContent(RuleModel model) {
        if (model == null) return;
        model.setModelContent(null);
        if (ModelFileFormat.PYTHON.equals(model.getModelFormat())) model.setModelType(PythonModelContract.MODEL_TYPE);
    }

    /**
     * 清理历史列表中的模型原件及完整冻结快照，保留用于比对的摘要。
     *
     * @param versions 待返回的模型版本记录
     */
    private void clearVersionContent(List<RuleModelVersion> versions) {
        if (versions == null) return;
        for (RuleModelVersion version : versions) {
            if (version != null) {
                version.setModelContent(null);
                version.setExecutionSnapshotJson(null);
            }
        }
    }

    /**
     * 将已有全局模型关联到指定项目，拒绝把项目专属模型作为全局资源关联。
     *
     * @param modelId 模型主键
     * @param projectId 业务所属项目主键，空值表示全局
     */
    public void addModelRef(Long modelId, Long projectId) {
        RuleModel model = modelMapper.selectById(modelId);
        if (model == null) throw new IllegalArgumentException("模型不存在");
        if (!SCOPE_GLOBAL.equals(model.getScope())) {
            throw new IllegalArgumentException("只有全局模型才能关联到项目");
        }
        RuleModelRef ref = new RuleModelRef();
        ref.setModelId(modelId);
        ref.setProjectId(projectId);
        refMapper.insert(ref);
    }

    /**
     * 仅解除给定项目与全局模型的关联，保留模型本身及其他项目引用。
     *
     * @param modelId 模型主键
     * @param projectId 业务所属项目主键，空值表示全局
     */
    public void removeModelRef(Long modelId, Long projectId) {
        refMapper.delete(new LambdaQueryWrapper<RuleModelRef>()
                .eq(RuleModelRef::getModelId, modelId)
                .eq(RuleModelRef::getProjectId, projectId));
    }

    /**
     * 按实际持久化字段创建模型版本快照，并保存执行载荷、摘要与测试状态，写入失败时阻止版本生效。
     *
     * @param model 本次处理的模型及其配置
     * @param version 模型内部快照序号
     * @param changeLog 本次版本的变更说明
     * @param publishBy 发布操作者
     * @param sampleStatus 文件校验时的样例执行结论
     */
    private void saveVersionSnapshot(RuleModel model, int version,
            String changeLog, String publishBy, String sampleStatus) {
        model.setCurrentVersion(version);
        model.setInputFields(listInputFields(model.getId()));
        model.setOutputFields(listOutputFields(model.getId()));
        var captured = modelVersionTests.captureForStorage(model);
        String executionSnapshot = captured.snapshot();
        RuleModelVersion modelVersion = new RuleModelVersion();
        modelVersion.setExecutionSnapshotJson(executionSnapshot);
        modelVersion.setExecutionSnapshotDigest(com.hengshucredit.rule.server.artifact.Sha256Digests.text(executionSnapshot));
        modelVersion.setModelId(model.getId());
        modelVersion.setVersion(version);
        modelVersion.setBusinessVersion(model.getBusinessVersion() == null ? version : model.getBusinessVersion());
        modelVersion.setModelContent(model.getModelContent());
        modelVersion.setModelConfig(model.getModelConfig());
        modelVersion.setModelFormat(model.getModelFormat());
        modelVersion.setModelFileName(model.getModelFileName());
        modelVersion.setModelFileSize(model.getModelFileSize());
        modelVersion.setModelDigest(model.getModelDigest());
        modelVersion.setInputSchemaJson(model.getInputSchemaJson());
        modelVersion.setOutputSchemaJson(model.getOutputSchemaJson());
        modelVersion.setValidationReportJson(model.getValidationReportJson());
        modelVersion.setRuntimeConstraintsJson(captured.constraints());
        modelVersion.setSampleStatus(sampleStatus);
        modelVersion.setStatus(1);
        modelVersion.setChangeLog(changeLog);
        modelVersion.setPublishBy(publishBy);
        modelVersion.setPublishTime(LocalDateTime.now());
        if (versionMapper.insert(modelVersion) != 1) throw new IllegalStateException("模型版本快照未确认写入");
    }

    /**
     * 兼容缺少样例信息的历史校验报告，读取失败时返回空状态。
     *
     * @param validationReportJson 已保存的验证报告JSON
     * @return 报告中的样例状态或空值
     */
    private String sampleStatus(String validationReportJson) {
        if (validationReportJson == null || validationReportJson.isBlank()) return null;
        try {
            return com.alibaba.fastjson.JSON.parseObject(validationReportJson).getString("sampleStatus");
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /**
     * 按文件名识别模型格式，供上传和替换选择对应的验证与运行路径。
     *
     * @param fileName 上传时的原文件名
     * @return 模型文件格式标识
     */
    private String detectFormat(String fileName) {
        return ModelFileFormat.detect(fileName);
    }

    // ========== PMML 纯 JPMML 实现 ==========

    /**
     * 用 JPMML 直接从结构解析输入及最终输出，避免链式模型由评估器推断字段时出错。评估器用于补充配置，失败时回退到基础元数据。
     *
     * @param content PMML文件的XML文本
     * @return 模型类型、输入输出字段及可用运行配置
     */
    private PmmlParseResult parsePmml(String content) {
        PmmlParseResult result = new PmmlParseResult();
        result.setModelFormat("PMML");
        result.setModelType("ML");

        try {
            ByteArrayInputStream bis = new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8));
            PMML pmml = PMMLUtil.unmarshal(bis);

            List<Model> models = pmml.getModels();
            if (models == null || models.isEmpty()) {
                throw new RuntimeException("PMML 文件中未找到任何模型");
            }

            Model firstModel = models.get(0);

            // 1. 从 PMML 数据结构直接提取入参（MiningSchema 中非 target 的 active 字段）
            List<RuleModelInputField> inputs = buildInputFieldsFromPmml(firstModel, pmml);
            result.setInputFields(inputs);

            // 2. 从 PMML 数据结构直接提取出参（Output 中 isFinalResult="true" 的字段）
            List<RuleModelOutputField> outputs = buildOutputFieldsFromPmml(firstModel, pmml);
            result.setOutputFields(outputs);

            // 3. 通过 evaluator 获取模型类型（不调用 getInputFields/getOutputFields，避免链式模型异常）
            result.setModelType(detectModelTypeFromModel(firstModel));
            // 尝试从 evaluator 获取更详细的配置
            try {
                result.setModelConfig(extractModelConfigFromEvaluator(firstModel, pmml));
            } catch (Exception ex) {
                // 链式 MiningModel 评估器可能无法完整初始化，降级使用基础配置
                result.setModelConfig(extractModelConfigFromPmml(firstModel));
            }

        } catch (Exception e) {
            throw new RuntimeException("PMML 解析失败: " + e.getMessage(), e);
        }
        return result;
    }

    /**
     * 按顶层 MiningSchema 的声明顺序构造输入，跳过目标和分组字段，原名用于脚本访问。
     *
     * @param model 首个PMML模型
     * @param pmml 包含数据字典的PMML文档
     * @return 保留文件原始名称的模型入参列表
     */
    private java.util.List<RuleModelInputField> buildInputFieldsFromPmml(Model model, PMML pmml) {
        java.util.List<RuleModelInputField> fields = new java.util.ArrayList<>();
        org.dmg.pmml.MiningSchema miningSchema = model.getMiningSchema();
        if (miningSchema == null) return fields;

        int sortOrder = 0;
        for (org.dmg.pmml.MiningField mf : miningSchema.getMiningFields()) {
            if (mf.getUsageType() == org.dmg.pmml.MiningField.UsageType.TARGET) continue;
            if (mf.getUsageType() == org.dmg.pmml.MiningField.UsageType.GROUP) continue;

            RuleModelInputField field = new RuleModelInputField();
            String name = mf.getName();
            field.setFieldName(name);
            field.setScriptName(name);
            field.setFieldLabel(name);
            field.setDataType("CONTINUOUS");
            field.setFieldType(pmmlFieldType(pmml, name));
            field.setTransformType("NONE");
            field.setSortOrder(sortOrder++);
            fields.add(field);
        }
        return fields;
    }

    /**
     * 读取最终输出字段。链式模型顶层未声明输出时从尾段开始查找，仍未声明时尝试采用目标字段。
     *
     * @param model 当前PMML模型或链式模型
     * @param pmml 包含数据字典的PMML文档
     * @return 包含预测类型及概率标记的模型出参
     */
    private java.util.List<RuleModelOutputField> buildOutputFieldsFromPmml(Model model, PMML pmml) {
        java.util.List<RuleModelOutputField> fields = new java.util.ArrayList<>();
        org.dmg.pmml.Output pmmlOutput = model.getOutput();

        // 对于 MiningModel 如果顶层没有 Output，遍历 Segmentation 找最后一个有 Output 的 segment
        if (pmmlOutput == null && model instanceof org.dmg.pmml.mining.MiningModel) {
            org.dmg.pmml.mining.MiningModel miningModel = (org.dmg.pmml.mining.MiningModel) model;
            org.dmg.pmml.mining.Segmentation segmentation = miningModel.getSegmentation();
            if (segmentation != null && segmentation.hasSegments()) {
                List<org.dmg.pmml.mining.Segment> segments = segmentation.getSegments();
                // 从后往前找第一个有 Output 的 segment（链式模型最后一个 segment 通常是输出）
                for (int i = segments.size() - 1; i >= 0; i--) {
                    org.dmg.pmml.mining.Segment seg = segments.get(i);
                    if (seg.getModel() != null && seg.getModel().getOutput() != null) {
                        pmmlOutput = seg.getModel().getOutput();
                        break;
                    }
                }
            }
        }

        if (pmmlOutput == null) {
            // Fallback: 从 MiningSchema 的 TARGET 字段提取输出（sklearn2pmml 导出的 RegressionModel 无 <Output> 时）
            org.dmg.pmml.MiningSchema miningSchema = model.getMiningSchema();
            if (miningSchema != null) {
                for (org.dmg.pmml.MiningField mf : miningSchema.getMiningFields()) {
                    if (mf.getUsageType() == org.dmg.pmml.MiningField.UsageType.TARGET) {
                        RuleModelOutputField field = new RuleModelOutputField();
                        String name = mf.getName();
                        field.setFieldName(name);
                        field.setFieldLabel(name);
                        field.setFieldType(pmmlFieldType(pmml, name));
                        field.setIsProbability(0);
                        field.setSortOrder(0);
                        fields.add(field);
                        break; // 通常只有一个 target
                    }
                }
            }
            return fields;
        }

        int sortOrder = 0;
        for (org.dmg.pmml.OutputField of : pmmlOutput.getOutputFields()) {
            Boolean isFinal = of.isFinalResult();
            if (isFinal != null && !isFinal) continue;

            RuleModelOutputField field = new RuleModelOutputField();
            String name = of.getName();
            field.setFieldName(name);
            field.setFieldLabel(name);
            String targetName = of.getTargetField() == null ? name : of.getTargetField();
            field.setFieldType(pmmlFieldType(pmml, targetName));
            field.setIsProbability(0);

            if (of.getResultFeature() != null) {
                String feature = of.getResultFeature().value();
                field.setFeatureName(feature);
                if ("probability".equalsIgnoreCase(feature)) {
                    field.setIsProbability(1);
                }
            }
            field.setSortOrder(sortOrder++);
            fields.add(field);
        }
        return fields;
    }

    /**
     * 在数据字典中按原名查询 PMML 类型，转换为平台能识别的输入输出类型。
     *
     * @param pmml 包含数据字典的PMML文档
     * @param fieldName 数据字典字段原名
     * @return 对应的字段类型编码
     */
    private String pmmlFieldType(PMML pmml, String fieldName) {
        if (pmml != null && pmml.getDataDictionary() != null && fieldName != null) {
            for (org.dmg.pmml.DataField field : pmml.getDataDictionary().getDataFields()) {
                if (!fieldName.equals(field.getName()) || field.getDataType() == null) continue;
                String type = field.getDataType().value().toUpperCase(Locale.ROOT);
                if (type.contains("DATE")) return "DATE";
                if ("BOOLEAN".equals(type)) return "BOOLEAN";
                if ("INTEGER".equals(type) || type.contains("INT")) return "INTEGER";
                if (Set.of("DOUBLE", "FLOAT", "DECIMAL", "NUMBER").contains(type)) return "DOUBLE";
                return "STRING";
            }
        }
        return "STRING";
    }

    /**
     * 依据 JPMML 模型类识别算法类别，未知实现使用通用分类。
     *
     * @param model 已解析的PMML模型节点
     * @return 供管理端展示的模型类型码
     */
    private String detectModelTypeFromModel(Model model) {
        String className = model.getClass().getSimpleName();
        if (className.contains("XGBoost")) return "XGBOOST";
        if (className.contains("LightGBM")) return "LIGHTGBM";
        if (className.contains("GeneralRegression")) return "GLM";
        if (className.contains("Regression")) return org.dmg.pmml.MiningFunction.CLASSIFICATION.equals(model.getMiningFunction()) ? "LR" : "REGRESSION";
        if (className.contains("TreeModel")) return "TREE";
        if (className.contains("NeuralNetwork")) return "NEURAL_NET";
        if (className.contains("SupportVectorMachine")) return "SVM";
        if (className.contains("RandomForest")) return "RANDOM_FOREST";
        if (className.contains("NaiveBayes")) return "NAIVE_BAYES";
        if (className.contains("MiningModel")) return "MINING";

        return "ML";
    }

    /**
     * 创建并校验评估器以提取模型摘要和运行信息，调用方负责在失败时选择基础解析路径。
     *
     * @param model 首个模型节点
     * @param pmml 包含数据字典的PMML文档
     * @return 包含评估器可提供信息的配置
     */
    private java.util.Map<String, Object> extractModelConfigFromEvaluator(Model model, PMML pmml) {
        java.util.Map<String, Object> config = new java.util.LinkedHashMap<>();
        try {
            ModelEvaluatorFactory evalFactory = ModelEvaluatorFactory.newInstance();
            ModelEvaluator<?> evaluator = evalFactory.newModelEvaluator(pmml, model);
            evaluator.verify();
            config.put("summary", evaluator.getSummary());
        } catch (Exception e) {
            // ignore
        }
        config.put("modelName", model.getModelName());
        if (model.getMiningFunction() != null) {
            config.put("functionName", model.getMiningFunction().value());
        }
        config.put("algorithmName", model.getAlgorithmName());
        return config;
    }

    /**
     * 无法完整初始化评估器时直接从 PMML 结构读取基础信息。
     *
     * @param model 已解析的模型节点
     * @return 无需构造评估器即可得到的模型配置
     */
    private java.util.Map<String, Object> extractModelConfigFromPmml(Model model) {
        java.util.Map<String, Object> config = new java.util.LinkedHashMap<>();
        config.put("modelName", model.getModelName());
        if (model.getMiningFunction() != null) {
            config.put("functionName", model.getMiningFunction().value());
        }
        config.put("algorithmName", model.getAlgorithmName());
        return config;
    }

    /** 承载同一次 PMML 解析得到的格式、算法类别、输入输出和评估器信息。 */
    private static class PmmlParseResult {
        private String modelType;
        private String modelFormat;
        private java.util.List<RuleModelInputField> inputFields;
        private java.util.List<RuleModelOutputField> outputFields;
        private java.util.Map<String, Object> modelConfig;

        /**
         * 为模型上传记录确定算法类型。
         *
         * @return 按 PMML 结构识别的模型分类
         */
        public String getModelType() { return modelType; }
        /**
         * 保存文件分析得到的算法分类。
         *
         * @param modelType 模型的业务分类
         */
        public void setModelType(String modelType) { this.modelType = modelType; }
        /**
         * 提供当前解析器对应的文件类型。
         *
         * @return 模型格式标识
         */
        public String getModelFormat() { return modelFormat; }
        /**
         * 标记本次解析使用的原件格式。
         *
         * @param modelFormat 模型文件格式
         */
        public void setModelFormat(String modelFormat) { this.modelFormat = modelFormat; }
        /**
         * 为上传和样例校验提供入参结构。
         *
         * @return 从挖掘模式中提取的输入字段
         */
        public java.util.List<RuleModelInputField> getInputFields() { return inputFields; }
        /**
         * 保存原始文件中需要提供的输入字段。
         *
         * @param inputFields 已解析的输入字段
         */
        public void setInputFields(java.util.List<RuleModelInputField> inputFields) { this.inputFields = inputFields; }
        /**
         * 为调用方提供模型最终返回的字段。
         *
         * @return 按原文件顺序提取的输出列表
         */
        public java.util.List<RuleModelOutputField> getOutputFields() { return outputFields; }
        /**
         * 保存最终输出及其概率等特征标记。
         *
         * @param outputFields 已解析的输出字段
         */
        public void setOutputFields(java.util.List<RuleModelOutputField> outputFields) { this.outputFields = outputFields; }
        /**
         * 将 PMML 的运行元数据交给上传流程。
         *
         * @return 解析出的配置属性
         */
        public java.util.Map<String, Object> getModelConfig() { return modelConfig; }
        /**
         * 保存评估器或基础模型节点提供的配置。
         *
         * @param modelConfig 运行摘要和模型参数的映射
         */
        public void setModelConfig(java.util.Map<String, Object> modelConfig) { this.modelConfig = modelConfig; }
    }

    // ========== 模型执行 ==========

    /**
     * 模型测试和版本保存前读取按配置顺序排列的可用输入字段。
     *
     * @param modelId 模型主键
     * @return 当前模型的输入绑定定义
     */
    public List<RuleModelInputField> listInputFields(Long modelId) {
        return inputFieldMapper.selectList(new LambdaQueryWrapper<RuleModelInputField>()
                .eq(RuleModelInputField::getModelId, modelId)
                .and(w -> w.isNull(RuleModelInputField::getStatus).or().eq(RuleModelInputField::getStatus, 1))
                .orderByAsc(RuleModelInputField::getSortOrder)
                .orderByAsc(RuleModelInputField::getId));
    }

    /**
     * 为结果转换和快照冻结读取模型的实际输出映射。
     *
     * @param modelId 模型主键
     * @return 按排序号排列的模型输出字段
     */
    public List<RuleModelOutputField> listOutputFields(Long modelId) {
        return outputFieldMapper.selectList(new LambdaQueryWrapper<RuleModelOutputField>()
                .eq(RuleModelOutputField::getModelId, modelId)
                .orderByAsc(RuleModelOutputField::getSortOrder)
                .orderByAsc(RuleModelOutputField::getId));
    }

    /**
     * 按模型主键执行常规推理，按需将原始参数交给变量解析器绑定。
     *
     * @param modelId 模型主键
     * @param params 本次调用的模型输入及可用上下文
     * @return 模型本次执行结果
     */
    public Map<String, Object> execute(Long modelId, Map<String, Object> params) {
        return execute(modelId, params, false);
    }

    /**
     * 从模型管理页发起试运行，Python 任务使用独立预览资源。
     *
     * @param modelId 模型主键
     * @param params 本次调用的模型输入及可用上下文
     * @return 试算输出及执行诊断
     */
    public Map<String, Object> executeManagementTest(Long modelId, Map<String,Object> params) {
        return execute(modelId, params, true);
    }

    /**
     * 读取当前模型并核对可执行状态，未绑定参数时先解析来源，随后按模型格式和试跑模式分派。
     *
     * @param modelId 模型主键
     * @param params 本次调用的模型输入及可用上下文
     * @param trial 是否为控制台试运行
     * @return 实际执行模型的业务输出与诊断
     */
    private Map<String,Object> execute(Long modelId, Map<String,Object> params, boolean trial) {
        RuleModel model = modelMapper.selectById(modelId);
        if (model == null) {
            throw new IllegalArgumentException("模型不存在");
        }
        validateSupportedFormat(model);
        if (model.getModelContent() == null || model.getModelContent().isEmpty()) {
            throw new IllegalArgumentException("模型文件内容为空");
        }

        boolean python = ModelFileFormat.PYTHON.equals(model.getModelFormat());
        if (python) {
            requiredPythonRuntime();
            if (!Integer.valueOf(1).equals(model.getStatus()) || model.getPublishedVersion() == null)
                throw new IllegalArgumentException("Python 模型尚未发布，请使用指定草稿试跑");
        }
        if (!(params instanceof BoundModelInputs) && variableSourceResolver != null) {
            model.setInputFields(listInputFields(modelId));
            model.setOutputFields(listOutputFields(modelId));
            return variableSourceResolver.executeModel(model, params, referenceProjectId(model), trial);
        }

        int timeoutMs = normalizedExecutionTimeout(model.getExecutionTimeoutMs());
        if (python) return executePython(model, params, Collections.emptyMap(), timeoutMs, trial || previewInputs(params));
        return executeWithModelCapacity(model.getId(),
                () -> executeConfiguredModel(model, params, Collections.emptyMap()), timeoutMs);
    }

    /**
     * 在给定快照及函数集合内计算结果，按冻结文件格式和配置中的超时约束执行。
     *
     * @param model 本次处理的模型及其配置
     * @param params 本次调用的模型输入及可用上下文
     * @param functions 按稳定主键索引的冻结函数实现
     * @return 指定快照的模型运行结果
     */
    public Map<String, Object> executeSnapshot(RuleModel model, Map<String, Object> params,
                                               Map<Long, RuleFunction> functions) {
        if (model == null) throw new IllegalArgumentException("冻结模型不能为空");
        validateSupportedFormat(model);
        if (model.getModelContent() == null || model.getModelContent().isEmpty()) {
            throw new IllegalArgumentException("冻结模型文件内容为空");
        }
        int timeoutMs = normalizedExecutionTimeout(model.getExecutionTimeoutMs());
        Map<Long, RuleFunction> frozenFunctions = functions == null
                ? Collections.emptyMap() : functions;
        if (ModelFileFormat.PYTHON.equals(model.getModelFormat())) return executePython(model, params, frozenFunctions, timeoutMs, previewInputs(params));
        return executeWithModelCapacity(model.getId(),
                () -> executeConfiguredModel(model, params, frozenFunctions), timeoutMs);
    }

    /**
     * 根据已绑定输入保存的执行方式区分线上调用与 Python 试跑。
     *
     * @param params 本次调用的模型输入及可用上下文
     * @return 当前参数是否要求使用预览进程
     */
    private static boolean previewInputs(Map<String,Object> params) {
        return params instanceof BoundModelInputs bound && bound.pythonPreview();
    }

    /**
     * 从入参获取可选追踪信息，在预览或线上路径选定一次预测入口，再统一处理字段映射。
     *
     * @param model 本次处理的模型及其配置
     * @param params 本次调用的模型输入及可用上下文
     * @param functions 按稳定主键索引的冻结函数实现
     * @param timeoutMs 模型执行预算，单位毫秒
     * @param preview 是否需要独立预览进程
     * @return 带版本归属和转换结果的 Python 响应
     */
    private Map<String, Object> executePython(RuleModel model, Map<String,Object> params, Map<Long,RuleFunction> functions,
                                              int timeoutMs, boolean preview) {
        PythonRuntimeClient runtime = requiredPythonRuntime();
        PythonInferenceTrace trace = params instanceof BoundModelInputs bound ? bound.pythonTrace() : null;
        if (preview) return runtime.withPreview(model, trace, selected -> scorePython(model, params, functions, timeoutMs, selected, trace));
        return scorePython(model, params, functions, timeoutMs, (inputs, budget) -> runtime.infer(model, inputs, budget, trace), trace);
    }

    /**
     * 在同一截止期限内完成 Python 入参绑定、推理和输出转换，仅把剩余毫秒数传给远端。
     *
     * @param model 本次处理的模型及其配置
     * @param params 本次调用的模型输入及可用上下文
     * @param functions 按稳定主键索引的冻结函数实现
     * @param timeoutMs 模型执行预算，单位毫秒
     * @param selected 已选定的单次预测函数
     * @param trace 可选的阶段追踪容器
     * @return 包含模型、环境、执行摘要及耗时的预测结果
     */
    private Map<String,Object> scorePython(RuleModel model, Map<String,Object> params, Map<Long,RuleFunction> functions,
                                           int timeoutMs, PythonRuntimeClient.Prediction selected, PythonInferenceTrace trace) {
        try (var deadline = RequestDeadlineContext.limit(timeoutMs)) {
            long start = System.nanoTime();
            List<RuleModelInputField> fields = model.getInputFields() == null ? listInputFields(model.getId()) : model.getInputFields();
            Map<String,Object> values = params == null ? Collections.emptyMap() : params;
            Map<String,Object> input = values instanceof BoundModelInputs ? values :
                    PythonModelInputs.bind(fields, values, snapshotReferenceValues(fields, values),
                            (id, code, args) -> invokeOperandFunction(id, code, args, functions), values);
            int remaining = RequestDeadlineContext.remainingMillis();
            if (remaining <= 0) throw new com.hengshucredit.rule.model.PlatformException(
                    com.hengshucredit.rule.model.PlatformCode.REQUEST_TIMEOUT,"Python 模型请求截止时间已到");
            Map<String,Object> raw = selected.infer(input, remaining);
            if (raw == null) throw new IllegalStateException("Python Runtime 未返回有效的模型输出");
            Map<String,Object> result = new LinkedHashMap<>();
            result.put("outputs", PythonInferenceTrace.map(trace, "MODEL_OUTPUT_MAP", "引擎转换模型出参", raw,
                    () -> applyOutputTransforms(model, values, raw, functions)));
            result.put("success", true);
            result.put("modelCode", model.getModelCode());
            result.put("modelFormat", ModelFileFormat.PYTHON);
            result.put("version", model.getCurrentVersion());
            result.put("modelDigest", model.getModelDigest());
            result.put("configurationDigest", modelConfigurationDigest(model));
            var config = JSON.parseObject(model.getModelConfig());
            result.put("executionDigest", config.getString("executionDigest"));
            result.put("envDigest", config.getString("envDigest"));
            result.put("inputParams", input);
            result.put("executeTimeMs", java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
            return result;
        }
    }

    /**
     * 在总执行时限内争取单模型并发额度，只有实际任务退出才释放许可，避免取消后超额执行。
     *
     * @param <T> 任务返回类型
     * @param modelId 模型主键
     * @param task 准备在线程池中执行的推理任务
     * @param timeoutMs 模型执行预算，单位毫秒
     * @return 受容量及超时限制的任务结果
     */
    private <T> T executeWithModelCapacity(Long modelId, Callable<T> task, int timeoutMs) {
        if (modelId == null || maxConcurrentPerModel <= 0) {
            return modelExecutionTimeoutExecutor.execute(task, timeoutMs);
        }
        Semaphore semaphore =
                modelExecutionPermits.computeIfAbsent(
                        modelId, ignored -> new Semaphore(maxConcurrentPerModel, true));
        long deadline =
                System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        // Queued jobs already count against the bounded executor/deadline. A per-model permit
        // belongs only to a running task and must survive cancellation until that task exits.
        return modelExecutionTimeoutExecutor.execute(
                () -> {
                    if (!semaphore.tryAcquire(
                            Math.max(0, deadline - System.nanoTime()),
                            java.util.concurrent.TimeUnit.NANOSECONDS))
                        throw new ExecutionCapacityException(
                                ExecutionCapacityException.Resource.MODEL_EXECUTION,
                                "模型执行并发等待超时: " + maxConcurrentPerModel);
                    try {
                        return task.call();
                    } finally {
                        semaphore.release();
                    }
                },
                timeoutMs);
    }

    /**
     * 按已绑定参数或字段配置生成推理输入，保留转换所需的原始引用后分派 PMML 或 ONNX。
     *
     * @param model 本次处理的模型及其配置
     * @param params 本次调用的模型输入及可用上下文
     * @param functions 按稳定主键索引的冻结函数实现
     * @return 含转换后输出及运行信息的模型结果
     */
    private Map<String, Object> executeConfiguredModel(RuleModel model, Map<String, Object> params,
                                                       Map<Long, RuleFunction> functions) {
        Long modelId = model.getId();
        List<RuleModelInputField> inputFields = model.getInputFields() == null
                ? listInputFields(modelId) : model.getInputFields();
        Map<String, Object> referenceValues = params instanceof BoundModelInputs bound ? bound.references() : model.getInputFields() == null
                ? referenceValues(referenceProjectId(model), params)
                : snapshotReferenceValues(inputFields, params);
        Map<String, Object> resolvedParams = params instanceof BoundModelInputs ? params : OperandValueResolver.bindModelInputs(
                inputFields, params, referenceValues,
                (functionId, functionCode, args) -> invokeOperandFunction(
                        functionId, functionCode, args, functions));
        Map<String, Object> boundContext = executionParameterBinder.bindModelInputs(inputFields, resolvedParams);
        if (params instanceof BoundModelInputs bound) {
            boundContext = new BoundModelInputs(boundContext, bound.references(), bound.referencePaths(), bound.frozen());
        }
        Map<String, Object> executionParams = executionParameterBinder.projectModelInputs(
                inputFields, boundContext);
        boundContext.putAll(executionParams);
        if ("PMML".equals(model.getModelFormat())) {
            return executePmml(model, executionParams, boundContext, functions);
        }
        if ("ONNX".equals(model.getModelFormat())) {
            return executeOnnx(model, executionParams, boundContext, functions);
        }

        Map<String, Object> result = new HashMap<>();
        result.put("success", false);
        result.put("message", model.getModelFormat() + " 格式暂不支持在线执行，仅支持 PMML 和 ONNX 格式测试");
        result.put("modelCode", model.getModelCode());
        result.put("modelFormat", model.getModelFormat());
        result.put("inputParams", executionParams);
        return result;
    }

    /**
     * 统一受支持的模型格式标识，拒绝当前服务不能执行的文件类型。
     *
     * @param model 本次处理的模型及其配置
     */
    private void validateSupportedFormat(RuleModel model) {
        String format = model == null || model.getModelFormat() == null
                ? "" : model.getModelFormat().trim().toUpperCase(java.util.Locale.ROOT);
        if (!"ONNX".equals(format) && !"PMML".equals(format) && !ModelFileFormat.PYTHON.equals(format)) {
            throw new IllegalArgumentException("不支持的模型格式 "
                    + (format.isEmpty() ? "(empty)" : format) + "，仅支持 ONNX、PMML 和 Python 模型包");
        }
        model.setModelFormat(format);
    }

    /**
     * 按模型归属、文件标识与内容摘要读取原件，兼容共享文件引用。
     *
     * @param model 本次处理的模型及其配置
     * @return 文件服务核验后的模型字节
     */
    private byte[] modelBytes(RuleModel model) {
        return ModelFileStore.bytes(modelFiles, model.getProjectId(), model.getModelFileName(),
                model.getModelFormat(), model.getModelContent(), model.getModelDigest());
    }

    /**
     * 服务启动或模型发布后预先加载 PMML 文件，供后续执行复用。
     *
     * @param bytes 完整模型文件字节
     */
    void preloadPmml(byte[] bytes) {
        pmmlExecutor.preload(bytes);
    }

    /**
     * 对未填写的时限采用 120000 毫秒，拒绝低于 100 或高于 1800000 毫秒的配置。
     *
     * @param timeoutMs 模型执行预算，单位毫秒
     * @return 有效的模型执行时限，单位毫秒
     */
    private int normalizedExecutionTimeout(Integer timeoutMs) {
        int value = timeoutMs == null ? DEFAULT_EXECUTION_TIMEOUT_MS : timeoutMs;
        if (value < MIN_EXECUTION_TIMEOUT_MS || value > MAX_EXECUTION_TIMEOUT_MS) {
            throw new IllegalArgumentException("模型执行超时时间须在 " + MIN_EXECUTION_TIMEOUT_MS
                    + " 至 " + MAX_EXECUTION_TIMEOUT_MS + " 毫秒之间");
        }
        return value;
    }

    /**
     * 限制启动预加载标志只能取零或一，未指定时默认关闭。
     *
     * @param preloadOnStartup 是否在服务启动时预加载，1开启，0关闭
     * @return 规范化后的预加载开关
     */
    private int normalizedPreload(Integer preloadOnStartup) {
        int value = preloadOnStartup == null ? 0 : preloadOnStartup;
        if (value != 0 && value != 1) {
            throw new IllegalArgumentException("启动预加载配置只能为 0 或 1");
        }
        return value;
    }

    /**
     * 在未提供冻结函数目录时按模型任务配置执行 ONNX。
     *
     * @param model 本次处理的模型及其配置
     * @param params 本次调用的模型输入及可用上下文
     * @return 带业务输出和执行耗时的响应
     */
    private Map<String, Object> executeOnnx(RuleModel model, Map<String, Object> params) {
        return executeOnnx(model, params, Collections.emptyMap());
    }

    /**
     * 用同一份参数作为推理输入和结果转换上下文，按提供的函数目录执行。
     *
     * @param model 本次处理的模型及其配置
     * @param params 本次调用的模型输入及可用上下文
     * @param functions 按稳定主键索引的冻结函数实现
     * @return ONNX 执行结果和设备信息
     */
    private Map<String, Object> executeOnnx(RuleModel model, Map<String, Object> params,
                                            Map<Long, RuleFunction> functions) {
        return executeOnnx(model, params, params, functions);
    }

    /**
     * 按原件与设备配置执行 ONNX，并应用字段转换，保留实际回退设备、配置摘要和失败原因。
     *
     * @param model 本次处理的模型及其配置
     * @param params 本次调用的模型输入及可用上下文
     * @param transformContext 保留来源引用及执行输入的转换上下文
     * @param functions 按稳定主键索引的冻结函数实现
     * @return 包含成功状态、输出或错误及耗时的结果
     */
    private Map<String, Object> executeOnnx(RuleModel model, Map<String, Object> params,
                                            Map<String, Object> transformContext,
                                            Map<Long, RuleFunction> functions) {
        long startTime = System.currentTimeMillis();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("modelCode", model.getModelCode());
        result.put("modelFormat", "ONNX");
        result.put("version", model.getCurrentVersion());
        result.put("modelDigest", model.getModelDigest());
        result.put("configurationDigest", modelConfigurationDigest(model));
        try {
            OnnxRuntimeConfig runtimeConfig = null;
            try {
                runtimeConfig = OnnxTaskConfig.parse(model.getModelConfig()).getRuntimeConfig();
                result.put("configuredProvider", runtimeConfig.getExecutionProvider());
            } catch (IllegalArgumentException ignored) {
                // The execution service owns task validation; keep its original error contract.
            }
            byte[] modelBytes = modelBytes(model);
            Map<String, Object> rawOutputs = onnxModelExecutionService.execute(
                    modelBytes, model.getModelConfig(), params);
            if (runtimeConfig != null) {
                result.put("effectiveProvider", onnxSessionManager == null
                        ? runtimeConfig.getExecutionProvider()
                        : onnxSessionManager.hasCpuFallback(modelBytes, runtimeConfig)
                        ? OnnxRuntimeConfig.CPU : runtimeConfig.getExecutionProvider());
            }
            result.put("success", true);
            result.put("outputs", applyOutputTransforms(
                    model, transformContext, rawOutputs, functions));
        } catch (RuntimeException e) {
            String message = e.getMessage();
            result.put("success", false);
            result.put("error", "ONNX 执行失败: " + (message == null || message.isEmpty() ? e : message));
            markCapacityFailure(result, e);
        }
        result.put("inputParams", params);
        result.put("executeTimeMs", System.currentTimeMillis() - startTime);
        return result;
    }

    /**
     * 识别异常链中的容量拒绝，在业务输出中标记对应资源以便上层区分失败类型。
     *
     * @param result 待追加容量信息的响应
     * @param error 推理过程中捕获的原始异常
     */
    private void markCapacityFailure(Map<String, Object> result, RuntimeException error) {
        ExecutionCapacityException capacity = ExecutionCapacityException.find(error);
        if (capacity == null) return;
        result.put("executionStatus", "THROTTLED");
        result.put("capacityResource", capacity.getResource().name());
        result.put("retryAfterMs", ExecutionCapacityException.RETRY_AFTER_MS);
    }

    /**
     * 发布前从数据库重新加载模型与字段，再使用相同的草稿校验逻辑检查绑定。
     *
     * @param modelId 模型主键
     */
    private void validatePublishFields(Long modelId) {
        RuleModel model = modelMapper.selectById(modelId);
        model.setInputFields(inputFieldMapper.selectList(new LambdaQueryWrapper<RuleModelInputField>()
                .eq(RuleModelInputField::getModelId, modelId)
                .orderByAsc(RuleModelInputField::getSortOrder)));
        model.setOutputFields(outputFieldMapper.selectList(new LambdaQueryWrapper<RuleModelOutputField>()
                .eq(RuleModelOutputField::getModelId, modelId)
                .orderByAsc(RuleModelOutputField::getSortOrder)));
        validateDraftForPublication(model);
    }

    /**
     * 预检使用提交快照，发布落库后复用同一套字段、引用和输出转换校验，防止批准时才发现缺失绑定。
     *
     * @param model 本次处理的模型及其配置
     */
    public void validateDraftForPublication(RuleModel model) {
        if (model == null) throw new IllegalArgumentException("模型草稿不能为空");
        if (model.getModelCode() != null && !model.getModelCode().trim().isEmpty()
                && model.getModelName() != null && !model.getModelName().trim().isEmpty()
                && (model.getScope() != null || model.getProjectId() != null)) {
            // 编码和作用域在创建/上传时校验；发布阶段只校验结构，避免再次触发
            // 编码查询，也避免把不可变快照发布流程耦合到当前模型查询结果。
            validateModelIdentity(model.getModelCode(), model.getModelName(), model.getScope(),
                    model.getProjectId(), model.getId(), false);
        }
        validateSupportedFormat(model);
        verifyPythonBinding(model);
        boolean python = ModelFileFormat.PYTHON.equals(model.getModelFormat());
        List<String> errors = new ArrayList<>();
        for (RuleModelInputField field : model.getInputFields() == null ? List.<RuleModelInputField>of() : model.getInputFields()) {
            if (field.getStatus() != null && field.getStatus() == 0) {
                continue;
            }
            if (!python || field.getVarId() != null || !emptyText(field.getRefType()) || !emptyText(field.getSourceOperand()))
                validateFieldBinding(errors, "输入字段", field.getFieldName(), field.getFieldLabel(),
                    field.getFieldType(), field.getVarId(), field.getRefType(), field.getScriptName(), field.getSourceOperand(), false);
            validateReferenceScope(errors, model, "输入字段", field.getRefType(), field.getVarId());
            validateOperandReferences(errors, model, "输入字段", field.getSourceOperand());
            validateOperandReferences(errors, model, "输入字段", field.getDefaultOperand());
        }

        for (RuleModelOutputField field : model.getOutputFields() == null ? List.<RuleModelOutputField>of() : model.getOutputFields()) {
            if (!python || field.getVarId() != null || !emptyText(field.getRefType()) || !emptyText(field.getTargetOperand()))
                validateFieldBinding(errors, "输出字段", field.getFieldName(), field.getFieldLabel(),
                    field.getFieldType(), field.getVarId(), field.getRefType(), field.getScriptName(), field.getTargetOperand(), true);
            validateReferenceScope(errors, model, "输出字段", field.getRefType(), field.getVarId());
            validateOperandReferences(errors, model, "输出字段", field.getTargetOperand());
            validateOperandReferences(errors, model, "输出字段", field.getTransformOperand());
            String transformError = validateTransformOperand(model, field.getFieldLabel(), field.getFieldName(), field.getTransformOperand());
            if (transformError != null) errors.add(transformError);
        }

        if (!errors.isEmpty()) {
            throw new IllegalArgumentException("模型发布校验失败：" + String.join("；", errors));
        }
    }

    /**
     * 检查结构化操作数是否完整及目标是否可写。旧版直接绑定还要核对引用类型、主键、路径和字段类型。
     *
     * @param errors 累计的发布阻断原因
     * @param section 用于定位问题的输入或输出字段说明
     * @param fieldName 模型声明的原始字段名
     * @param fieldLabel 控制台展示的字段标签
     * @param fieldType 模型字段声明的类型
     * @param varId 与引用类型配套的稳定资源主键
     * @param refType 引用指向的资源类型
     * @param scriptName 字段读写时的脚本路径
     * @param operandJson 需要核验的操作数JSON
     * @param writableTarget 是否要求可接收写回值的目标
     */
    private void validateFieldBinding(List<String> errors, String section, String fieldName, String fieldLabel,
                                      String fieldType, Long varId, String refType, String scriptName, String operandJson,
                                      boolean writableTarget) {
        String displayName = fieldLabel != null && !fieldLabel.trim().isEmpty() ? fieldLabel : fieldName;
        if (operandJson != null && !operandJson.trim().isEmpty()) {
            try {
                com.alibaba.fastjson.JSONObject operand = com.alibaba.fastjson.JSON.parseObject(operandJson);
                String kind = operand.getString("kind");
                if ("PATH".equals(kind)) {
                    if (Boolean.FALSE.equals(operand.getBoolean("resolved"))
                            && operand.getLong("refId") == null) {
                        errors.add(section + "「" + displayName + "」路径未解析到可用字段");
                    }
                    return;
                }
                if (!writableTarget && ("FUNCTION".equals(kind) || "LITERAL".equals(kind))) return;
                if ("REFERENCE".equals(kind) && operand.getLong("refId") != null && operand.getString("refType") != null) {
                    String operandRefType = operand.getString("refType").toUpperCase();
                    if (!writableTarget || "VARIABLE".equals(operandRefType)
                            || "DATA_OBJECT".equals(operandRefType) || "DATA_FIELD".equals(operandRefType)) return;
                }
                errors.add(section + "「" + displayName + "」Operand 配置不完整");
                return;
            } catch (Exception e) {
                errors.add(section + "「" + displayName + "」Operand JSON 无效");
                return;
            }
        }
        if (varId == null || refType == null || refType.trim().isEmpty() || scriptName == null || scriptName.trim().isEmpty()) {
            errors.add(section + "「" + displayName + "」未完整关联变量");
            return;
        }
        String actualType = resolveRefVarType(refType, varId);
        if (actualType == null || actualType.trim().isEmpty()) {
            errors.add(section + "「" + displayName + "」关联资源不存在");
            return;
        }
        if (!isTypeCompatible(fieldType, actualType)) {
            errors.add(section + "「" + displayName + "」类型不匹配，模型字段为 " + normalizeType(fieldType) + "，关联字段为 " + normalizeType(actualType));
        }
    }

    /**
     * 对非空的来源或目标操作数解析 JSON 并汇集引用问题。
     *
     * @param errors 累计的发布阻断原因
     * @param model 本次处理的模型及其配置
     * @param section 用于定位问题的输入或输出字段说明
     * @param operandJson 需要核验的操作数JSON
     */
    private void validateOperandReferences(List<String> errors, RuleModel model,
                                           String section, String operandJson) {
        if (operandJson == null || operandJson.trim().isEmpty()) return;
        try {
            inspectOperandReferences(errors, model, section,
                    com.alibaba.fastjson.JSON.parseObject(operandJson));
        } catch (RuntimeException error) {
            // JSON completeness is reported by validateFieldBinding/validateTransformOperand.
        }
    }

    /**
     * 沿嵌套对象和数组检查操作数中的引用，按资源类型与主键验证所属范围。
     *
     * @param errors 累计的发布阻断原因
     * @param model 本次处理的模型及其配置
     * @param section 用于定位问题的输入或输出字段说明
     * @param node 当前递归访问的操作数节点
     */
    private void inspectOperandReferences(List<String> errors, RuleModel model,
                                          String section, Object node) {
        if (node instanceof com.alibaba.fastjson.JSONObject object) {
            String kind = object.getString("kind");
            if (("REFERENCE".equals(kind) || "PATH".equals(kind))
                    && object.getLong("refId") != null) {
                validateReferenceScope(errors, model, section,
                        object.getString("refType"), object.getLong("refId"));
            }
            for (Object value : object.values()) inspectOperandReferences(errors, model, section, value);
        } else if (node instanceof com.alibaba.fastjson.JSONArray array) {
            for (Object value : array) inspectOperandReferences(errors, model, section, value);
        }
    }

    /**
     * 读取引用资源的真实归属，模型输出还需追溯所属模型，拒绝跨越当前模型作用范围的引用。
     *
     * @param errors 累计的发布阻断原因
     * @param model 本次处理的模型及其配置
     * @param section 用于定位问题的输入或输出字段说明
     * @param refType 引用指向的资源类型
     * @param refId 被引用资源的稳定主键
     */
    private void validateReferenceScope(List<String> errors, RuleModel model,
                                        String section, String refType, Long refId) {
        if (refId == null || refType == null || refType.trim().isEmpty()) return;
        String normalized = refType.trim().toUpperCase(Locale.ROOT);
        if ("DATA_FIELD".equals(normalized)) normalized = "DATA_OBJECT";
        String targetScope = null;
        Long targetProjectId = null;
        if ("VARIABLE".equals(normalized) || "CONSTANT".equals(normalized)) {
            RuleVariable target = variableMapper.selectById(refId);
            if (target == null) {
                errors.add(section + "引用资源不存在：" + refType + ":" + refId);
                return;
            }
            targetScope = target.getScope(); targetProjectId = target.getProjectId();
        } else if ("DATA_OBJECT".equals(normalized)) {
            RuleDataObjectField target = dataObjectFieldMapper.selectById(refId);
            if (target == null) {
                errors.add(section + "引用资源不存在：" + refType + ":" + refId);
                return;
            }
            targetScope = target.getScope(); targetProjectId = target.getProjectId();
        } else if ("MODEL".equals(normalized)) {
            RuleModel target = modelMapper.selectById(refId);
            if (target == null) {
                errors.add(section + "引用资源不存在：" + refType + ":" + refId);
                return;
            }
            targetScope = target.getScope(); targetProjectId = target.getProjectId();
        } else if ("MODEL_OUTPUT".equals(normalized)) {
            // 新导入模型的原始输出尚未分配主键，只能引用同一快照内真实存在的输出位置。
            if ("输出字段".equals(section) && refId<0 && model.getOutputFields()!=null
                    && refId>=-model.getOutputFields().size()) return;
            RuleModelOutputField output = outputFieldMapper.selectById(refId);
            RuleModel target = output == null ? null : modelMapper.selectById(output.getModelId());
            if (target == null) {
                errors.add(section + "引用模型输出不存在：" + refType + ":" + refId);
                return;
            }
            targetScope = target.getScope(); targetProjectId = target.getProjectId();
        } else {
            return;
        }
        boolean targetGlobal = SCOPE_GLOBAL.equalsIgnoreCase(targetScope)
                || targetProjectId == null || targetProjectId <= 0;
        boolean modelGlobal = model == null || SCOPE_GLOBAL.equalsIgnoreCase(model.getScope())
                || model.getProjectId() == null || model.getProjectId() <= 0;
        boolean sameProject = model != null && Objects.equals(model.getProjectId(), targetProjectId);
        if ((modelGlobal && !targetGlobal) || (!modelGlobal && !targetGlobal && !sameProject)) {
            errors.add(section + "引用了不属于当前模型作用域的资源：" + refType + ":" + refId);
        }
    }

    /**
     * 根据声明的引用类型选择变量、对象字段或模型的查询路径。
     *
     * @param refType 引用指向的资源类型
     * @param varId 与引用类型配套的稳定资源主键
     * @return 真实资源的类型，无法解析时为空
     */
    private String resolveRefVarType(String refType, Long varId) {
        if (varId == null || refType == null) return null;
        String normalized = refType.trim().toUpperCase();
        if ("VARIABLE".equals(normalized) || "CONSTANT".equals(normalized)) {
            RuleVariable variable = variableMapper.selectById(varId);
            return variable == null ? null : variable.getVarType();
        }
        if ("DATA_OBJECT".equals(normalized) || "DATA_FIELD".equals(normalized)) {
            RuleDataObjectField field = dataObjectFieldMapper.selectById(varId);
            return field == null ? null : field.getVarType();
        }
        if ("MODEL".equals(normalized)) {
            RuleModel model = modelMapper.selectById(varId);
            return model == null ? null : "MODEL";
        }
        return null;
    }

    /**
     * 比较字段声明和绑定类型，兼容数值族、枚举文本、对象映射及数组列表，缺少类型时沿用旧配置的宽松判断。
     *
     * @param fieldType 模型字段声明的类型
     * @param actualType 被引用资源声明的类型
     * @return 两侧是否允许直接绑定
     */
    private boolean isTypeCompatible(String fieldType, String actualType) {
        String expected = normalizeType(fieldType);
        String actual = normalizeType(actualType);
        if (expected.isEmpty() || actual.isEmpty()) return true;
        if (expected.equals(actual)) return true;
        if (isNumericType(expected) && isNumericType(actual)) return true;
        if ("PROBABILITY".equals(expected) && isNumericType(actual)) return true;
        if ("ENUM".equals(expected) && ("STRING".equals(actual) || "ENUM".equals(actual))) return true;
        if ("STRING".equals(expected) && "ENUM".equals(actual)) return true;
        if ("OBJECT".equals(expected) && "MAP".equals(actual)) return true;
        if ("MAP".equals(expected) && "OBJECT".equals(actual)) return true;
        if ("LIST".equals(expected) && "ARRAY".equals(actual)) return true;
        if ("ARRAY".equals(expected) && "LIST".equals(actual)) return true;
        return false;
    }

    /**
     * 判断模型绑定是否可采用通用数值兼容规则。
     *
     * @param type 待核对的变量类型码
     * @return 类型是否属于受支持的数值集合
     */
    private boolean isNumericType(String type) {
        return "NUMBER".equals(type) || "INTEGER".equals(type) || "INT".equals(type)
                || "LONG".equals(type) || "DOUBLE".equals(type) || "FLOAT".equals(type)
                || "DECIMAL".equals(type);
    }

    /**
     * 比较前统一类型码的空白和大小写，仅用于类型判断。
     *
     * @param type 待核对的变量类型码
     * @return 大写类型码，空值返回空串
     */
    private String normalizeType(String type) {
        return type == null ? "" : type.trim().toUpperCase();
    }

    /**
     * 通过 PMML 执行器评估模型，未单独提供快照函数时使用空目录。
     *
     * @param model 本次处理的模型及其配置
     * @param params 本次调用的模型输入及可用上下文
     * @return 带转换结果的预测响应
     */
    private Map<String, Object> executePmml(RuleModel model, Map<String, Object> params) {
        return executePmml(model, params, Collections.emptyMap());
    }

    /**
     * 在 PMML 预测和字段转换阶段共用原始参数映射，并传递冻结函数。
     *
     * @param model 本次处理的模型及其配置
     * @param params 本次调用的模型输入及可用上下文
     * @param functions 按稳定主键索引的冻结函数实现
     * @return 指定函数环境下的预测结果
     */
    private Map<String, Object> executePmml(RuleModel model, Map<String, Object> params,
                                            Map<Long, RuleFunction> functions) {
        return executePmml(model, params, params, functions);
    }

    /**
     * 按已核验的 PMML 文件执行预测，使用原始上下文完成结果转换，保留模型身份、耗时与失败诊断。
     *
     * @param model 本次处理的模型及其配置
     * @param params 本次调用的模型输入及可用上下文
     * @param transformContext 保留来源引用及执行输入的转换上下文
     * @param functions 按稳定主键索引的冻结函数实现
     * @return 包含实际输入和输出或失败信息的执行记录
     */
    private Map<String, Object> executePmml(RuleModel model, Map<String, Object> params,
                                            Map<String, Object> transformContext,
                                            Map<Long, RuleFunction> functions) {
        long startTime = System.currentTimeMillis();
        Map<String, Object> result = new HashMap<>();
        result.put("modelCode", model.getModelCode());
        result.put("modelFormat", "PMML");
        result.put("version", model.getCurrentVersion());
        result.put("modelDigest", model.getModelDigest());
        result.put("configurationDigest", modelConfigurationDigest(model));

        try {
            Map<String, Object> rawOutputs = pmmlExecutor.evaluateBytes(modelBytes(model), params);
            Map<String, Object> outputs = applyOutputTransforms(
                    model, transformContext, rawOutputs, functions);
            result.put("success", true);
            result.put("outputs", outputs);
            result.put("inputParams", params);
            result.put("executeTimeMs", System.currentTimeMillis() - startTime);
        } catch (RuntimeException e) {
            String errMsg = e.getMessage();
            if (errMsg == null || errMsg.isEmpty()) errMsg = e.toString();
            result.put("success", false);
            result.put("error", "PMML 执行失败: " + errMsg);
            markCapacityFailure(result, e);
            result.put("inputParams", params);
            result.put("executeTimeMs", System.currentTimeMillis() - startTime);
        }

        return result;
    }

    /**
     * 为执行日志生成配置指纹，便于区分同一原件的不同执行参数。
     *
     * @param model 本次处理的模型及其配置
     * @return 模型配置原文的 SHA-256 摘要，未配置时为空
     */
    private String modelConfigurationDigest(RuleModel model) {
        return model == null || model.getModelConfig() == null
                ? null : com.hengshucredit.rule.server.artifact.Sha256Digests.text(model.getModelConfig());
    }

    /**
     * 不显式指定冻结函数时按当前模型的出参映射进行转换。
     *
     * @param model 本次处理的模型及其配置
     * @param params 本次调用的模型输入及可用上下文
     * @param rawOutputs 执行器直接返回的原始字段
     * @return 保留未转换字段的业务输出
     */
    private Map<String, Object> applyOutputTransforms(RuleModel model, Map<String, Object> params,
                                                       Map<String, Object> rawOutputs) {
        return applyOutputTransforms(model, params, rawOutputs, Collections.emptyMap());
    }

    /**
     * 先用原始结果建立稳定主键引用，再逐字段解析转换函数和实参。冻结输入缺少指定函数时拒绝改用当前实现。
     *
     * @param model 本次处理的模型及其配置
     * @param params 本次调用的模型输入及可用上下文
     * @param rawOutputs 执行器直接返回的原始字段
     * @param functions 按稳定主键索引的冻结函数实现
     * @return 独立的结果映射，Python 未返回的可选字段保持缺失
     */
    private Map<String, Object> applyOutputTransforms(RuleModel model, Map<String, Object> params,
                                                       Map<String, Object> rawOutputs,
                                                       Map<Long, RuleFunction> functions) {
        Map<String, Object> original = rawOutputs == null ? Collections.emptyMap() : new LinkedHashMap<>(rawOutputs);
        Map<String, Object> transformed = new LinkedHashMap<>(original);
        if (model == null || model.getId() == null) return transformed;
        Map<String, Object> context = params == null ? new LinkedHashMap<>() : new LinkedHashMap<>(params);
        if (model.getModelCode() != null && !model.getModelCode().trim().isEmpty()) {
            context.put(model.getModelCode(), original);
        }
        Map<String, Object> referenceValues = params instanceof BoundModelInputs bound
                ? new LinkedHashMap<>(bound.references()) : model.getOutputFields() == null
                ? new LinkedHashMap<>(referenceValues(referenceProjectId(model), context))
                : new LinkedHashMap<>();
        List<RuleModelOutputField> outputFields = model.getOutputFields() == null
                ? listOutputFields(model.getId()) : model.getOutputFields();
        for (RuleModelOutputField field : outputFields) {
            if (ModelFileFormat.PYTHON.equals(model.getModelFormat()) && !original.containsKey(field.getFieldName())) continue;
            Object rawValue = original.get(outputKey(field, original));
            OperandValueResolver.write(field.getTargetOperand(), context, rawValue,
                    params instanceof BoundModelInputs bound ? bound.referencePaths() : null);
            if (field.getId() != null) referenceValues.put("MODEL_OUTPUT:" + field.getId(), rawValue);
            if (field.getVarId() != null && field.getRefType() != null && !field.getRefType().trim().isEmpty()) {
                referenceValues.put(field.getRefType().trim().toUpperCase() + ":" + field.getVarId(), rawValue);
            }
        }
        for (RuleModelOutputField field : outputFields) {
            if (ModelFileFormat.PYTHON.equals(model.getModelFormat()) && !original.containsKey(field.getFieldName())) continue;
            String transformJson = field.getTransformOperand();
            if (transformJson == null || transformJson.trim().isEmpty()) continue;
            com.alibaba.fastjson.JSONObject transform = com.alibaba.fastjson.JSON.parseObject(transformJson);
            Long functionId = transform.getLong("functionId");
            if (functionId == null) {
                throw new IllegalArgumentException("模型输出字段 " + field.getFieldName() + " 的转换函数缺少 functionId");
            }
            String outputKey = outputKey(field, original);
            if (com.hengshucredit.rule.core.compiler.OperandVersion.fixedVersionId(transform) != null) {
                transformed.put(outputKey, OperandValueResolver.resolve(transform, context, referenceValues,
                        (id, code, values) -> invokeOperandFunction(id, code, values, functions)));
                continue;
            }
            List<Object> args = new ArrayList<>();
            com.alibaba.fastjson.JSONArray operands = transform.getJSONArray("args");
            if (operands != null) {
                for (int i = 0; i < operands.size(); i++) {
                    com.alibaba.fastjson.JSONObject operand = operands.getJSONObject(i);
                    if (operand == null) {
                        throw new IllegalArgumentException("模型输出字段 " + field.getFieldName() + " 的转换参数 " + (i + 1) + " 未配置");
                    }
                    args.add(OperandValueResolver.resolve(
                            operand, context, referenceValues,
                            (id, code, values) -> invokeOperandFunction(id, code, values, functions)));
                }
            }
            RuleFunction frozen = functions == null ? null : functions.get(functionId);
            if (frozen == null && params instanceof BoundModelInputs bound && bound.frozen()) {
                throw new IllegalArgumentException("模型输出转换函数不在执行快照中: " + functionId);
            }
            transformed.put(outputKey, frozen == null
                    ? ruleFunctionService.invoke(functionId, args)
                    : ruleFunctionService.invokeSnapshot(frozen, args));
        }
        return transformed;
    }

    /**
     * 按项目可见字段路径解析操作数读取的稳定引用。
     *
     * @param projectId 业务所属项目主键，空值表示全局
     * @param values 本次模型转换的字段上下文
     * @return 按资源类型和主键索引的实际取值
     */
    private Map<String, Object> referenceValues(Long projectId, Map<String, Object> values) {
        if (variableService == null) return Collections.emptyMap();
        return OperandValueResolver.buildReferenceValues(
                variableService.buildRefScriptNameMap(projectId), values,
                variableService.buildRefConstantValueMap(projectId));
    }

    /**
     * 确定模型的依赖查询范围，防止全局模型带入项目字段。
     *
     * @param model 本次处理的模型及其配置
     * @return 项目级模型返回真实项目主键，全局模型为空
     */
    private Long referenceProjectId(RuleModel model) {
        return model != null && SCOPE_PROJECT.equals(model.getScope()) ? model.getProjectId() : null;
    }

    /**
     * 在没有冻结实现目录的路径中调用字段操作数引用的函数。
     *
     * @param functionId 函数的稳定主键
     * @param functionCode 用于内置函数分派的编码
     * @param args 按签名顺序求值后的实参
     * @return 该次函数调用的结果
     */
    private Object invokeOperandFunction(Long functionId, String functionCode, List<Object> args) {
        return invokeOperandFunction(functionId, functionCode, args, Collections.emptyMap());
    }

    /**
     * 优先执行按主键冻结的函数实现，其余交给内置函数或函数服务解析。
     *
     * @param functionId 函数的稳定主键
     * @param functionCode 用于内置函数分派的编码
     * @param args 按签名顺序求值后的实参
     * @param functions 按稳定主键索引的冻结函数实现
     * @return 按传入实参求得的操作数值
     */
    private Object invokeOperandFunction(Long functionId, String functionCode, List<Object> args,
                                         Map<Long, RuleFunction> functions) {
        RuleFunction frozen = functions == null ? null : functions.get(functionId);
        if (frozen != null) {
            return ruleFunctionService.invokeSnapshot(frozen, args);
        }
        return ruleFunctionService == null
                ? BuiltinFunctionInvoker.invoke(functionCode, args)
                : ruleFunctionService.invoke(functionId, args);
    }

    /**
     * 依据快照中的入参绑定和已保存脚本路径建立取值索引，避免查询当前字段名称。
     *
     * @param inputFields 已解析的输入字段
     * @param values 模型调用实际提供的输入字段
     * @return 稳定引用键对应的快照输入值
     */
    private Map<String, Object> snapshotReferenceValues(List<RuleModelInputField> inputFields,
                                                        Map<String, Object> values) {
        Map<String, String> references = new LinkedHashMap<>();
        for (RuleModelInputField field : inputFields == null
                ? Collections.<RuleModelInputField>emptyList() : inputFields) {
            if (field.getVarId() == null || field.getRefType() == null) continue;
            String sourceName = null;
            if (field.getSourceOperand() != null && !field.getSourceOperand().isBlank()) {
                try {
                    com.alibaba.fastjson.JSONObject operand = com.alibaba.fastjson.JSON
                            .parseObject(field.getSourceOperand());
                    sourceName = firstText(operand.getString("code"),
                            operand.getString("value"), operand.getString("path"));
                } catch (RuntimeException ignored) {
                    // 发布前校验会报告非法 Operand；运行时不猜测名称。
                }
            }
            if (sourceName == null) sourceName = firstText(field.getScriptName(), field.getFieldName());
            if (sourceName != null) {
                references.put(field.getRefType().trim().toUpperCase() + ":" + field.getVarId(), sourceName);
            }
        }
        return OperandValueResolver.buildReferenceValues(references,
                values == null ? Collections.emptyMap() : values, Collections.emptyMap());
    }

    /**
     * 在多个来源中选取首个可用的原始字段文本。
     *
     * @param values 按优先级排列的候选文本
     * @return 首个非空白值，无有效项时为空
     */
    private String firstText(String... values) {
        if (values == null) return null;
        for (String value : values) {
            if (value != null && !value.isBlank()) return value;
        }
        return null;
    }

    /**
     * 依次尝试字段名、脚本名和特征名定位实际输出，缺失时要求至少有可写入的字段或脚本名称。
     *
     * @param field 模型输出字段定义
     * @param outputs 原始预测结果
     * @return 本次出参转换要读取或写入的键
     */
    private String outputKey(RuleModelOutputField field, Map<String, Object> outputs) {
        if (field.getFieldName() != null && outputs.containsKey(field.getFieldName())) return field.getFieldName();
        if (field.getScriptName() != null && outputs.containsKey(field.getScriptName())) return field.getScriptName();
        if (field.getFeatureName() != null && outputs.containsKey(field.getFeatureName())) return field.getFeatureName();
        if (field.getFieldName() != null && !field.getFieldName().trim().isEmpty()) return field.getFieldName();
        if (field.getScriptName() != null && !field.getScriptName().trim().isEmpty()) return field.getScriptName();
        throw new IllegalArgumentException("模型输出字段缺少可写名称");
    }

    /**
     * 复核输入体积后保存当前模型测试参数，Python 样例通过专有加密路径写入。
     *
     * @param modelId 模型主键
     * @param testParams 可选的测试输入及预期JSON
     */
    public void saveTestParams(Long modelId, String testParams) {
        validateTestParamsSize(testParams);
        RuleModel model = modelMapper.selectById(modelId);
        if (model == null) {
            throw new IllegalArgumentException("模型不存在");
        }
        JSONObject config;
        if (model.getModelConfig() != null && !model.getModelConfig().isEmpty()) {
            try {
                config = com.alibaba.fastjson.JSON.parseObject(model.getModelConfig());
            } catch (Exception e) {
                config = new JSONObject();
            }
        } else {
            config = new JSONObject();
        }
        storeTestSample(model,config,testParams);
        model.setModelConfig(ModelFileFormat.PYTHON.equals(model.getModelFormat()) ? CanonicalJson.write(config) : JSON.toJSONString(config));
        modelMapper.updateById(model);
    }

    /**
     * 按模型格式保存测试样例，Python 样例只保留受保护内容，普通模型记录保存来源。
     *
     * @param model 本次处理的模型及其配置
     * @param config 待原地更新的模型配置
     * @param params 测试样例JSON文本
     */
    public void storeTestSample(RuleModel model,JSONObject config,String params) {
        if (ModelFileFormat.PYTHON.equals(model.getModelFormat())) {
            pythonPrivateData.saveSample(model,config,params);
            return;
        }
        config.put("testParams",params);
        config.put("testParamsSource","SAVED");
    }

    /**
     * 读取当前模型保存的测试输入，Python 私有样例须具备全局代码管理权限。
     *
     * @param modelId 模型主键
     * @return 样例 JSON 文本，缺少配置或无权读取私有样例时为空
     */
    public String getTestParams(Long modelId) {
        RuleModel model = modelMapper.selectById(modelId);
        if (model == null) {
            throw new IllegalArgumentException("模型不存在");
        }
        if (model.getModelConfig() == null || model.getModelConfig().isEmpty()) {
            return null;
        }
        if (ModelFileFormat.PYTHON.equals(model.getModelFormat())) {
            var scope = modelProjects == null ? null : modelProjects.current();
            if (scope == null || !scope.globalCan("model:python-code")) return null;
            return pythonPrivateData.sample(model);
        }
        try {
            Map<String, Object> config = com.alibaba.fastjson.JSON.parseObject(model.getModelConfig());
            Object tp = config.get("testParams");
            return tp != null ? tp.toString() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 更新已存在入参的变量绑定、默认值、来源操作数及转换约束，保留所属模型。
     *
     * @param fieldId 模型输入字段主键
     * @param field 提交的入参映射配置
     */
    public void updateInputField(Long fieldId, RuleModelInputField field) {
        RuleModelInputField existing = inputFieldMapper.selectById(fieldId);
        if (existing == null) {
            throw new IllegalArgumentException("输入字段不存在");
        }
        existing.setVarId(field.getVarId());
        existing.setRefType(field.getRefType());
        existing.setScriptName(field.getScriptName());
        existing.setFieldLabel(field.getFieldLabel());
        existing.setFieldType(field.getFieldType());
        existing.setDefaultValue(field.getDefaultValue());
        existing.setSourceOperand(field.getSourceOperand());
        existing.setDefaultOperand(field.getDefaultOperand());
        existing.setTransformType(field.getTransformType());
        existing.setTransformParams(field.getTransformParams());
        existing.setValidValues(field.getValidValues());
        inputFieldMapper.updateById(existing);
    }

    /**
     * 核验转换操作数后更新出参的目标引用、转换规则及历史记录开关。
     *
     * @param fieldId 模型输出字段主键
     * @param field 提交的出参映射配置
     */
    public void updateOutputField(Long fieldId, RuleModelOutputField field) {
        RuleModelOutputField existing = outputFieldMapper.selectById(fieldId);
        if (existing == null) {
            throw new IllegalArgumentException("输出字段不存在");
        }
        RuleModel model = modelMapper.selectById(existing.getModelId());
        String transformError = validateTransformOperand(model, field.getFieldLabel(), existing.getFieldName(), field.getTransformOperand());
        if (transformError != null) throw new IllegalArgumentException(transformError);
        existing.setVarId(field.getVarId());
        existing.setRefType(field.getRefType());
        existing.setScriptName(field.getScriptName());
        existing.setFieldLabel(field.getFieldLabel());
        existing.setFieldType(field.getFieldType());
        existing.setTargetField(field.getTargetField());
        if (field.getRecordResult() != null) existing.setRecordResult(field.getRecordResult());
        existing.setTargetOperand(field.getTargetOperand());
        existing.setTransformOperand(field.getTransformOperand());
        outputFieldMapper.updateById(existing);
    }

    /**
     * 核对输出转换引用的函数、版本与项目，按函数签名检查各参数的路径或资源主键。
     *
     * @param model 本次处理的模型及其配置
     * @param fieldLabel 控制台展示的字段标签
     * @param fieldName 模型声明的原始字段名
     * @param operandJson 需要核验的操作数JSON
     * @return 首个可定位的配置问题，无错误时为空
     */
    private String validateTransformOperand(RuleModel model, String fieldLabel, String fieldName, String operandJson) {
        if (operandJson == null || operandJson.trim().isEmpty()) return null;
        String displayName = fieldLabel != null && !fieldLabel.trim().isEmpty() ? fieldLabel : fieldName;
        final com.alibaba.fastjson.JSONObject operand;
        try {
            operand = com.alibaba.fastjson.JSON.parseObject(operandJson);
        } catch (Exception e) {
            return "输出字段「" + displayName + "」转换 Operand JSON 无效";
        }
        if (!"FUNCTION".equals(operand.getString("kind"))) {
            return "输出字段「" + displayName + "」转换方法必须引用函数";
        }
        Long functionId = operand.getLong("functionId");
        if (functionId == null) {
            return "输出字段「" + displayName + "」转换函数缺少 functionId";
        }
        RuleFunction function;
        try {
            Long versionId = com.hengshucredit.rule.core.compiler.OperandVersion.fixedVersionId(operand);
            if (versionId != null) {
                function = resourceVersions.snapshot(new com.hengshucredit.rule.core.engine.ResourceVersionCall("FUNCTION", functionId, versionId, "", List.of(), null, null, operand.getString("versionSource")),
                        model == null ? null : model.getProjectId()).getJSONObject("payload").toJavaObject(RuleFunction.class);
            } else function = ruleFunctionService == null ? null : ruleFunctionService.getById(functionId);
            if (resourceVersions != null) resourceVersions.validate(operand, model == null ? null : model.getProjectId());
        } catch (IllegalArgumentException error) { return error.getMessage(); }
        if (function == null) {
            return "输出字段「" + displayName + "」引用的转换函数不存在";
        }
        if (!Integer.valueOf(1).equals(function.getStatus())) {
            return "输出字段「" + displayName + "」引用的转换函数已停用";
        }
        if (!functionInModelScope(model, function)) {
            return "输出字段「" + displayName + "」引用的转换函数不在模型作用域内";
        }

        int expectedCount;
        try {
            com.alibaba.fastjson.JSONArray params = function.getParamsJson() == null || function.getParamsJson().trim().isEmpty()
                    ? new com.alibaba.fastjson.JSONArray()
                    : com.alibaba.fastjson.JSON.parseArray(function.getParamsJson());
            expectedCount = params.size();
        } catch (Exception e) {
            return "输出字段「" + displayName + "」引用的转换函数参数定义无效";
        }
        com.alibaba.fastjson.JSONArray args = operand.getJSONArray("args");
        int actualCount = args == null ? 0 : args.size();
        if (actualCount != expectedCount && !(actualCount == 5 && RuleFunctionService.supportsLegacyPdo(function))) {
            return "输出字段「" + displayName + "」转换函数参数数量应为 " + expectedCount + "，实际为 " + actualCount;
        }
        for (int i = 0; i < actualCount; i++) {
            com.alibaba.fastjson.JSONObject arg = args.getJSONObject(i);
            if (arg == null || arg.getString("kind") == null) {
                return "输出字段「" + displayName + "」转换函数参数 " + (i + 1) + " 未配置";
            }
            String kind = arg.getString("kind");
            if ("FUNCTION".equals(kind)) {
                return "输出字段「" + displayName + "」转换函数参数不支持嵌套函数";
            }
            if (!"LITERAL".equals(kind) && !"PATH".equals(kind) && !"REFERENCE".equals(kind)) {
                return "输出字段「" + displayName + "」转换函数参数 " + (i + 1) + " 类型无效";
            }
            if ("PATH".equals(kind) && emptyText(arg.getString("value")) && emptyText(arg.getString("code"))) {
                return "输出字段「" + displayName + "」转换函数路径参数 " + (i + 1) + " 为空";
            }
            if ("REFERENCE".equals(kind) && (arg.getLong("refId") == null || emptyText(arg.getString("refType")))) {
                return "输出字段「" + displayName + "」转换函数引用参数 " + (i + 1) + " 未关联资源 ID";
            }
        }
        return null;
    }

    /**
     * 校验转换函数属于全局或与项目模型归属一致。
     *
     * @param model 本次处理的模型及其配置
     * @param function 候选转换函数
     * @return 当前模型是否可以引用该函数
     */
    private boolean functionInModelScope(RuleModel model, RuleFunction function) {
        if (RuleFunctionService.SCOPE_GLOBAL.equals(function.getScope())) return true;
        return model != null
                && SCOPE_PROJECT.equals(model.getScope())
                && RuleFunctionService.SCOPE_PROJECT.equals(function.getScope())
                && Objects.equals(model.getProjectId(), function.getProjectId());
    }

    /**
     * 解析绑定及转换配置前判断是否提供了实际文本。
     *
     * @param value 待核对文本
     * @return 配置缺失或仅含空白时为真
     */
    private boolean emptyText(String value) {
        return value == null || value.trim().isEmpty();
    }

    /**
     * 将项目模型转为全局前检查新编码与全部上下游引用，并按原状态有条件地更新归属。
     *
     * @param modelId 模型主键
     * @param newModelCode 用户明确填写的全局模型编码
     */
    @Transactional
    public void toGlobal(Long modelId, String newModelCode) {
        RuleModel model = modelMapper.selectById(modelId);
        if (model == null) throw new IllegalArgumentException("模型不存在");
        if (SCOPE_GLOBAL.equals(model.getScope())) {
            throw new IllegalArgumentException("该模型已是全局模型，无需转换");
        }
        if (newModelCode == null || newModelCode.trim().isEmpty()) {
            throw new IllegalArgumentException("请填写新的全局模型编码");
        }
        String trimmedCode = newModelCode.trim();
        if (existsModelCodeConflict(trimmedCode, SCOPE_GLOBAL, null, modelId)) {
            throw new IllegalArgumentException("该编码已被其他全局模型使用");
        }
        validateGlobalDependencies(modelId);

        int updated = modelMapper.update(null, new LambdaUpdateWrapper<RuleModel>()
                .eq(RuleModel::getId, modelId)
                .eq(RuleModel::getScope, SCOPE_PROJECT)
                .set(RuleModel::getScope, SCOPE_GLOBAL)
                .set(RuleModel::getModelCode, trimmedCode)
                .set(RuleModel::getUpdateTime, LocalDateTime.now())
                .set(RuleModel::getProjectId, null)
                .set(RuleModel::getProjectCode, null)
                .set(RuleModel::getProjectName, null));
        if (updated != 1) {
            throw new IllegalArgumentException("模型状态已变化，请刷新后重试");
        }
    }

    /**
     * 逐项核验模型输入输出及其嵌套操作数能否在全局范围继续使用，汇总不符合要求的字段。
     *
     * @param modelId 模型主键
     */
    private void validateGlobalDependencies(Long modelId) {
        Map<String, String> globalRefs = variableService.buildRefScriptNameMap(null);
        Set<String> errors = new LinkedHashSet<>();
        List<RuleModelInputField> inputFields = inputFieldMapper.selectList(
                new LambdaQueryWrapper<RuleModelInputField>()
                        .eq(RuleModelInputField::getModelId, modelId));
        for (RuleModelInputField field : inputFields) {
            String section = fieldSection("输入字段", field.getFieldLabel(), field.getFieldName());
            validateGlobalReference(errors, section, field.getRefType(), field.getVarId(), globalRefs);
            validateGlobalOperand(errors, section, field.getSourceOperand(), globalRefs);
            validateGlobalOperand(errors, section, field.getDefaultOperand(), globalRefs);
        }

        List<RuleModelOutputField> outputFields = outputFieldMapper.selectList(
                new LambdaQueryWrapper<RuleModelOutputField>()
                        .eq(RuleModelOutputField::getModelId, modelId));
        for (RuleModelOutputField field : outputFields) {
            String section = fieldSection("输出字段", field.getFieldLabel(), field.getFieldName());
            validateGlobalReference(errors, section, field.getRefType(), field.getVarId(), globalRefs);
            validateGlobalOperand(errors, section, field.getTargetOperand(), globalRefs);
            validateGlobalOperand(errors, section, field.getTransformOperand(), globalRefs);
        }
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException("模型转全局失败：" + String.join("；", errors));
        }
    }

    /**
     * 解析单个已配置的操作数，作为模型转全局时递归校验的入口。
     *
     * @param errors 累计的发布阻断原因
     * @param section 用于定位问题的输入或输出字段说明
     * @param operandJson 需要核验的操作数JSON
     * @param globalRefs 按类型和主键索引的可用全局字段
     */
    private void validateGlobalOperand(Set<String> errors, String section, String operandJson,
                                       Map<String, String> globalRefs) {
        if (emptyText(operandJson)) return;
        com.alibaba.fastjson.JSONObject operand;
        try {
            operand = com.alibaba.fastjson.JSON.parseObject(operandJson);
        } catch (Exception ignored) {
            // Operand 完整性由保存/发布校验负责；转换这里只检查能明确识别的作用域依赖。
            return;
        }
        inspectGlobalOperand(operand, errors, section, globalRefs);
    }

    /**
     * 遍历复合操作数的子节点，将字段和函数引用分别交给全局范围检查。
     *
     * @param node 当前操作数节点
     * @param errors 累计的发布阻断原因
     * @param section 用于定位问题的输入或输出字段说明
     * @param globalRefs 按类型和主键索引的可用全局字段
     */
    private void inspectGlobalOperand(Object node, Set<String> errors, String section,
                                      Map<String, String> globalRefs) {
        if (node instanceof com.alibaba.fastjson.JSONObject) {
            com.alibaba.fastjson.JSONObject operand = (com.alibaba.fastjson.JSONObject) node;
            String kind = operand.getString("kind");
            if ("REFERENCE".equals(kind) || "PATH".equals(kind)) {
                validateGlobalReference(errors, section, operand.getString("refType"),
                        operand.getLong("refId"), globalRefs);
            }
            if ("FUNCTION".equals(kind)) {
                validateGlobalFunction(errors, section, operand.getLong("functionId"));
            }
            for (Object value : operand.values()) {
                inspectGlobalOperand(value, errors, section, globalRefs);
            }
        } else if (node instanceof com.alibaba.fastjson.JSONArray) {
            for (Object item : (com.alibaba.fastjson.JSONArray) node) {
                inspectGlobalOperand(item, errors, section, globalRefs);
            }
        }
    }

    /**
     * 按类型与主键检查目标资源是否属于可用全局目录，失败时记录字段位置。
     *
     * @param errors 累计的发布阻断原因
     * @param section 用于定位问题的输入或输出字段说明
     * @param refType 引用指向的资源类型
     * @param refId 被引用资源的稳定主键
     * @param globalRefs 按类型和主键索引的可用全局字段
     */
    private void validateGlobalReference(Set<String> errors, String section, String refType, Long refId,
                                         Map<String, String> globalRefs) {
        if (refId == null || emptyText(refType)) return;
        String normalizedType = refType.trim().toUpperCase();
        if ("DATA_FIELD".equals(normalizedType)) normalizedType = "DATA_OBJECT";
        String refKey = normalizedType + ":" + refId;
        if (!globalRefs.containsKey(refKey)) {
            errors.add(section + "引用不是可用的全局资源：" + refKey);
        }
    }

    /**
     * 转全局前确认所引用函数存在且可在全局使用，避免保留项目专属实现。
     *
     * @param errors 累计的发布阻断原因
     * @param section 用于定位问题的输入或输出字段说明
     * @param functionId 函数的稳定主键
     */
    private void validateGlobalFunction(Set<String> errors, String section, Long functionId) {
        if (functionId == null) return;
        RuleFunction function = ruleFunctionService == null ? null : ruleFunctionService.getById(functionId);
        if (function == null || !Integer.valueOf(1).equals(function.getStatus())
                || !RuleFunctionService.SCOPE_GLOBAL.equals(function.getScope())) {
            errors.add(section + "引用不是可用的全局函数：FUNCTION:" + functionId);
        }
    }

    /**
     * 为发布和转全局校验结果构造字段定位前缀，优先使用显示标签。
     *
     * @param section 用于定位问题的输入或输出字段说明
     * @param fieldLabel 控制台展示的字段标签
     * @param fieldName 模型声明的原始字段名
     * @return 带输入或输出方向及字段名称的提示文本
     */
    private String fieldSection(String section, String fieldLabel, String fieldName) {
        String displayName = !emptyText(fieldLabel) ? fieldLabel : fieldName;
        return emptyText(displayName) ? section + "：" : section + "“" + displayName + "”：";
    }

    /**
     * 展示或保存全局模型时清除项目主键、项目编码与名称，避免保留旧项目的归属信息。
     *
     * @param model 本次处理的模型及其配置
     */
    private void normalizeProjectOwnership(RuleModel model) {
        if (model == null || !SCOPE_GLOBAL.equals(model.getScope())) return;
        model.setProjectId(null);
        model.setProjectCode(null);
        model.setProjectName(null);
    }
}
