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
    @Value("${rule-engine.model.max-test-params-bytes:1048576}")
    private long maxTestParamsBytes = 1024L * 1024L;
    @Value("${rule-engine.model.max-concurrent-per-model:8}")
    private int maxConcurrentPerModel = 8;
    private final ConcurrentHashMap<Long, Semaphore> modelExecutionPermits = new ConcurrentHashMap<>();

    /**
     * 检查模型编码是否与现有模型冲突
     * - GLOBAL: 全局唯一
     * - PROJECT: 在指定项目内唯一，且不能与任何全局编码冲突
     * @param excludeId 编辑时排除自身ID
     * @return true=有冲突，false=可用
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
     * 填充模型列表的项目名称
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
     * 填充模型的项目编码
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
     * 上传并解析模型文件
     */
    public RuleModel uploadAndParse(MultipartFile file, Long projectId, String scope,
            String modelCode, String modelName, String modelType, String description,
            String changeLog, String testParams) {
        return uploadAndParse(file, projectId, scope, modelCode, modelName, modelType, description,
                changeLog, testParams, null, null, 0, DEFAULT_EXECUTION_TIMEOUT_MS);
    }

    public RuleModel uploadAndParse(MultipartFile file, Long projectId, String scope,
            String modelCode, String modelName, String modelType, String description,
            String changeLog, String testParams, String onnxTaskType, String onnxConfig) {
        return uploadAndParse(file, projectId, scope, modelCode, modelName, modelType, description,
                changeLog, testParams, onnxTaskType, onnxConfig, 0, DEFAULT_EXECUTION_TIMEOUT_MS);
    }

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
     * 校验并解析上传文件，返回可送审的完整模型快照，不写入业务表。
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
                var staged = pythonUploads.accept(file, limit);
                parsed = pendingPythonFile(pythonConfig, staged.digest(), modelType, testParams);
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

    private ValidatedModelFile pendingPythonFile(String controls, String digest, String type, String sample) {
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
        return new ValidatedModelFile(ModelFileFormat.PYTHON, type, config, List.of(), List.of(), report);
    }

    public void requirePythonManagement() {
        var actor = modelProjects == null ? null : modelProjects.current();
        if (actor == null || actor.userId() == null)
            throw new com.hengshucredit.rule.server.security.ConsoleAccessDeniedException("Python 模型代码操作需要可信管理员身份");
        modelProjects.requirePermission("model:python-code", 0L);
    }

    private PythonRuntimeClient requiredPythonRuntime() {
        if (pythonRuntime == null || !pythonRuntime.enabled()) throw new com.hengshucredit.rule.model.PlatformException(
                com.hengshucredit.rule.model.PlatformCode.SERVICE_UNAVAILABLE, "Python Runtime 未启用或不可用");
        return pythonRuntime;
    }

    /** 治理 DRAFT_CREATE 已插入停用工作区，此时才有可信模型 ID。事务失败将撤回该行。 */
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

    /** 调用者从治理层获取已授权的草稿，并使用其 snapshotDigest 做条件保存。 */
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

    public void verifyPythonReady(RuleModel model) {
        if (model != null && ModelFileFormat.PYTHON.equals(model.getModelFormat())) requiredPythonRuntime().verifyReady(model);
    }

    /** 只切换环境，复用已校验的不可变原件、绑定和私有用例。预热不会改变当前生产投影。 */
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

    public void verifyPythonBinding(RuleModel model) {
        if (model == null || !ModelFileFormat.PYTHON.equals(model.getModelFormat())) return;
        boolean global = SCOPE_GLOBAL.equals(model.getScope()) && (model.getProjectId() == null || model.getProjectId() == 0);
        boolean project = SCOPE_PROJECT.equals(model.getScope()) && model.getProjectId() != null && model.getProjectId() > 0;
        if (!global && !project) throw new IllegalArgumentException("Python 模型的作用范围与所属项目不一致");
        requiredPythonRuntime().verifyBinding(model);
        PythonModelContract.verify(model);
    }

    private String validateModelIdentity(String modelCode, String modelName,
                                         String scope, Long projectId, Long excludeId) {
        return validateModelIdentity(modelCode, modelName, scope, projectId, excludeId, true);
    }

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

    private void validateModelFileSize(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("模型文件不能为空");
        }
        detectFormat(file.getOriginalFilename());
        long limit = maxModelFileBytes > 0 ? maxModelFileBytes : DEFAULT_MAX_MODEL_FILE_BYTES;
        if (file.getSize() > limit) {
            throw new IllegalArgumentException("模型文件不能超过 " + (limit / 1024 / 1024) + " MB");
        }
    }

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

    private ValidatedModelFile validateModelFile(byte[] fileBytes, String fileName,
                                                  String requestedModelType, String testParams,
                                                  String onnxTaskType, String onnxConfig) {
        String modelFormat = detectFormat(fileName);
        if (ModelFileFormat.PYTHON.equals(modelFormat)) throw new IllegalArgumentException("Python 模型应由隔离运行环境完成检查");
        String modelType = requestedModelType == null || requestedModelType.isBlank() ? null : requestedModelType;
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

    private ModelArtifactValidator requiredArtifactValidator() {
        if (modelArtifactValidator == null) {
            throw new IllegalStateException("Model artifact validator is not configured");
        }
        return modelArtifactValidator;
    }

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

    private void validateTestParamsSize(String testParams) {
        if (testParams == null) return;
        long limit = maxTestParamsBytes > 0 ? maxTestParamsBytes : 1024L * 1024L;
        if (testParams.getBytes(StandardCharsets.UTF_8).length > limit) {
            throw new IllegalArgumentException("模型测试参数不能超过 " + (limit / 1024) + " KB");
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> sampleInput(Map<String, Object> sample) {
        if (!sample.containsKey("$input") && !sample.containsKey("$expectedOutput")) return sample;
        Object input = sample.get("$input");
        if (!(input instanceof Map<?, ?>)) {
            throw new IllegalArgumentException("Model sample $input must be an object");
        }
        return (Map<String, Object>) input;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> sampleExpectedOutput(Map<String, Object> sample) {
        Object expected = sample.get("$expectedOutput");
        if (expected == null) return null;
        if (!(expected instanceof Map<?, ?>)) {
            throw new IllegalArgumentException("Model sample $expectedOutput must be an object");
        }
        return (Map<String, Object>) expected;
    }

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

    private boolean sampleValueEquals(Object expected, Object actual) {
        if (expected instanceof Number left && actual instanceof Number right) {
            return new java.math.BigDecimal(left.toString())
                    .compareTo(new java.math.BigDecimal(right.toString())) == 0;
        }
        return java.util.Objects.deepEquals(expected, actual);
    }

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

    private static final class ValidatedModelFile {
        private final String modelFormat;
        private final String modelType;
        private final Map<String, Object> modelConfig;
        private final List<RuleModelInputField> inputFields;
        private final List<RuleModelOutputField> outputFields;
        private final ModelValidationReport validationReport;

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
     * 手动创建模型（不依赖文件上传）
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
     * 更新模型元信息（不包括文件内容和编码/项目等核心字段）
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

    private String safeRuntimeReason(Throwable failure) {
        String reason = failure == null ? null : failure.getMessage();
        if (reason == null || reason.trim().isEmpty()) {
            reason = failure == null ? "未知错误" : failure.getClass().getSimpleName();
        }
        reason = reason.replaceAll("[\\r\\n]+", " ").trim();
        return reason.length() <= 500 ? reason : reason.substring(0, 500);
    }

    /**
     * 删除模型
     */
    public void delete(Long modelId) {
        throw new IllegalArgumentException("Impact analysis token is required before model deletion");
    }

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
     * 校验替换文件并构造完整模型送审快照，不覆盖当前模型。
     */
    public RuleModel buildReplacementSnapshot(
            Long modelId, MultipartFile file, String testParams,
            String onnxTaskType, String onnxConfig,
            String impactToken) {
        return buildReplacementSnapshot(modelId, file, testParams, onnxTaskType, onnxConfig, impactToken, null);
    }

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
                var staged = pythonUploads.accept(file, maxModelFileBytes > 0 ? maxModelFileBytes : DEFAULT_MAX_MODEL_FILE_BYTES);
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
     * 发布模型（创建版本快照）
     */
    @Transactional
    public void publish(Long modelId, String changeLog, String publishBy) {
        publishWithBusinessVersion(modelId, changeLog, publishBy, null);
    }

    @Transactional
    public void publishReusingVersion(Long modelId, Integer businessVersion, String changeLog, String actor) {
        RuleModelVersion anchor = listVersions(modelId).stream()
                .filter(version -> java.util.Objects.equals(version.getDisplayVersion(), businessVersion)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("目标模型业务版本不存在"));
        RuleModelVersion source = getVersionWithContent(modelId, anchor.getVersion());
        // 先验证历史执行包的归属与摘要；修改后的内容另存不可变快照。
        modelVersionTests.executableModel(source);
        publishWithBusinessVersion(modelId, changeLog, actor, businessVersion);
    }

    private void publishWithBusinessVersion(Long modelId, String changeLog, String publishBy, Integer businessVersion) {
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
        if (modelReload != null) modelReload.afterPublication(model.getId(), newVersion);
    }

    /**
     * 下线模型（清除发布版本）
     */
    public void unpublish(Long modelId) {
        throw new IllegalArgumentException("Impact analysis token is required before model offline");
    }

    @Transactional
    public void unpublish(Long modelId, String impactToken) {
        impactAnalysisService.assertCurrent(impactToken, "MODEL", modelId, "OFFLINE");
        RuleModel model = modelMapper.selectById(modelId);
        if (model == null) throw new IllegalArgumentException("模型不存在");

        model.setPublishedVersion(null);
        model.setStatus(0);
        modelMapper.updateById(model);
    }

    public List<RuleModelVersion> listVersions(Long modelId) {
        List<RuleModelVersion> versions = versionMapper.selectList(withoutVersionContent()
                .eq(RuleModelVersion::getModelId, modelId)
                .orderByDesc(RuleModelVersion::getVersion));
        clearVersionContent(versions);
        return versions;
    }

    public RuleModelVersion getVersion(Long modelId, Integer version) {
        RuleModelVersion snapshot = versionMapper.selectOne(withoutVersionContent()
                .eq(RuleModelVersion::getModelId, modelId)
                .eq(RuleModelVersion::getVersion, version));
        if (snapshot != null) { snapshot.setModelContent(null); snapshot.setExecutionSnapshotJson(null); }
        return snapshot;
    }

    private RuleModelVersion getVersionWithContent(Long modelId, Integer version) {
        return versionMapper.selectOne(new LambdaQueryWrapper<RuleModelVersion>()
                .eq(RuleModelVersion::getModelId, modelId)
                .eq(RuleModelVersion::getVersion, version));
    }

    /** 在治理事务内从实际落库的聚合创建版本，包含新生成的输入输出字段ID。 */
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

    private int nextVersionNumber(Long modelId) {
        RuleModelVersion latest = versionMapper.selectOne(withoutVersionContent()
                .eq(RuleModelVersion::getModelId, modelId).orderByDesc(RuleModelVersion::getVersion).last("LIMIT 1"));
        return latest == null ? 1 : Math.addExact(latest.getVersion(), 1);
    }

    public Integer publishedBusinessVersion(Long modelId) {
        RuleModel model = modelMapper.selectById(modelId);
        return model == null ? null : model.getBusinessVersion();
    }

    public Map<String, Object> versionTestContext(Long modelId, Integer version) {
        Map<String, Object> context = modelVersionTests.context(requireTestVersion(modelId, version));
        RuleModel current = modelMapper.selectOne(withoutModelContent().eq(RuleModel::getId, modelId));
        if (current == null || Integer.valueOf(-1).equals(current.getStatus())) throw new IllegalArgumentException("模型已删除，不能执行其历史版本");
        context.put("currentVersion", current.getCurrentVersion());
        return context;
    }

    public Map<String, Object> executeVersion(Long modelId, Integer version, Map<String, Object> params) {
        return modelVersionTests.execute(requireTestVersion(modelId, version), params);
    }

    public RuleModel executableVersion(Long modelId, Integer version) {
        return modelVersionTests.executableModel(requireTestVersion(modelId, version));
    }

    public Map<String, Object> draftTestContext(Long modelId, Long draftId, String actor) {
        var draft = modelDraftTests.load(modelId, draftId, actor);
        if (ModelFileFormat.PYTHON.equals(draft.model().getModelFormat())) requirePythonManagement();
        return modelVersionTests.draftContext(draft);
    }

    public Map<String, Object> executeDraft(Long modelId, Long draftId, String actor, String configurationDigest,
                                           Map<String, Object> params) {
        if (configurationDigest == null || configurationDigest.isBlank())
            throw new IllegalArgumentException("缺少草稿配置摘要，请重新打开测试");
        var draft = modelDraftTests.load(modelId, draftId, actor);
        if (ModelFileFormat.PYTHON.equals(draft.model().getModelFormat())) requirePythonManagement();
        return modelVersionTests.executeDraft(draft, configurationDigest, params);
    }

    private RuleModelVersion requireTestVersion(Long modelId, Integer version) {
        if (version == null || version <= 0) throw new IllegalArgumentException("请选择有效的模型版本");
        RuleModelVersion snapshot = getVersionWithContent(modelId, version);
        if (snapshot == null || !modelId.equals(snapshot.getModelId()) || !version.equals(snapshot.getVersion())) {
            throw new IllegalArgumentException("模型版本不存在或不属于当前模型");
        }
        if (resourceVersions != null) resourceVersions.assertNativeVersionAvailable("MODEL", modelId, snapshot.getBusinessVersion(), snapshot.getId());
        RuleModel model = modelMapper.selectOne(withoutModelContent().eq(RuleModel::getId, modelId));
        if (model == null || Integer.valueOf(-1).equals(model.getStatus())) throw new IllegalArgumentException("模型已删除，不能执行其历史版本");
        return snapshot;
    }

    public void validateSavedTestParams(String testParams) {
        validateTestParamsSize(testParams);
        new RuleTestExpectationService().readJsonObject(testParams, "测试参数");
    }

    /** 调用者与创建审批草稿保持同一事务，行锁防止把旧样例挂到新配置。 */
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

    public void rollbackToVersion(Long modelId, Integer version) {
        throw new IllegalArgumentException("模型版本恢复必须通过审批，不能直接覆盖当前模型");
    }

    /**
     * 构造历史版本恢复审批所需的完整模型快照，不修改当前业务数据。
     */
    public RuleModel buildRestoreSnapshot(Long modelId, Integer version) {
        return buildRestoreSnapshot(modelId, version, false);
    }

    public RuleModel buildRestoreSnapshot(Long modelId, Integer version, boolean preserveFieldIds) {
        RuleModel current = modelMapper.selectOne(withoutModelContent().eq(RuleModel::getId, modelId));
        if (current == null) throw new IllegalArgumentException("模型不存在");
        RuleModelVersion snapshot = getVersionWithContent(modelId, version);
        if (snapshot == null || !modelId.equals(snapshot.getModelId())) throw new IllegalArgumentException("模型版本不存在或不属于当前模型");
        if (resourceVersions != null) resourceVersions.assertNativeVersionAvailable("MODEL", modelId, snapshot.getBusinessVersion(), snapshot.getId());
        return modelVersionTests.restoreModel(snapshot, preserveFieldIds);
    }

    private boolean equalsText(String left, String right) {
        if (left == null) {
            return right == null;
        }
        return left.equals(right);
    }

    /**
     * 分页查询模型列表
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

        if (modelType != null && !modelType.isEmpty()) {
            wrapper.eq(RuleModel::getModelType, modelType);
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
     * 获取模型详情（含字段信息）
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
        model.setModelContent(null);
        return model;
    }

    /**
     * 查询项目下所有模型（非分页，设计器使用）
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
    private LambdaQueryWrapper<RuleModel> modelListProjection() {
        String columns = TableInfoHelper.getTableInfo(RuleModel.class).chooseSelect(field ->
                !Set.of("modelContent", "inputFieldCount", "outputFieldCount").contains(field.getProperty()));
        return new QueryWrapper<RuleModel>().select(columns,
                "(SELECT COUNT(*) FROM rule_model_input_field mi WHERE mi.model_id = rule_model.id) AS input_field_count",
                "(SELECT COUNT(*) FROM rule_model_output_field mo WHERE mo.model_id = rule_model.id) AS output_field_count").lambda();
    }

    private LambdaQueryWrapper<RuleModel> withoutModelContent() {
        return new LambdaQueryWrapper<RuleModel>()
                .select(RuleModel.class, field -> !"modelContent".equals(field.getProperty()));
    }

    private LambdaQueryWrapper<RuleModelVersion> withoutVersionContent() {
        return new LambdaQueryWrapper<RuleModelVersion>()
                .select(RuleModelVersion.class, field -> !"modelContent".equals(field.getProperty())
                        && !"executionSnapshotJson".equals(field.getProperty()));
    }

    private void clearModelContent(List<RuleModel> models) {
        if (models == null) return;
        for (RuleModel model : models) {
            if (model != null) model.setModelContent(null);
        }
    }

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
     * 添加全局模型到项目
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
     * 从项目移除全局模型
     */
    public void removeModelRef(Long modelId, Long projectId) {
        refMapper.delete(new LambdaQueryWrapper<RuleModelRef>()
                .eq(RuleModelRef::getModelId, modelId)
                .eq(RuleModelRef::getProjectId, projectId));
    }

    /**
     * 保存版本快照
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

    private String sampleStatus(String validationReportJson) {
        if (validationReportJson == null || validationReportJson.isBlank()) return null;
        try {
            return com.alibaba.fastjson.JSON.parseObject(validationReportJson).getString("sampleStatus");
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /**
     * 检测模型格式
     */
    private String detectFormat(String fileName) {
        return ModelFileFormat.detect(fileName);
    }

    // ========== PMML 纯 JPMML 实现 ==========

    /**
     * 解析 PMML 文件，全部使用 JPMML 库实现
     * - 入参从顶层 MiningSchema 的 active 字段读取（排除 target）
     * - 出参从顶层 Output 的 OutputField 读取（仅 isFinalResult="true"）
     * - evaluator 仅用于模型类型检测和配置提取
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
     * 从 PMML Model 结构提取入参字段（排除 target）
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
     * 从 PMML Model 结构提取出参字段（仅 isFinalResult=true）
     * 对于 MiningModel 链式模型（modelChain），Output 在最后一个 Segment 中，需要遍历查找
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
     * 从 PMML Model 类名检测模型类型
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
     * 从 evaluator 提取模型配置（verify 后可获取 summary）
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
     * 从 PMML Model 直接提取配置（不依赖 evaluator）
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

    /**
     * PMML 解析结果内部类
     */
    private static class PmmlParseResult {
        private String modelType;
        private String modelFormat;
        private java.util.List<RuleModelInputField> inputFields;
        private java.util.List<RuleModelOutputField> outputFields;
        private java.util.Map<String, Object> modelConfig;

        public String getModelType() { return modelType; }
        public void setModelType(String modelType) { this.modelType = modelType; }
        public String getModelFormat() { return modelFormat; }
        public void setModelFormat(String modelFormat) { this.modelFormat = modelFormat; }
        public java.util.List<RuleModelInputField> getInputFields() { return inputFields; }
        public void setInputFields(java.util.List<RuleModelInputField> inputFields) { this.inputFields = inputFields; }
        public java.util.List<RuleModelOutputField> getOutputFields() { return outputFields; }
        public void setOutputFields(java.util.List<RuleModelOutputField> outputFields) { this.outputFields = outputFields; }
        public java.util.Map<String, Object> getModelConfig() { return modelConfig; }
        public void setModelConfig(java.util.Map<String, Object> modelConfig) { this.modelConfig = modelConfig; }
    }

    // ========== 模型执行 ==========

    /**
     * 执行模型测试
     */
    public List<RuleModelInputField> listInputFields(Long modelId) {
        return inputFieldMapper.selectList(new LambdaQueryWrapper<RuleModelInputField>()
                .eq(RuleModelInputField::getModelId, modelId)
                .and(w -> w.isNull(RuleModelInputField::getStatus).or().eq(RuleModelInputField::getStatus, 1))
                .orderByAsc(RuleModelInputField::getSortOrder)
                .orderByAsc(RuleModelInputField::getId));
    }

    public List<RuleModelOutputField> listOutputFields(Long modelId) {
        return outputFieldMapper.selectList(new LambdaQueryWrapper<RuleModelOutputField>()
                .eq(RuleModelOutputField::getModelId, modelId)
                .orderByAsc(RuleModelOutputField::getSortOrder)
                .orderByAsc(RuleModelOutputField::getId));
    }

    public Map<String, Object> execute(Long modelId, Map<String, Object> params) {
        return execute(modelId, params, false);
    }

    public Map<String, Object> executeManagementTest(Long modelId, Map<String,Object> params) {
        return execute(modelId, params, true);
    }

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

    private static boolean previewInputs(Map<String,Object> params) {
        return params instanceof BoundModelInputs bound && bound.pythonPreview();
    }

    private Map<String, Object> executePython(RuleModel model, Map<String,Object> params, Map<Long,RuleFunction> functions,
                                              int timeoutMs, boolean preview) {
        PythonRuntimeClient runtime = requiredPythonRuntime();
        PythonInferenceTrace trace = params instanceof BoundModelInputs bound ? bound.pythonTrace() : null;
        if (preview) return runtime.withPreview(model, trace, selected -> scorePython(model, params, functions, timeoutMs, selected, trace));
        return scorePython(model, params, functions, timeoutMs, (inputs, budget) -> runtime.infer(model, inputs, budget, trace), trace);
    }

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

    private void validateSupportedFormat(RuleModel model) {
        String format = model == null || model.getModelFormat() == null
                ? "" : model.getModelFormat().trim().toUpperCase(java.util.Locale.ROOT);
        if (!"ONNX".equals(format) && !"PMML".equals(format) && !ModelFileFormat.PYTHON.equals(format)) {
            throw new IllegalArgumentException("不支持的模型格式 "
                    + (format.isEmpty() ? "(empty)" : format) + "，仅支持 ONNX、PMML 和 Python 模型包");
        }
        model.setModelFormat(format);
    }

    private byte[] modelBytes(RuleModel model) {
        return ModelFileStore.bytes(modelFiles, model.getProjectId(), model.getModelFileName(),
                model.getModelFormat(), model.getModelContent(), model.getModelDigest());
    }

    void preloadPmml(byte[] bytes) {
        pmmlExecutor.preload(bytes);
    }

    private int normalizedExecutionTimeout(Integer timeoutMs) {
        int value = timeoutMs == null ? DEFAULT_EXECUTION_TIMEOUT_MS : timeoutMs;
        if (value < MIN_EXECUTION_TIMEOUT_MS || value > MAX_EXECUTION_TIMEOUT_MS) {
            throw new IllegalArgumentException("模型执行超时时间须在 " + MIN_EXECUTION_TIMEOUT_MS
                    + " 至 " + MAX_EXECUTION_TIMEOUT_MS + " 毫秒之间");
        }
        return value;
    }

    private int normalizedPreload(Integer preloadOnStartup) {
        int value = preloadOnStartup == null ? 0 : preloadOnStartup;
        if (value != 0 && value != 1) {
            throw new IllegalArgumentException("启动预加载配置只能为 0 或 1");
        }
        return value;
    }

    private Map<String, Object> executeOnnx(RuleModel model, Map<String, Object> params) {
        return executeOnnx(model, params, Collections.emptyMap());
    }

    private Map<String, Object> executeOnnx(RuleModel model, Map<String, Object> params,
                                            Map<Long, RuleFunction> functions) {
        return executeOnnx(model, params, params, functions);
    }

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

    private void markCapacityFailure(Map<String, Object> result, RuntimeException error) {
        ExecutionCapacityException capacity = ExecutionCapacityException.find(error);
        if (capacity == null) return;
        result.put("executionStatus", "THROTTLED");
        result.put("capacityResource", capacity.getResource().name());
        result.put("retryAfterMs", ExecutionCapacityException.RETRY_AFTER_MS);
    }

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

    /** 预检使用提交快照，发布落库后也复用同一套校验，避免批准时才发现缺失绑定。 */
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

    private boolean isNumericType(String type) {
        return "NUMBER".equals(type) || "INTEGER".equals(type) || "INT".equals(type)
                || "LONG".equals(type) || "DOUBLE".equals(type) || "FLOAT".equals(type)
                || "DECIMAL".equals(type);
    }

    private String normalizeType(String type) {
        return type == null ? "" : type.trim().toUpperCase();
    }

    /**
     * 执行 PMML 模型预测，通过 PMMLModelExecutor 实现
     */
    private Map<String, Object> executePmml(RuleModel model, Map<String, Object> params) {
        return executePmml(model, params, Collections.emptyMap());
    }

    private Map<String, Object> executePmml(RuleModel model, Map<String, Object> params,
                                            Map<Long, RuleFunction> functions) {
        return executePmml(model, params, params, functions);
    }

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

    private String modelConfigurationDigest(RuleModel model) {
        return model == null || model.getModelConfig() == null
                ? null : com.hengshucredit.rule.server.artifact.Sha256Digests.text(model.getModelConfig());
    }

    private Map<String, Object> applyOutputTransforms(RuleModel model, Map<String, Object> params,
                                                       Map<String, Object> rawOutputs) {
        return applyOutputTransforms(model, params, rawOutputs, Collections.emptyMap());
    }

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

    private Map<String, Object> referenceValues(Long projectId, Map<String, Object> values) {
        if (variableService == null) return Collections.emptyMap();
        return OperandValueResolver.buildReferenceValues(
                variableService.buildRefScriptNameMap(projectId), values,
                variableService.buildRefConstantValueMap(projectId));
    }

    private Long referenceProjectId(RuleModel model) {
        return model != null && SCOPE_PROJECT.equals(model.getScope()) ? model.getProjectId() : null;
    }

    private Object invokeOperandFunction(Long functionId, String functionCode, List<Object> args) {
        return invokeOperandFunction(functionId, functionCode, args, Collections.emptyMap());
    }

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

    private String firstText(String... values) {
        if (values == null) return null;
        for (String value : values) {
            if (value != null && !value.isBlank()) return value;
        }
        return null;
    }

    private String outputKey(RuleModelOutputField field, Map<String, Object> outputs) {
        if (field.getFieldName() != null && outputs.containsKey(field.getFieldName())) return field.getFieldName();
        if (field.getScriptName() != null && outputs.containsKey(field.getScriptName())) return field.getScriptName();
        if (field.getFeatureName() != null && outputs.containsKey(field.getFeatureName())) return field.getFeatureName();
        if (field.getFieldName() != null && !field.getFieldName().trim().isEmpty()) return field.getFieldName();
        if (field.getScriptName() != null && !field.getScriptName().trim().isEmpty()) return field.getScriptName();
        throw new IllegalArgumentException("模型输出字段缺少可写名称");
    }

    /**
     * 保存模型的测试参数（JSON）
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

    public void storeTestSample(RuleModel model,JSONObject config,String params) {
        if (ModelFileFormat.PYTHON.equals(model.getModelFormat())) {
            pythonPrivateData.saveSample(model,config,params);
            return;
        }
        config.put("testParams",params);
        config.put("testParamsSource","SAVED");
    }

    /**
     * 获取模型的测试参数（JSON）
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
     * 更新模型输入字段（关联变量映射）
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
     * 更新模型输出字段（关联变量映射）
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

    private boolean functionInModelScope(RuleModel model, RuleFunction function) {
        if (RuleFunctionService.SCOPE_GLOBAL.equals(function.getScope())) return true;
        return model != null
                && SCOPE_PROJECT.equals(model.getScope())
                && RuleFunctionService.SCOPE_PROJECT.equals(function.getScope())
                && Objects.equals(model.getProjectId(), function.getProjectId());
    }

    private boolean emptyText(String value) {
        return value == null || value.trim().isEmpty();
    }

    /**
     * 将项目级模型转为全局模型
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

    private void validateGlobalFunction(Set<String> errors, String section, Long functionId) {
        if (functionId == null) return;
        RuleFunction function = ruleFunctionService == null ? null : ruleFunctionService.getById(functionId);
        if (function == null || !Integer.valueOf(1).equals(function.getStatus())
                || !RuleFunctionService.SCOPE_GLOBAL.equals(function.getScope())) {
            errors.add(section + "引用不是可用的全局函数：FUNCTION:" + functionId);
        }
    }

    private String fieldSection(String section, String fieldLabel, String fieldName) {
        String displayName = !emptyText(fieldLabel) ? fieldLabel : fieldName;
        return emptyText(displayName) ? section + "：" : section + "“" + displayName + "”：";
    }

    private void normalizeProjectOwnership(RuleModel model) {
        if (model == null || !SCOPE_GLOBAL.equals(model.getScope())) return;
        model.setProjectId(null);
        model.setProjectCode(null);
        model.setProjectName(null);
    }
}
