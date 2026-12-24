package com.hengshucredit.rule.server.transfer;

import com.hengshucredit.rule.server.service.ModelFileStore;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.governance.GovernedResourceAdapter;
import com.hengshucredit.rule.server.governance.GovernedResourceAdapterRegistry;
import com.hengshucredit.rule.server.governance.ResourceDependencyRef;
import com.hengshucredit.rule.server.governance.ResourceSnapshot;
import com.hengshucredit.rule.server.governance.GovernanceSecretCodec;
import com.hengshucredit.rule.server.governance.DataObjectGovernanceReferences;
import com.hengshucredit.rule.model.entity.GovernedResource;
import com.hengshucredit.rule.model.entity.GovernedResourceVersion;
import com.hengshucredit.rule.server.mapper.GovernedResourceMapper;
import com.hengshucredit.rule.server.mapper.GovernedResourceVersionMapper;
import com.hengshucredit.rule.server.mapper.RuleVersionBindingMapper;
import com.hengshucredit.rule.server.mapper.RuleDefinitionVersionMapper;
import com.hengshucredit.rule.model.entity.RuleVersionBinding;
import com.hengshucredit.rule.model.entity.RuleDefinitionVersion;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 按请求生成跨环境配置包。任务入口流式写入 ZIP，同步入口返回字节数组。
 * 名单记录、执行日志、账单和访问凭据永远不进入配置包。
 */
@Service
public class OfflineResourceTransferService {
    @Resource private ModelFileStore modelFiles;
    @Resource private TransferPythonModel pythonModels;
    @Resource private TransferSftpFiles sftpFiles;
    @Resource private TransferEnvironment environments;
    @Resource private com.hengshucredit.rule.server.security.ConsoleResourceAccess consoleResources;
    @Resource
    private com.hengshucredit.rule.server.security.ConsoleAccessGuard accessGuard;
    private static final Set<String> JSON_FIELDS = Set.of(
            "sourceConfig", "authApiConfig", "headerConfig", "queryConfig",
            "requestMapping", "responseMapping", "bodyTemplate", "asyncPollConfig",
            "asyncCallbackConfig", "conditionConfig", "inputFields", "outputFields", "modelJson");
    private static final Set<TransferResourceType> DATA_FREE_TYPES = Set.of(
            TransferResourceType.LIST_LIBRARY);

    @Resource
    private GovernedResourceAdapterRegistry adapterRegistry;
    @Resource
    private GovernedResourceMapper governedResourceMapper;
    @Resource
    private GovernedResourceVersionMapper governedResourceVersionMapper;
    @Resource
    private GovernanceSecretCodec secretCodec;
    @Resource private TransferPageSettings pageSettings;
    @Resource
    private RuleVersionBindingMapper ruleVersionBindingMapper;
    @Resource
    private RuleDefinitionVersionMapper ruleDefinitionVersionMapper;
    @Resource
    private com.hengshucredit.rule.server.mapper.RuleDefinitionMapper ruleDefinitionMapper;
    @Resource private com.hengshucredit.rule.server.mapper.RuleModelVersionMapper modelVersions;
    @Resource private com.hengshucredit.rule.server.mapper.RuleModelOutputFieldMapper modelOutputs;
    @Resource
    private com.hengshucredit.rule.server.mapper.TransferProjectResourceMapper projectResourceMapper;
    @Resource private TransferFunctionLibraries functionLibraries;
    @Resource private TransferFunctionTargets functionTargets;
    @Resource private TransferProjectUpdate projectUpdates;
    @Resource private com.hengshucredit.rule.server.service.LocalModelBindingSignature confirmationSigner;
    @Resource private com.hengshucredit.rule.server.service.RuleDraftService draftService;
    @Resource private com.hengshucredit.rule.server.service.FunctionMethodCatalogService nativeCatalog;
    private final TransferBundleCodec codec = new TransferBundleCodec();
    @Resource private TransferVersionService versionTransfers;
    @Resource private TransferFreeze freeze;
    @Resource private TransferFixedVersionPlan fixedVersions;
    @Resource private com.hengshucredit.rule.server.security.ConsoleProjectAccess transferAccess;

    /**
     * 从指定起点导出配置，默认同时打包上游依赖。
     *
     * @param requests 导出起点及其版本选择
     * @return 离线迁移包 ZIP 字节
     */
    @Transactional
    public byte[] export(List<TransferRootRequest> requests) {
        return export(requests, true);
    }

    /**
     * 按依赖包含选项导出配置，仅返回归档内容。
     *
     * @param requests 导出起点及其版本选择
     * @param includeDependencies 是否递归包含上游配置
     * @return 可下载的迁移包字节
     */
    @Transactional
    public byte[] export(List<TransferRootRequest> requests, boolean includeDependencies) {
        return exportPackage(requests, includeDependencies).bytes();
    }

    /**
     * 同步导出时同时提供可供审计的逻辑清单和实际下载内容。
     *
     * @param bundle 导出的资源清单
     * @param bytes 完整 ZIP 字节
     */
    public record ExportedPackage(TransferBundle bundle, byte[] bytes) {}

    /**
     * 按导出选项选择普通归档或附带 SFTP 文件的打包流程。
     *
     * @param request 导出起点、依赖和文件选项
     * @return 资源清单与归档字节
     */
    @Transactional
    public ExportedPackage exportPackage(TransferExportRequest request) {
        if (!request.includeSftpFiles()) {
            if (request.environment()==null) return exportPackage(request.roots(), request.recursive());
            var prepared = prepareExport(request.roots(),request.recursive(),TransferProgress.NONE,environments.writer(request.environment()));
            return new ExportedPackage(prepared.bundle(),codec.encode(prepared.bundle(),prepared.libraries(), prepared.models()));
        }
        var out = new java.io.ByteArrayOutputStream();
        try {
            var file = exportFiles(request, TransferProgress.NONE, out);
            return new ExportedPackage(file.bundle(), out.toByteArray());
        } catch (java.io.IOException failure) {
            throw new java.io.UncheckedIOException("配置包生成失败", failure);
        }
    }

    /**
     * 装配受管 SFTP 文件及增量清单，连同函数扩展写到指定输出流。
     *
     * @param request 含 SFTP 基准选项的导出请求
     * @param progress 接收阶段进度和说明的回调
     * @param sink 接收归档内容的输出流
     * @return 实际归档清单、文件描述和写入的文件内容
     * @throws java.io.IOException 归档写入失败
     */
    TransferSftpFiles.Packed exportFiles(TransferExportRequest request, TransferProgress progress,
                                         java.io.OutputStream sink) throws java.io.IOException {
        var prepared = prepareExport(request.roots(), request.recursive(), progress,
                request.environment()==null ? null : environments.writer(request.environment()));
        var packed = sftpFiles.capture(prepared.bundle(), request.sftpBaseline(), progress);
        progress.report(95, "打包 SFTP 文件 · " + packed.descriptors().size() + " 项引用，实际写入 " + packed.bodies().size() + " 份");
        codec.encodeTo(packed, prepared.libraries(), prepared.models(), sink);
        return packed;
    }

    /**
     * 导出普通资源清单和 ZIP，默认忽略阶段性进度。
     *
     * @param requests 导出起点及其版本选择
     * @param includeDependencies 是否递归包含上游配置
     * @return 逻辑清单及编码后的归档内容
     */
    @Transactional
    public ExportedPackage exportPackage(List<TransferRootRequest> requests, boolean includeDependencies) {
        return exportPackage(requests, includeDependencies, TransferProgress.NONE);
    }

    /**
     * 生成资源清单并将依赖的函数扩展一并编码。
     *
     * @param requests 导出起点及其版本选择
     * @param includeDependencies 是否递归包含上游配置
     * @param progress 接收阶段进度和说明的回调
     * @return 完整清单及离线包字节
     */
    ExportedPackage exportPackage(List<TransferRootRequest> requests, boolean includeDependencies, TransferProgress progress) {
        var prepared = prepareExport(requests, includeDependencies, progress);
        return new ExportedPackage(prepared.bundle(), codec.encode(prepared.bundle(), prepared.libraries(), prepared.models()));
    }

    /**
     * 将普通迁移包直接写入输出流，便于任务存储逐段接收。
     *
     * @param requests 导出起点及其版本选择
     * @param includeDependencies 是否递归包含上游配置
     * @param progress 接收阶段进度和说明的回调
     * @param sink 接收归档内容的输出流
     * @return 实际写出的资源清单
     * @throws java.io.IOException 归档写入失败
     */
    @Transactional
    TransferBundle exportTo(List<TransferRootRequest> requests, boolean includeDependencies,
                            TransferProgress progress, java.io.OutputStream sink) throws java.io.IOException {
        var prepared = prepareExport(requests, includeDependencies, progress);
        codec.encodeTo(prepared.bundle(), prepared.libraries(), prepared.models(), sink);
        return prepared.bundle();
    }

    /**
     * 编码归档前已校验的配置及扩展依赖，供流式和内存导出复用。
     *
     * @param bundle 待写入的资源清单
     * @param libraries 按源函数键关联的已部署扩展库
     */
    /** 兼容直接下载接口，沿用任务导出的版本选择和文件流。 */
    @Transactional(rollbackFor = Exception.class)
    public TransferBundle writeExport(TransferExportRequest request, java.io.OutputStream sink) throws java.io.IOException {
        if (request.includeSftpFiles()) return exportFiles(request, TransferProgress.NONE, sink).bundle();
        return request.environment() == null
                ? exportTo(request.roots(), request.recursive(), TransferProgress.NONE, sink)
                : exportTo(request, TransferProgress.NONE, sink);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> previewFile(java.nio.file.Path file, TransferImportOptions options) {
        var scoped = options != null ? options
                : new TransferImportOptions(null, "PROJECT", "REUSE", "SUFFIX", "_imported", false, null, null, Map.of());
        return preview(TransferArchivedRuleVersions.expand(codec.decodeDeferred(file)), scoped);
    }

    private record PreparedExport(TransferBundle bundle, Map<String,TransferFunctionLibraries.Library> libraries,
                                  Map<String,TransferBundleCodec.ModelBody> models) { }

    /**
     * 从起点选择已发布或指定版本，收集引用、环境复核项、附属设置及所需的函数库。
     *
     * @param requests 导出起点及其版本选择
     * @param includeDependencies 是否递归包含上游配置
     * @param progress 接收阶段进度和说明的回调
     * @return 待编码的清单与函数扩展
     */
    @Transactional
    public List<Map<String,Object>> exportEnvironment(TransferExportRequest request) {
        var prepared = prepareExport(request.roots(),request.recursive(),TransferProgress.NONE);
        var result = new ArrayList<Map<String,Object>>();
        for (var resource : prepared.bundle().resources()) {
            var type = TransferKey.parse(resource.key()).type();
            if (!TransferEnvironment.supported(type)) continue;
            var row = new LinkedHashMap<String,Object>();
            row.put("key",resource.key());
            row.put("resourceType",type.name());
            row.put("resourceCode",resource.configuration().get(type.codeField));
            row.put("resourceName",resource.configuration().get(type.nameField));
            TransferFreeze.describe(resource.configuration(),row);
            TransferEnvironment.describe(resource,row);
            result.add(row);
        }
        return result;
    }

    @Transactional
    TransferBundle exportTo(TransferExportRequest selection, TransferProgress progress, java.io.OutputStream sink) throws java.io.IOException {
        var prepared = prepareExport(selection.roots(),selection.recursive(),progress,environments.writer(selection.environment()));
        codec.encodeTo(prepared.bundle(),prepared.libraries(), prepared.models(),sink);
        return prepared.bundle();
    }

    private PreparedExport prepareExport(List<TransferRootRequest> requests, boolean includeDependencies, TransferProgress progress) {
        return prepareExport(requests,includeDependencies,progress,null);
    }

    private PreparedExport prepareExport(List<TransferRootRequest> requests, boolean includeDependencies, TransferProgress progress,
                                         TransferEnvironment.Writer writer) {
        progress.report(1, "检查导出起点和版本");
        List<TransferKey> roots = normalizeRoots(requests);
        Map<String, TransferRootRequest> selectedVersions = new LinkedHashMap<>();
        for (TransferRootRequest request : requests) {
            TransferRootRequest prior = selectedVersions.putIfAbsent(request.key().value(), request);
            if (prior != null && (!java.util.Objects.equals(prior.versionMode(), request.versionMode())
                    || !java.util.Objects.equals(prior.versionId(), request.versionId())))
                throw new IllegalArgumentException("同一迁移包不能为同一资源选择不同版本，请分别导出");
        }
        if (accessGuard != null) for (TransferKey root : roots) accessGuard.requireResource(root.type().name(), "view");
        if (consoleResources != null) for (TransferKey root : roots) consoleResources.requireExport(root.type().name(), root.id());
        Map<String, TransferBundle.Resource> resources = new LinkedHashMap<>();
        var originals = new LinkedHashMap<String,TransferBundleCodec.ModelBody>();
        List<String> warnings = new ArrayList<>();
        Set<TransferKey> withPageSettings = new LinkedHashSet<>(roots);
        Deque<TransferKey> queue = new ArrayDeque<>(roots);
        if (includeDependencies) {
            // 项目包含关系不是上游引用，不能写成反向依赖，否则会与资源的 projectId 形成环。
            // 只展开用户显式选择的项目；普通资源携带归属项目时不能扩散到无关资源。
            for (TransferKey root : roots) {
                if (root.type() == TransferResourceType.PROJECT) {
                    var members = projectResourceMapper.selectProjectResources(root.id()).stream().map(TransferRootRequest::key).toList();
                    queue.addAll(members);
                    withPageSettings.addAll(members);
                }
            }
        }
        Map<String, Map<String, String>> identities = new LinkedHashMap<>();
        Map<Long, Map<Long, String>> fieldPaths = new LinkedHashMap<>();
        var graph = freeze == null ? null : freeze.graph();
        if (graph != null) {
            graph.reserve(queue);
            for (var root : roots) if ("FIXED".equals(selectedVersions.get(root.value()).versionMode())) {
                requireExport(root);
                graph.resolve(root,selectedVersions.get(root.value()),null);
            }
        }
        var snapshots = new TransferSnapshots(governedResourceMapper, governedResourceVersionMapper);
        Map<TransferKey, GovernedResourceVersion> batch = new LinkedHashMap<>();
        while (!queue.isEmpty()) {
            TransferKey packed = queue.removeFirst();
            if (resources.containsKey(packed.value())) continue;
            TransferKey key = graph == null ? packed : graph.original(packed);
            if (batch.isEmpty() && !queue.isEmpty() && governedResourceMapper != null && governedResourceVersionMapper != null) {
                var window = new LinkedHashSet<TransferKey>();
                window.add(key);
                for (var next : queue) {
                    if (!resources.containsKey(next.value()) && (graph==null || graph.selected(next)==null)) window.add(next);
                    if (window.size() >= TransferSnapshots.BATCH_SIZE) break;
                }
                for (var next : window) requireExport(next);
                batch = snapshots.exportBatch(window, selectedVersions);
                // 特殊类型也已完成授权，但原件仍在处理到该项时才读取。
                for (var next : window) batch.putIfAbsent(next, null);
            } else if (!batch.containsKey(key)) {
                requireExport(key);
            }
            int done = resources.size();
            progress.report(5 + 75 * done / (done + queue.size() + 1), "读取配置和依赖 · " + key.value());
            if (key.type() == TransferResourceType.RULE_VERSION) {
                batch.remove(key);
                resources.put(key.value(), exportRuleVersion(key, queue, warnings, includeDependencies));
                continue;
            }
            GovernedResourceAdapter adapter = adapterRegistry.require(key.type().name());
            var selection = selectedVersions.get(packed.value());
            boolean prefetched = batch.containsKey(key) && key.type() != TransferResourceType.MODEL;
            var version = batch.remove(key);
            if (graph!=null) {
                version = graph.resolve(packed,selection,version);
                prefetched = true;
            }
            ResourceSnapshot snapshot = prefetched ? checkedSnapshot(key, selection, adapter, version)
                    : exportSnapshot(key, selection, adapter);
            Map<String, Object> configuration = CanonicalJson.readMap(snapshot.snapshotJson());
            if (key.type() == TransferResourceType.FUNCTION) TransferResourceComparison.removeInactiveFunctionFields(configuration);
            // 模型文件不是凭据：还原后打入迁移包，目标治理适配器会再次加密保存。
            // 凭据只在显式选择且通过权限检查后进入独立的加密载荷。
            configuration.remove(TransferEnvironment.META);
            if (writer!=null) writer.attach(key,packed.value(),snapshot,configuration);
            if (key.type() == TransferResourceType.MODEL && secretCodec != null) {
                configuration = secretCodec.restore(snapshot);
                Long snapshotId = graph == null ? selectedModelSnapshot(key, selection, snapshot) : version.getId();
                if (snapshotId != null) configuration.put("_transferSourceGovernedSnapshot", snapshotId);
                Object fileVersionId = configuration.remove("_modelContentVersionId");
                if (fileVersionId != null) configuration.put("_transferSourceModelVersion", fileVersionId);
                if (fileVersionId != null) {
                    var fileVersion = modelVersions.selectOne(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.hengshucredit.rule.model.entity.RuleModelVersion>()
                            .select(com.hengshucredit.rule.model.entity.RuleModelVersion::getId, com.hengshucredit.rule.model.entity.RuleModelVersion::getModelId, com.hengshucredit.rule.model.entity.RuleModelVersion::getModelContent)
                            .eq(com.hengshucredit.rule.model.entity.RuleModelVersion::getId, Long.valueOf(String.valueOf(fileVersionId))));
                    if (fileVersion == null || !java.util.Objects.equals(key.id(), fileVersion.getModelId())) throw new IllegalArgumentException("迁移模型文件版本归属不匹配");
                    configuration.put("modelContent", fileVersion.getModelContent());
                }
                if (TransferPythonModel.applies(configuration)) pythonModels.export(configuration, key.id());
            }
            if (key.type() == TransferResourceType.MODEL && configuration.get("modelContent") instanceof String content
                    && ModelFileStore.isReference(content)) {
                Long owner = configuration.get("projectId") == null ? 0L : Long.valueOf(configuration.get("projectId").toString());
                String digest = (String) configuration.get("modelDigest");
                if (configuration.get("modelFileSize") instanceof Number size && size.longValue() > 0 && digest != null) {
                    long length = size.longValue();
                    if (length > (1L << 30)) throw new IllegalArgumentException("单个模型原件超过 1 GiB");
                    originals.put(packed.value(), new TransferBundleCodec.ModelBody(Math.toIntExact(length), digest,
                            sink -> modelFiles.exportOriginal(owner, content, digest, length, sink)));
                    configuration.remove("modelContent");
                } else {
                    // 缺少历史元数据的旧原件仍受内存读取限额约束。
                    configuration.put("modelContent", java.util.Base64.getEncoder().encodeToString(modelFiles.model(owner,
                            String.valueOf(configuration.get("modelFileName")), content, digest)));
                }
            }
            List<TransferBundle.Reference> references = new ArrayList<>();
            if (graph!=null) {
                graph.markOriginalPins(configuration);
                boolean fixed = !packed.equals(key) || selection!=null && "FIXED".equals(selection.versionMode());
                graph.stamp(packed,configuration,fixed);
                graph.freeze(configuration,key.type().name(),"");
            }
            var fixedVersions = TransferVersionReferences.scan(configuration);
            Set<String> versionPaths = new LinkedHashSet<>(); fixedVersions.forEach(value -> versionPaths.addAll(value.ownedPaths()));
            List<Map<String, Object>> versionReferences = fixedVersions.isEmpty() ? List.of() : versionTransfers.describe(configuration);
            if (graph!=null) for (var ref : versionReferences) {
                ref.put("originalVersionMode",graph.wasFixed(ref.get("path")) ? "FIXED" : "LATEST");
                graph.enqueue(ref,queue,includeDependencies);
            }
            for (ResourceDependencyRef dependency : adapter.collectDependencies(snapshot)) {
                if (graph!=null && "FIELD_VALIDATION".equals(dependency.targetResourceType())
                        && fixedVersions.stream().anyMatch(ref -> "FIELD_VALIDATION".equals(ref.refType())
                        && Objects.equals(ref.refId(),dependency.targetResourceId()))) continue;
                if (graph!=null && dependency.referencePath().matches(".*@[0-9]+$")
                        && fixedVersions.stream().anyMatch(ref -> ref.scriptPath()!=null && ref.scriptPath().equals(
                                toPointer(dependency.referencePath().replaceFirst("@[0-9]+$",""))))) continue;
                if (versionPaths.contains(toPointer(dependency.referencePath()))) continue;
                if (dependency.targetResourceType() == null || dependency.targetResourceId() == null) {
                    if (dependency.required()) throw new IllegalArgumentException("离线导出存在缺失依赖: " + key.value());
                    continue;
                }
                if ("MODEL_OUTPUT".equalsIgnoreCase(dependency.targetResourceType())) {
                    String pointer = toPointer(dependency.referencePath());
                    Long fieldId = dependency.targetResourceId();
                    if (!fieldId.equals(longValue(TransferJsonPath.read(configuration, pointer)))) throw new IllegalArgumentException("模型输出引用路径与字段 ID 不一致");
                    var field = modelOutputs.selectById(fieldId);
                    if (field == null || field.getModelId() == null) throw new IllegalArgumentException("模型输出字段不存在：" + fieldId);
                    TransferKey owner = new TransferKey(TransferResourceType.MODEL,field.getModelId());
                    if (consoleResources != null) consoleResources.require("MODEL",owner.id(),"view");
                    var modelSnapshot = exportSnapshot(owner, selectedVersions.get(owner.value()), adapterRegistry.require("MODEL"));
                    String slot = TransferModelFields.outputPath(CanonicalJson.readMap(modelSnapshot.snapshotJson()),fieldId);
                    var identity = identities.computeIfAbsent(owner.value(), ignored -> resourceIdentity(owner.type(),owner.id()));
                    references.add(new TransferBundle.Reference(pointer,owner.value(),slot,!includeDependencies,identity.get("code"),identity.get("name")));
                    if (includeDependencies) queue.addLast(owner);
                    continue;
                }
                TransferResourceType targetType;
                try { targetType = TransferResourceType.valueOf(dependency.targetResourceType().trim().toUpperCase(Locale.ROOT)); }
                catch (RuntimeException unsupported) {
                    if (dependency.required()) throw new IllegalArgumentException("离线包不支持上游依赖: " + dependency.targetResourceType());
                    warnings.add("已跳过可选依赖 " + dependency.targetResourceType() + ":" + dependency.targetResourceId());
                    continue;
                }
                if (targetType == TransferResourceType.LIST_RECORD_BATCH) {
                    warnings.add("名单记录数据未随配置包导出: " + dependency.targetResourceId());
                    continue;
                }
                String pointer = toPointer(dependency.referencePath());
                Object referencedValue;
                try { referencedValue = TransferJsonPath.read(configuration, pointer); }
                catch (RuntimeException missingPath) {
                    if (dependency.required()) throw new IllegalArgumentException("离线导出引用路径不存在: " + key.value() + pointer, missingPath);
                    warnings.add("可选依赖引用路径不存在: " + key.value() + pointer);
                    continue;
                }
                String targetKey = new TransferKey(targetType, dependency.targetResourceId()).value();
                String childPath = childPath(targetType, dependency.targetResourceId(), referencedValue,
                        dependency.referencePath(), fieldPaths);
                var identity = identities.computeIfAbsent(targetKey, ignored -> resourceIdentity(targetType, dependency.targetResourceId()));
                references.add(new TransferBundle.Reference(pointer, targetKey, childPath,
                        !includeDependencies, identity.get("code"), identity.get("name")));
                if (includeDependencies) queue.addLast(new TransferKey(targetType, dependency.targetResourceId()));
            }
            resources.put(packed.value(), new TransferBundle.Resource(packed.value(), configuration,
                    references, requiredEnvironmentFields(key.type(), configuration), versionReferences,
                    pageSettings == null || !packed.equals(key) || !withPageSettings.contains(key) || selectedVersions.containsKey(key.value()) && "FIXED".equals(selectedVersions.get(key.value()).versionMode())
                            ? List.of() : pageSettings.export(key)));
        }
        if (writer!=null) writer.finish();
        progress.report(82, "核对随包函数扩展");
        Map<String,TransferFunctionLibraries.Library> libraries = new LinkedHashMap<>();
        var jarCache = new java.util.HashMap<java.nio.file.Path,TransferFunctionLibraries.Library>();
        if (functionLibraries != null) {
            for (var resource : resources.values()) {
                if (!resource.key().startsWith("FUNCTION:")) continue;
                var library = functionLibraries.deployed(resource.configuration(), jarCache);
                if (library != null) {
                    nativeCatalog.requireNativePermission(com.alibaba.fastjson.JSON.parseObject(CanonicalJson.write(resource.configuration()),
                            com.hengshucredit.rule.model.entity.RuleFunction.class));
                    libraries.put(resource.key(), library);
                }
            }
        }
        var bundle = new TransferBundle(roots.stream().map(TransferKey::value).toList(),
                new ArrayList<>(resources.values()), warnings);
        progress.report(90, "打包 " + resources.size() + " 项配置并计算摘要");
        return new PreparedExport(bundle, libraries, originals);
    }

    /**
     * 使用项目范围、变量复用和其他资源追加后缀的默认策略预检。
     *
     * @param bytes 迁移包原始字节
     * @return 待确认的目标、依赖及冲突信息
     */
    @Transactional(readOnly = true)
    public Map<String, Object> preview(byte[] bytes) {
        return preview(bytes, new TransferImportOptions(null, "PROJECT", "REUSE", "SUFFIX", "_imported", false, null, null, Map.of()));
    }

    /**
     * 仅在模型归属和快照摘要均匹配时记录导出来源。
     *
     * @param key 包含资源类型与源主键的迁移键
     * @param selected 指定版本或生产版的导出选择
     * @param snapshot 本次操作的资源快照
     * @return 核验通过的治理快照主键，否则为 null
     */
    private Long selectedModelSnapshot(TransferKey key, TransferRootRequest selected, ResourceSnapshot snapshot) {
        if (governedResourceMapper == null || governedResourceVersionMapper == null) return null;
        Long id = selected != null && "FIXED".equals(selected.versionMode()) ? selected.versionId() : null;
        if (id == null) {
            var owner = governedResourceMapper.selectOne(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<GovernedResource>()
                    .eq(GovernedResource::getResourceType, key.type().name()).eq(GovernedResource::getResourceId, key.id()));
            if (owner != null) id = owner.getEffectiveVersionId();
        }
        var row = id == null ? null : governedResourceVersionMapper.selectById(id);
        return row != null && "MODEL".equals(row.getResourceType()) && java.util.Objects.equals(row.getResourceId(),key.id())
                && com.hengshucredit.rule.server.artifact.Sha256Digests.text(snapshot.snapshotJson()).equals(row.getSnapshotDigest()) ? id : null;
    }

    private void requireExport(TransferKey key) {
        if (accessGuard != null) accessGuard.requireResource(key.type().name(), "view");
        if (consoleResources != null) consoleResources.requireExport(key.type().name(), key.id());
    }

    /**
     * 导出时优先读取生产指针，指定版本则核实类型、归属、删除状态和摘要。
     *
     * @param key 包含资源类型与源主键的迁移键
     * @param selection 生产或固定版本的选择
     * @param adapter 没有版本指针时读取当前记录的适配器
     * @return 供打包的真实版本快照
     */
    private ResourceSnapshot exportSnapshot(TransferKey key, TransferRootRequest selection, GovernedResourceAdapter adapter) {
        GovernedResourceVersion version = null;
        if (selection != null && "FIXED".equals(selection.versionMode())) {
            version = governedResourceVersionMapper.selectById(selection.versionId());
        } else if (governedResourceMapper != null) {
            var resource = governedResourceMapper.selectOne(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<GovernedResource>()
                    .eq(GovernedResource::getResourceType, key.type().name()).eq(GovernedResource::getResourceId, key.id()));
            if (resource != null && resource.getEffectiveVersionId() != null)
                version = governedResourceVersionMapper.selectById(resource.getEffectiveVersionId());
        } else {
            return adapter.loadEffective(key.id());
        }
        return checkedSnapshot(key, selection, adapter, version);
    }

    private ResourceSnapshot checkedSnapshot(TransferKey key, TransferRootRequest selection,
                                             GovernedResourceAdapter adapter, GovernedResourceVersion version) {
        if ((selection != null && "FIXED".equals(selection.versionMode()))
                || com.hengshucredit.rule.server.governance.ResourceVersionLines.published(version)) {
            if (version == null || !key.type().name().equals(version.getResourceType()) || !java.util.Objects.equals(key.id(), version.getResourceId())
                    || Boolean.TRUE.equals(version.getDeleted())) throw new IllegalArgumentException("迁移版本不存在、已删除或不属于指定资源");
            if (!java.util.Objects.equals(com.hengshucredit.rule.server.artifact.Sha256Digests.text(version.getSnapshotJson()), version.getSnapshotDigest()))
                throw new IllegalArgumentException("迁移版本摘要不匹配");
            return com.hengshucredit.rule.server.governance.ResourceVersionLines.snapshot(version);
        }
        if (selection != null && "LATEST".equals(selection.versionMode())) throw new IllegalArgumentException("资源尚无已发布的生产版本");
        return adapter.loadEffective(key.id());
    }

    /**
     * 校验原始包并按本次选项预览导入，不展开尚未用到的大模型。
     *
     * @param bytes 迁移包原始字节
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @return 包含资源清单、依赖和冲突的预检结果
     */
    @Transactional(readOnly = true)
    public Map<String, Object> preview(byte[] bytes, TransferImportOptions options) {
        return preview(TransferArchivedRuleVersions.expand(codec.decodeDeferred(bytes)), options);
    }

    /**
     * 对已解码的单个迁移包执行无进度回调的预检。
     *
     * @param decoded 已校验的迁移包清单及附件
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @return 可供选择绑定与覆盖目标的预览
     */
    Map<String,Object> preview(TransferBundleCodec.Decoded decoded, TransferImportOptions options) {
        return preview(decoded, options, TransferProgress.NONE);
    }

    /**
     * 使用目标作用范围预检单包并向任务报告进度。
     *
     * @param decoded 已校验的迁移包清单及附件
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @param progress 接收阶段进度和说明的回调
     * @return 资源、引用和目标冲突的预检明细
     */
    Map<String,Object> preview(TransferBundleCodec.Decoded decoded, TransferImportOptions options, TransferProgress progress) {
        return preview(decoded, options, progress, false);
    }

    /**
     * 按是否保留源作用范围生成无锁预览。
     *
     * @param decoded 已校验的迁移包清单及附件
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @param progress 接收阶段进度和说明的回调
     * @param preserveSourceScope 是否保留来源项目和共享全局资源的范围
     * @return 供确认迁移方案的预检结果
     */
    Map<String,Object> preview(TransferBundleCodec.Decoded decoded, TransferImportOptions options, TransferProgress progress,
                               boolean preserveSourceScope) {
        return preview(decoded, options, progress, preserveSourceScope, false);
    }

    /**
     * 确认资源选择与读取权限后，解析目标、冲突、固定版本、覆盖证据及环境缺口。锁定模式用于写入前复核。
     *
     * @param decoded 已校验的迁移包清单及附件
     * @param submitted 待复核的导入选项
     * @param progress 接收阶段进度和说明的回调
     * @param preserveSourceScope 是否保留来源项目和共享全局资源的范围
     * @param lock 是否为后续写入锁定目标记录
     * @return 预检清单、问题和候选令牌，权限不足时仅提供受限清单
     */
    Map<String,Object> preview(TransferBundleCodec.Decoded decoded, TransferImportOptions submitted, TransferProgress progress,
                               boolean preserveSourceScope, boolean lock) {
        var scoped = TransferImportScope.resolve(TransferSelection.select(decoded.bundle(), submitted),decoded.bundle(),submitted,projectUpdates);
        var selectedResources = decoded.sftpFiles().isEmpty() ? scoped : sftpFiles.bind(scoped, decoded.sftpFiles());
        var authorization = packagePermissionIssues(selectedResources, submitted, preserveSourceScope);
        if (!authorization.isEmpty()) {
            if (lock) throw new IllegalArgumentException(String.join("；", authorization));
            return packageInventory(decoded, selectedResources, authorization, submitted, preserveSourceScope);
        }
        var options=bindAvailable(decoded,submitted,selectedResources);
        var review = new Review(decoded.packageDigest(), options, lock, TransferSelection.index(selectedResources));
        List<Map<String, Object>> resources = new ArrayList<>();
        List<TransferConflict> conflicts = new ArrayList<>();
        List<Map<String, Object>> associations = new ArrayList<>();
        var originalResources=TransferSelection.index(decoded.bundle().resources());
        Map<String, PreviewTarget> targets = new LinkedHashMap<>();
        var included = TransferSelection.index(selectedResources);
        for (TransferBundle.Resource resource : OfflineResourceImportService.topologicalOrder(selectedResources)) {
            TransferKey key = TransferKey.parse(resource.key());
            if (accessGuard != null) accessGuard.requireResource(key.type().name(), "view");
            progress.report(90 * resources.size() / selectedResources.size(), "核对冲突和引用 "
                    + (resources.size() + 1) + "/" + selectedResources.size() + " · " + resource.key()
                    + " · " + identity(resource.configuration(), key.type()));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("key", resource.key());
            item.put("resourceType", key.type().name());
            item.put("sourceResourceId",resource.latestResourceKey()==null ? key.id() : TransferKey.parse(resource.latestResourceKey()).id());
            var originalData=originalResources.get(resource.key()).configuration();
            item.put("resourceCode",identity(originalData,key.type()));
            item.put("resourceName",originalData.get(key.type().nameField));
            item.put("proposedCode",identity(resource.configuration(),key.type()));
            item.put("proposedName",resource.configuration().get(key.type().nameField));
            item.put("subtype", switch (key.type()) {
                case RULE, MODEL -> resource.configuration().get("modelType");
                case VARIABLE -> resource.configuration().get("varSource");
                case FUNCTION -> resource.configuration().get("implType");
                case DATABASE -> resource.configuration().get("dbType");
                default -> null;
            });
            item.put("sourceVersion", resource.configuration().getOrDefault("businessVersion",resource.configuration().get("publishedVersion")));
            var sourceProject = key.type()==TransferResourceType.PROJECT ? resource : included.get("PROJECT:" + resource.configuration().get("projectId"));
            if (sourceProject!=null) {
                item.put("sourceProjectCode",sourceProject.configuration().get("projectCode"));
                item.put("sourceProjectName",sourceProject.configuration().get("projectName"));
            }
            item.put("sourceVersionMode", resource.fixedBusinessVersion() == null ? "UNSPECIFIED" : "FIXED");
            item.put("sourceBusinessVersion", resource.fixedBusinessVersion());
            if (resource.fixedBusinessVersion()!=null) { item.put("sourceVersion",resource.fixedBusinessVersion());item.put("sourceLatest",false); }
            TransferFreeze.describe(resource.configuration(),item);
            item.put("scope",resource.configuration().getOrDefault("_transferOriginScope",resource.configuration().get("scope")));
            item.put("newGlobalProject",resource.configuration().get("_transferNewGlobalProject"));
            if(projectUpdates!=null && "GLOBAL".equals(item.get("scope"))) {
                var original=originalResources.get(resource.key());
                item.put("builtIn",projectUpdates.builtinGlobal(key.type(),original.configuration()));
            } else item.put("builtIn",false);
            item.put("sourceProjectId", resource.configuration().get("projectId"));
            item.put("referenceCount", resource.references().size());
            item.put("dependencyKeys", TransferOverwriteCandidate.dependencies(resource));
            item.put("references", resource.references().stream().map(reference -> {
                Map<String, Object> edge = new LinkedHashMap<>();
                edge.put("targetKey", reference.targetKey());
                edge.put("path", reference.path());
                edge.put("childPath", reference.childPath());
                edge.put("external", reference.external());
                edge.put("targetCode", reference.targetCode());
                edge.put("targetName", reference.targetName());
                return edge;
            }).toList());
            var requirement = decoded.libraries().get(resource.key());
            var requiredFields = requirement == null ? resource.requiredEnvironmentFields()
                    : resource.requiredEnvironmentFields().stream().filter(field -> !"目标环境需提供同名 Java 类或 Spring Bean".equals(field)).toList();
            item.put("requiredEnvironmentFields", requiredFields);
            TransferEnvironment.describe(resource,item);
            item.put("environmentChecks", TransferEnvironmentReview.check(requiredFields, null));
            if (requirement != null) item.put("functionJar", requirement.path());
            item.put("configurationOnly", DATA_FREE_TYPES.contains(key.type()));
            item.put("pageSettingCount", resource.pageSettings().size());
            item.put("sourcePublished", "1".equals(String.valueOf(resource.configuration().get("status")))
                    && (key.type() == TransferResourceType.EXPERIMENT || key.type() == TransferResourceType.RULE
                    && longValue(resource.configuration().get("publishedVersion")) != null
                    && longValue(resource.configuration().get("publishedVersion")) > 0));
            item.put("selected", true);
            resources.add(item);
            TransferConflict conflict = findConflict(resource, key, options, targets, preserveSourceScope,
                    TransferProjectUpdate.shared(resource, included), decoded.modelFiles().get(resource.key()), review);
            if (conflict != null) {
                conflicts.add(conflict);
                item.put("conflictType", conflict.conflictType());
                item.put("recommendedAction", conflict.recommendedAction());
                boolean fixedDecision = "FIXED_VERSION".equals(conflict.conflictType());
                boolean functionDecision = "FUNCTION".equals(conflict.resourceType()) && conflict.conflictType().startsWith("FUNCTION_");
                if (!functionDecision) item.put("selectedAction", options.normalizedResourceActions()
                        .getOrDefault(resource.key(), conflict.recommendedAction()));
                item.put("existingResourceKey", conflict.existingResourceKey());
                item.put("reviewable", fixedDecision || !functionDecision && ("REUSE".equals(conflict.recommendedAction())
                        || "OVERWRITE".equals(conflict.recommendedAction())
                        || "SUFFIX".equals(conflict.recommendedAction())));
            }
            for (TransferBundle.Reference reference : resource.references()) {
                if (reference.external()) {
                    associations.add(buildAssociation(resource, reference, options));
                }
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        progress.report(92, "核对固定版本映射和目标环境函数库");
        var skipped = TransferOverwriteCandidate.skipped(selectedResources, review.items, options.overwriteSelection(), false);
        var active = selectedResources.stream().filter(resource -> !skipped.containsKey(resource.key())).toList();
        var writeIssues = plannedWriteIssues(active, options, preserveSourceScope, included, targets, review.items);
        if (!writeIssues.isEmpty()) result.put("permissionIssues", writeIssues);
        result.put("overwriteCandidates", review.items);
        if (preserveSourceScope) result.put("desiredSignatures", review.desiredSignatures);
        result.put("skippedResourceKeys", List.copyOf(skipped.keySet()));
        var overwrites = review.items.stream().collect(java.util.stream.Collectors.toMap(
                TransferOverwriteCandidate::sourceKey, candidate -> candidate, (first, next) -> first));
        var candidates = overwrites.keySet();
        var productionRows=new LinkedHashMap<String,GovernedResource>();
        var projectLabels=new java.util.HashMap<Long,Map<String,Object>>();
        if(governedResourceMapper!=null) {
            var groups=new java.util.EnumMap<TransferResourceType,Set<Long>>(TransferResourceType.class);
            targets.forEach((key,target)->{
                if(target.id()!=null && target.id()>0) groups.computeIfAbsent(TransferKey.parse(key).type(),t->new LinkedHashSet<>()).add(target.id());
            });
            groups.forEach((type,ids)-> {
                var matched=governedResourceMapper.selectList(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<GovernedResource>()
                        .eq(GovernedResource::getResourceType,type.name()).in(GovernedResource::getResourceId,ids));
                for(var value:matched) productionRows.put(value.getResourceType()+":"+value.getResourceId(),value);
            });
        }
        for (var item : resources) {
            String key = (String)item.get("key");
            var source=included.get(key);
            if (key.startsWith("FUNCTION:") && TransferFunctionTargets.reserved(source.configuration()) && targets.containsKey(key) && targets.get(key).reused())
                item.put("builtIn",true);
            Long destination=destinationProject(source, options, preserveSourceScope, included);
            var target = targets.get(key);
            if (target != null && target.id() != null && target.id() > 0) {
                var owner = productionRows.get(TransferKey.parse(key).type().name() + ":" + target.id());
                if (key.startsWith("PROJECT:")) destination = target.id();
                else if (owner != null) destination = owner.getProjectId() == null ? 0L : owner.getProjectId();
            }
            item.put("destinationProjectId",destination);
            var currentScope = transferAccess == null ? null : transferAccess.current();
            item.put("targetProjectId", destination != null && destination > 0 ? destination : null);
            item.put("canOverwriteVersion", currentScope != null && destination != null && currentScope.can("transfer:overwrite", destination));
            if (review.matchedHeads.containsKey(key)) item.put("matchedSnapshotId",review.matchedHeads.get(key));
            item.put("requiresOverwrite", !skipped.containsKey(key) && needsOverwrite(source, target, candidates.contains(key), options, preserveSourceScope));
            var choice = options.decision(key);
            boolean publication = choice == null ? !key.startsWith("RULE:") || Boolean.TRUE.equals(options.publishRules())
                    : "PUBLISH".equals(choice.delivery());
            item.put("requiresPublicationApproval", publication && !skipped.containsKey(key)
                    && !key.startsWith("RULE_VERSION:") && (target == null || !target.reused()));
            if (source.configuration().get("_transferNewGlobalProject")!=null) {
                item.put("destinationCode",source.configuration().get("_transferNewGlobalProject")); item.put("destinationName",options.decisions().global().name());
            } else if (destination!=null && destination>0 && projectUpdates!=null && transferAccess!=null) {
                var label=projectLabels.computeIfAbsent(destination,projectUpdates::projectLabel);
                item.put("destinationCode",label.get("projectCode")); item.put("destinationName",label.get("projectName"));
            } else if (Boolean.TRUE.equals(options.createProject()) && !Long.valueOf(0).equals(destination)) {
                item.put("destinationCode",options.projectCode()); item.put("destinationName",options.projectName());
            }
            if (targets.containsKey(key)) {
                Long targetId = targets.get(key).id();
                item.put("targetId",targetId);
                if (targetId!=null && targetId>0 && governedResourceMapper!=null) {
                    var type = TransferKey.parse(key).type();
                    var governed=productionRows.get(type.name()+":"+targetId);
                    if (governed!=null && governed.getEffectiveVersionId()!=null) {
                        var head = com.hengshucredit.rule.server.security.PublishedDependencyRead.readPublished(
                                () -> governedResourceVersionMapper.selectById(governed.getEffectiveVersionId()));
                        if (head!=null) {
                            item.put("productionSnapshotId",head.getId());
                            item.put("productionVersion",head.getDisplayVersion());
                            if (choice != null && choice.targetVersion() != null && !"CREATE".equals(choice.action())
                                    && choice.targetId() != null && type != TransferResourceType.PROJECT) {
                                head = fixedVersions.requirePublished(type, targetId, choice.targetVersion(), lock);
                            }
                            var live=CanonicalJson.readMap(head.getSnapshotJson());
                            if (target.reused() || candidates.contains(key)) {
                                item.put("environmentChecks", TransferEnvironmentReview.check(source.requiredEnvironmentFields(), live));
                            }
                            item.put("targetCode",live.get(type.codeField)); item.put("targetName",live.get(type.nameField));
                            item.put("targetVersion",head.getDisplayVersion()); item.put("targetSnapshotId",head.getId());
                            item.put("targetDigest",head.getSnapshotDigest()); item.put("targetLatest",head.getId().equals(governed.getEffectiveVersionId()));
                            item.put("differences",TransferResourceComparison.reviewValues(type,originalResources.get(key).configuration(),live));
                        }
                    }
                }
            }
            var comparison = review.comparisons.get(key);
            if (fixedVersions!=null && comparison==null && TransferEnvironment.supported(TransferKey.parse(key).type())
                    && (target==null || choice!=null && "CREATE".equals(choice.action()))) {
                comparison = fixedVersions.prepareNew(source,choice,TransferBundle.copyConfiguration(source.configuration()));
            }
            if (comparison!=null) {
                if (comparison.workspace()) item.put("draftOnlyTarget",true);
                if (comparison.draftId()!=null) {
                    item.put("matchedDraftId",comparison.draftId());
                    item.put("reusedDraft",true);
                }
                if (TransferEnvironment.supported(TransferKey.parse(key).type())) {
                    item.put("configuredPaths",comparison.configured());
                    item.put("credentialMissing",comparison.missing());
                }
            }
            var candidate = overwrites.get(key);
            if (candidate != null) {
                item.put("changedFields",candidate.changedFields()); item.put("overwriteToken",candidate.token());
            }
            if (skipped.containsKey(key)) {
                item.put("selectedAction", "SKIP");
                item.put("skipReason", skipped.get(key));
            } else if (!candidates.contains(key) && targets.containsKey(key) && targets.get(key).reused()) {
                item.put("reused", true);
                if (item.containsKey("selectedAction")) {
                    var type = TransferKey.parse(key).type();
                    item.put("selectedAction", options.normalizedResourceActions().getOrDefault(key,
                            type == TransferResourceType.VARIABLE ? options.normalizedVariablePolicy() : options.normalizedResourcePolicy()));
                }
            }
        }
        associations.removeIf(row -> skipped.containsKey(row.get("sourceResourceKey")));
        boolean needsScan = active.stream().filter(resource -> resource.key().startsWith("MODEL:"))
                .anyMatch(resource -> !targets.containsKey(resource.key()) || !targets.get(resource.key()).reused());
        if (needsScan) {
            String issue = modelFiles == null ? "目标环境缺少模型文件存储服务" : modelFiles.importScanIssue();
            if (issue != null) result.put("modelScanIssue", issue);
        }
        result.put("ruleCaseCount", TransferSelection.ruleCaseCount(active));
        result.put("packageKind", TransferBundleCodec.PACKAGE_KIND);
        var versions=versionTransfers==null ? List.<Map<String,Object>>of() : versionTransfers.preview(active,options,review.mappedIds(targets));
        for (var ref : versions) {
            if (!(ref.get("includedModel") instanceof String bound)) continue;
            var parent = options.decision(bound);
            var mapped = targets.get(bound);
            if (parent!=null && !"PUBLISH".equals(parent.delivery()) && (mapped==null || !mapped.reused())) {
                ref.put("valid",false);
                ref.put("message","依赖 " + bound + " 尚未发布，请为上游选择发布独立版或复用一致版");
            }
        }
        result.put("versionAssociations",versions);
        var refsBySource=associations.stream().collect(java.util.stream.Collectors.groupingBy(row->row.get("sourceResourceKey")));
        var versionsBySource=versions.stream().collect(java.util.stream.Collectors.groupingBy(row->row.get("sourceResourceKey")));
        for(var item:resources) {
            item.put("associations",refsBySource.getOrDefault(item.get("key"),List.of()));
            item.put("versionAssociations",versionsBySource.getOrDefault(item.get("key"),List.of()));
        }
        result.put("packageDigest", decoded.packageDigest());
        Set<String> selectedKeys = selectedResources.stream().map(TransferBundle.Resource::key)
                .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        result.put("roots", decoded.bundle().roots().stream().filter(selectedKeys::contains).toList());
        result.put("resources", resources);
        var problems=new ArrayList<Map<String,Object>>();
        for(var message:writeIssues) problems.add(TransferPlanIssue.describe("",resources,message));
        for(var binding:versions) if(!Boolean.TRUE.equals(binding.get("valid"))) {
            String key=String.valueOf(binding.get("sourceResourceKey"));
            problems.add(Map.of("rowId","|"+key,"key",key,"field","association","code",identity(included.get(key).configuration(),
                    TransferKey.parse(key).type()),"message",Objects.toString(binding.get("path"),"")+" "+Objects.toString(binding.get("message"),"请选择目标版本")));
        }
        result.put("problems",problems);
        result.put("selectedResourceKeys", selectedResources.stream().map(TransferBundle.Resource::key).toList());
        result.put("associations", associations);
        var notes = new ArrayList<>(decoded.bundle().warnings());
        List<String> missingLibraries = new ArrayList<>();
        List<String> pythonIssues = new ArrayList<>();
        var fileChecks = new LinkedHashMap<String, String>();
        var pythonCatalogs = new LinkedHashMap<Long, List<com.alibaba.fastjson.JSONObject>>();
        var fileIssues = new LinkedHashSet<String>();
        var jarCache = new java.util.HashMap<java.nio.file.Path,TransferFunctionLibraries.Library>();
        var previewRowsByKey = resources.stream().collect(java.util.stream.Collectors.toMap(row -> row.get("key"), row -> row));
        for (var resource : active) {
            var attachment = decoded.sftpFiles().get(resource.key());
            if (attachment != null) {
                var row = previewRowsByKey.get(resource.key());
                var file = attachment.file();
                row.put("sftpFile", file);
                var choice = options.decision(resource.key());
                boolean reuse = choice != null && "REUSE".equals(choice.action());
                var owner = destinationProject(resource, options, preserveSourceScope, included);
                try {
                    String note = reuse ? "复用目标变量，保留现有文件" : fileChecks.computeIfAbsent(
                            owner + ":" + file.sha256(), ignored -> sftpFiles.check(owner, file));
                    row.put("environmentChecks", List.of(TransferEnvironmentReview.row("SFTP 文件", "BOUND", note)));
                } catch (IllegalArgumentException | IllegalStateException | com.hengshucredit.rule.server.security.ConsoleAccessDeniedException failure) {
                    String issue = resource.key() + "：" + failure.getMessage();
                    fileIssues.add(issue);
                    row.put("environmentChecks", List.of(TransferEnvironmentReview.row("SFTP 文件", "MISSING", issue)));
                    problems.add(TransferPlanIssue.describe("", resources, issue));
                }
            }
            if (resource.key().startsWith("MODEL:") && TransferPythonModel.applies(resource.configuration())) {
                var row = previewRowsByKey.get(resource.key());
                row.put("pythonDraftOnly", true);
                String message = "导入后生成 Python 模型草稿，可按需验分并提交模型发布审批";
                var decision = options.decision(resource.key());
                boolean reusable = decision != null && "REUSE".equals(decision.action());
                if (!reusable) {
                    try {
                        var owner = destinationProject(resource, options, preserveSourceScope, included);
                        var definition = pythonModels.inspect(resource.configuration(), owner);
                        if (!definition.isEmpty()) row.put("pythonEnvironment", definition);
                        String activeKey;
                        try {
                            activeKey = pythonModels.targetEnvironment(resource.configuration(), owner);
                        } catch (IllegalArgumentException missing) {
                            pythonModels.detect(definition, owner, pythonCatalogs, null);
                            throw missing;
                        }
                        pythonModels.detect(definition, owner, pythonCatalogs, activeKey);
                        if (!definition.isEmpty() && !Boolean.TRUE.equals(definition.get("active")))
                            throw new IllegalArgumentException("已登记的 Python 环境在运行端不可用，请按清单补齐");
                        row.put("environmentChecks", List.of(TransferEnvironmentReview.row("Python 环境", "BOUND", message)));
                    } catch (IllegalArgumentException | IllegalStateException | com.hengshucredit.rule.server.security.ConsoleAccessDeniedException error) {
                        row.put("environmentChecks", List.of(TransferEnvironmentReview.row("Python 环境", "MISSING", error.getMessage())));
                        String issue = resource.key() + "：" + error.getMessage();
                        pythonIssues.add(issue);
                        if (decision != null) problems.add(TransferPlanIssue.describe("", resources, issue));
                    }
                }
            }
            var library = decoded.libraries().get(resource.key());
            if (library != null) {
                String issue = functionLibraries.issue(library, resource.configuration(), jarCache);
                if (issue != null && !missingLibraries.contains(issue)) missingLibraries.add(issue);
                previewRowsByKey.get(resource.key()).put("environmentChecks", List.of(TransferEnvironmentReview.row(
                        "函数扩展 " + library.path(), issue == null ? "BOUND" : "MISSING",
                        issue == null ? "目标扩展摘要匹配" : issue)));
            }
        }
        notes.addAll(missingLibraries);
        if (!fileIssues.isEmpty()) {
            fileIssues.addAll(writeIssues);
            result.put("permissionIssues", List.copyOf(fileIssues));
        }
        result.put("missingFunctionLibraries", missingLibraries);
        if (!pythonIssues.isEmpty()) result.put("missingPythonEnvironments", pythonIssues);
        result.put("warnings", notes);
        result.put("listDataIncluded", false);
        result.put("targetScope", options.normalizedScope());
        result.put("targetProjectId", options.targetProjectId());
        result.put("createProject", Boolean.TRUE.equals(options.createProject()));
        result.put("projectCode", options.projectCode());
        result.put("projectName", options.projectName());
        result.put("projectBindings", options.projectBindings() == null ? Map.of() : options.projectBindings());
        result.put("updateFunctions", options.updateFunctions());
        result.put("publishRules", Boolean.TRUE.equals(options.publishRules()));
        result.put("variablePolicy", options.normalizedVariablePolicy());
        result.put("resourcePolicy", options.normalizedResourcePolicy());
        result.put("suffix", options.normalizedSuffix());
        result.put("resourceActions", options.normalizedResourceActions());
        result.put("conflicts", conflicts);
        result.put("conflictCount", conflicts.size());
        result.put("requiresTargetProjectSelection", resources.stream().anyMatch(item ->
                !"PROJECT".equals(item.get("resourceType"))
                        && !"GLOBAL".equalsIgnoreCase(String.valueOf(item.getOrDefault("scope", "")))
                        && !Boolean.TRUE.equals(options.createProject())));
        result.put("requiresProjectCreation", !"GLOBAL".equals(options.normalizedScope())
                && Boolean.TRUE.equals(options.createProject()));
        return result;
    }

    /**
     * 在接触目标详情前检查包资源和外部依赖所需的读取权限。
     *
     * @param selected 本次选择的资源列表
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @param preserveScope 是否沿用原有全局与项目划分
     * @return 缺失权限的提示列表
     */
    private List<String> packagePermissionIssues(List<TransferBundle.Resource> selected, TransferImportOptions options, boolean preserveScope) {
        var scope = transferAccess == null ? null : transferAccess.current();
        if (scope == null) return List.of();
        var issues = new LinkedHashSet<String>();
        var included = TransferSelection.index(selected);
        for (var item : selected) {
            var type = TransferKey.parse(item.key()).type();
            boolean shared = "GLOBAL".equals(options.normalizedScope()) || preserveScope && TransferProjectUpdate.shared(item, included)
                    || type == TransferResourceType.FUNCTION && TransferFunctionTargets.reserved(item.configuration());
            Long owner = shared ? Long.valueOf(0) : options.targetProjectId();
            if (!shared && options.projectBindings() != null) owner = options.projectBindings()
                    .getOrDefault(String.valueOf(item.configuration().get("projectId")), owner);
            var permissions = type.viewPermissions(item.configuration());
            String label = type.name() + " · " + identity(item.configuration(),type);
            Long target = owner;
            boolean newProject = !shared && target == null && Boolean.TRUE.equals(options.createProject());
            if (permissions.stream().noneMatch(code -> (shared || !code.startsWith("builtin-"))
                    && (newProject ? scope.allProjects() && scope.permissions().contains(code) : scope.can(code, target)))) {
                var usedBy = selected.stream().filter(consumer -> consumer.references().stream().anyMatch(ref -> item.key().equals(ref.targetKey())))
                        .map(consumer -> identity(consumer.configuration(), TransferKey.parse(consumer.key()).type())).distinct().limit(5).toList();
                issues.add(label + "：核对目标配置需要 " + String.join(" / ",permissions) + (usedBy.isEmpty() ? "" : "。引用方：" + String.join("、",usedBy))
                        + "。请在目标项目补齐查看权限后重新预检");
            }
            for (var link : item.references()) if (link.external()) {
                var referenced = TransferKey.parse(link.targetKey()).type();
                var reads = referenced.viewPermissions(Map.of());
                if (reads.stream().noneMatch(scope::can)) issues.add(label + " " + link.path()
                        + "：核对外部依赖 " + Objects.toString(link.targetCode(),link.targetKey()) + " 需要 " + String.join(" / ", reads));
            }
        }
        return List.copyOf(issues);
    }

    /**
     * 根据复用结论和固定版本选择判断是否需要覆盖权限。
     *
     * @param item 预检资源
     * @param target 实际匹配到的目标
     * @param candidate 是否存在待确认的覆盖差异
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @param projectSet 是否处理项目合集
     * @return 将更改已有目标时为 true
     */
    private static boolean needsOverwrite(TransferBundle.Resource item, PreviewTarget target, boolean candidate,
                                          TransferImportOptions options, boolean projectSet) {
        if (target == null || target.id() == null || target.id() <= 0) return false;
        var decision = options.decision(item.key());
        if (decision != null && ("REUSE".equals(decision.action()) || "CREATE".equals(decision.action()))) return false;
        if (options.fixedImport(item)) return !target.reused() && options.overwritesFixed(item.key(), projectSet);
        return !target.reused() || candidate;
    }

    /**
     * 综合全局资源、合集成员及项目绑定选择预检目标。
     *
     * @param item 包内资源
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @param preserveScope 是否沿用原有全局与项目划分
     * @param included 本次包含的资源索引
     * @return 实际项目 ID、全局零值或尚未确定时的空值
     */
    private Long destinationProject(TransferBundle.Resource item, TransferImportOptions options, boolean preserveScope,
                                    Map<String,TransferBundle.Resource> included) {
        var data = item.configuration();
        if (data.containsKey("_transferGlobalDestination")) return longValue(data.get("_transferGlobalDestination"));
        if (data.containsKey("_transferNewGlobalProject")) return null;
        if ("GLOBAL".equals(options.normalizedScope()) || Boolean.TRUE.equals(data.get("_transferProtectedGlobal"))
                || Boolean.TRUE.equals(data.get("_transferPreserveGlobal")) || preserveScope && TransferProjectUpdate.shared(item, included)
                || item.key().startsWith("FUNCTION:") && TransferFunctionTargets.reserved(data)) return 0L;
        String source = item.key().startsWith("PROJECT:") ? String.valueOf(TransferKey.parse(item.key()).id()) : String.valueOf(data.get("projectId"));
        return options.projectBindings() == null ? options.targetProjectId() : options.projectBindings().getOrDefault(source, options.targetProjectId());
    }

    /**
     * 对预期实际写入的资源分别核对新增、修改及审批所需权限。
     *
     * @param active 排除跳过项后的资源
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @param preserveScope 是否沿用原有全局与项目划分
     * @param included 本次包含的资源索引
     * @param targets 已经解析的导入目标
     * @param candidates 本次覆盖候选集合
     * @return 不可执行的操作及缺少的权限说明
     */
    private List<String> plannedWriteIssues(List<TransferBundle.Resource> active, TransferImportOptions options, boolean preserveScope,
                                          Map<String,TransferBundle.Resource> included, Map<String,PreviewTarget> targets,
                                          List<TransferOverwriteCandidate> candidates) {
        var scope = transferAccess == null ? null : transferAccess.current();
        if (scope == null) return List.of();
        var issues = new LinkedHashSet<String>();
        var changed = candidates.stream().map(TransferOverwriteCandidate::sourceKey).collect(java.util.stream.Collectors.toSet());
        for (var item : active) {
            var type = TransferKey.parse(item.key()).type();
            var target = targets.get(item.key());
            if (type == TransferResourceType.RULE_VERSION || target != null && target.reused() && !changed.contains(item.key())) continue;
            Long project = destinationProject(item,options,preserveScope,included);
            boolean creatingProject = project == null && (Boolean.TRUE.equals(options.createProject()) || item.configuration().containsKey("_transferNewGlobalProject"));
            if (project == null && !creatingProject) continue;
            final Long owner = project;
            java.util.function.Predicate<String> allowed = permission -> creatingProject
                    ? scope.allProjects() && scope.permissions().contains(permission) : scope.can(permission,owner);
            var missing = new ArrayList<String>();
            if (!allowed.test("transfer:import")) missing.add("transfer:import");
            if (needsOverwrite(item, target, changed.contains(item.key()), options, preserveScope)
                    && !allowed.test("transfer:overwrite")) missing.add("transfer:overwrite");
            boolean create = target == null;
            var actions = new ArrayList<>(List.of("upload", create ? "create" : "edit"));
            var choice=options.decision(item.key());
            boolean publish=choice==null ? type!=TransferResourceType.RULE || Boolean.TRUE.equals(options.publishRules())
                    : "PUBLISH".equals(choice.delivery());
            if(publish || choice!=null && "SUBMIT".equals(choice.delivery())) {
                actions.add("submit");
                if(!allowed.test("approval:submit"))missing.add("approval:submit");
            }
            var modules = consoleResources == null ? List.of(type.permissionModule) : consoleResources.importModules(
                    type.name(), create ? null : target.id(), new com.alibaba.fastjson.JSONObject(item.configuration()));
            for (String module : modules) for (String action : actions) {
                String permission = module + ":" + action;
                if (!allowed.test(permission)) missing.add(permission);
            }
            if (type == TransferResourceType.MODEL && !create && (!options.fixedImport(item) || options.overwritesFixed(item.key(), preserveScope))
                    && !allowed.test("model:replace")) missing.add("model:replace");
            if (!missing.isEmpty()) issues.add(type + " · " + identity(item.configuration(),type) + (create ? "：新建" : "：更新")
                    + "需要 " + String.join("、",missing));
        }
        return List.copyOf(issues);
    }

    /**
     * 无法读取目标详情时生成受限清单，避免返回关联或冲突数据。
     *
     * @param decoded 已校验的迁移包清单及附件
     * @param items 允许展示的包内条目
     * @param issues 本次发现的权限问题
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @param preserveScope 是否沿用原有全局与项目划分
     * @return 包内资源标识与权限问题
     */
    private Map<String,Object> packageInventory(TransferBundleCodec.Decoded decoded, List<TransferBundle.Resource> items, List<String> issues,
                                                TransferImportOptions options, boolean preserveScope) {
        List<Map<String,Object>> rows = new ArrayList<>();
        var source=TransferSelection.index(decoded.bundle().resources());
        for (var item : items) {
            var key = TransferKey.parse(item.key());
            Map<String,Object> row = new LinkedHashMap<>();
            var destination = destinationProject(item, options, preserveScope, source);
            row.put("targetProjectId", destination != null && destination > 0 ? destination : null);
            row.put("canOverwriteVersion", false);
            row.put("key",item.key()); row.put("resourceType",key.type().name()); row.put("resourceCode",identity(item.configuration(),key.type()));
            row.put("scope",item.configuration().get("scope")); row.put("selected",true); row.put("pageSettingCount",item.pageSettings().size());
            var data=item.configuration();
            row.put("resourceName",data.get(key.type().nameField));
            row.put("subtype",switch(key.type()) {
                case RULE,MODEL -> data.get("modelType");
                case VARIABLE -> data.get("varSource");
                case FUNCTION -> data.get("implType");
                case DATABASE -> data.get("dbType");
                default -> null;
            });
            var owner=key.type()==TransferResourceType.PROJECT?item:source.get("PROJECT:"+data.get("projectId"));
            if(owner!=null) { row.put("sourceProjectCode",owner.configuration().get("projectCode"));row.put("sourceProjectName",owner.configuration().get("projectName")); }
            row.put("sourceVersion",item.fixedBusinessVersion()!=null ? item.fixedBusinessVersion() : data.getOrDefault("businessVersion",data.get("publishedVersion")));
            row.put("sourceResourceId",key.id()); row.put("dependencyKeys",TransferOverwriteCandidate.dependencies(item));
            rows.add(row);
        }
        var result = new LinkedHashMap<String,Object>();
        result.put("permissionIssues",issues); result.put("packageDigest",decoded.packageDigest()); result.put("resources",rows);
        result.put("problems",issues.stream().map(message->TransferPlanIssue.describe("",rows,message)).toList());
        result.put("roots",decoded.bundle().roots()); result.put("selectedResourceKeys",items.stream().map(TransferBundle.Resource::key).toList());
        for (String key : List.of("associations","versionAssociations","conflicts","warnings","missingFunctionLibraries","skippedResourceKeys","overwriteCandidates")) result.put(key,List.of());
        result.put("conflictCount",0);
        return result;
    }

    /**
     * 根据逐项决策补齐可确定的外部资源和字段映射。
     *
     * @param decoded 已校验的迁移包清单及附件
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @param selected 本次选择的资源列表
     * @return 保留原选择并补充绑定的导入选项
     */
    TransferImportOptions bindAvailable(TransferBundleCodec.Decoded decoded,TransferImportOptions options,List<TransferBundle.Resource> selected) {
        if(options.decisions()==null || options.decisions().rows()==null) return options;
        var source=TransferSelection.index(decoded.bundle().resources());
        var ids=new LinkedHashMap<>(options.normalizedResourceBindings());
        var fields=new LinkedHashMap<>(options.normalizedFieldBindings());
        for(var resource:selected) for(var edge:resource.references()) {
            if(!edge.external()) continue;
            var key=TransferKey.parse(edge.targetKey());
            Long project="GLOBAL".equals(options.normalizedScope()) ? Long.valueOf(0) : options.targetProjectId();
            if(key.type()==TransferResourceType.PROJECT) {
                if(options.projectBindings()!=null) project=options.projectBindings().getOrDefault(Long.toString(key.id()),project);
                if(project!=null && project>0) ids.putIfAbsent(edge.targetKey(),project);
                continue;
            }
            var original=source.get(edge.targetKey());
            if(original!=null && TransferProjectUpdate.shared(original,source) && (options.decisions().global()==null
                    || "GLOBAL".equals(options.decisions().global().mode()))) project=0L;
            if(!ids.containsKey(edge.targetKey()) && project!=null) {
                String code=original==null ? edge.targetCode() : Objects.toString(original.configuration().get(key.type().codeField),null);
                if(code==null || code.isBlank()) continue;
                if(key.type()==TransferResourceType.EXTERNAL_API) {
                    if(original==null || projectUpdates==null) continue;
                    var parent=source.get("EXTERNAL_DATASOURCE:"+original.configuration().get("datasourceId"));
                    if(parent==null)continue;
                    var datasource=projectUpdates.find(TransferResourceType.EXTERNAL_DATASOURCE,parent.configuration(),project,false);
                    if(datasource==null)continue;
                    var identity=new LinkedHashMap<>(original.configuration());identity.put("datasourceId",datasource.id());
                    var match=projectUpdates.find(key.type(),identity,project,false);
                    if(match!=null) ids.put(edge.targetKey(),match.id());
                } else {
                    final Long owner=project;
                    var candidates=targetCandidates(key.type().name(),code,owner).stream()
                            .filter(candidate->Objects.equals(owner,longValue(candidate.get("projectId")))).toList();
                    if(candidates.size()==1) ids.put(edge.targetKey(),longValue(candidates.get(0).get("id")));
                }
            }
            String fieldKey=TransferSelection.referenceKey(resource.key(),edge);
            Long matched=ids.get(edge.targetKey());
            if(edge.childPath()==null || matched==null || original==null || fields.containsKey(fieldKey)) continue;
            if(consoleResources!=null) consoleResources.require(key.type().name(),matched,"view");
            var live=CanonicalJson.readMap(adapterRegistry.require(key.type().name()).loadEffective(matched).snapshotJson());
            Long field=key.type()==TransferResourceType.MODEL ? TransferModelFields.existingOutputPaths(original.configuration(),live).get(edge.childPath())
                    : key.type()==TransferResourceType.DATA_OBJECT ? TransferObjectFieldIndex.of(original.configuration())
                    .matchingIds(TransferObjectFieldIndex.of(live)).get(longValue(TransferJsonPath.read(original.configuration(),edge.childPath()))) : null;
            if(field!=null) fields.put(fieldKey,field);
        }
        return options.withBindings(ids,fields);
    }

    /**
     * 汇总外部依赖的源身份、位置、显式绑定和推荐候选。
     *
     * @param resource 当前迁移资源及引用描述
     * @param reference 指向外部资源的引用
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @return 单条待处理关联的展示信息
     */
    private Map<String, Object> buildAssociation(TransferBundle.Resource resource,
                                                  TransferBundle.Reference reference,
                                                  TransferImportOptions options) {
        TransferKey target = TransferKey.parse(reference.targetKey());
        Long projectId = "GLOBAL".equals(options.normalizedScope()) ? 0L : options.targetProjectId();
        List<Map<String, Object>> candidates = targetCandidates(target.type().name(), reference.targetCode(), projectId);
        Long explicitTarget = options.normalizedResourceBindings().get(target.value());
        Long suggested = explicitTarget;
        if (suggested == null && candidates.size() == 1 && reference.targetCode() != null) {
            suggested = longValue(candidates.get(0).get("id"));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("referenceKey", TransferSelection.referenceKey(resource.key(), reference));
        result.put("sourceResourceKey", resource.key());
        result.put("path", reference.path());
        result.put("targetKey", target.value());
        result.put("targetResourceType", target.type().name());
        result.put("targetCode", reference.targetCode());
        result.put("targetName", reference.targetName());
        result.put("childPath", reference.childPath());
        boolean projectBinding=target.type()==TransferResourceType.PROJECT && (Boolean.TRUE.equals(options.createProject())
                || options.targetProjectId()!=null || "GLOBAL".equals(options.normalizedScope()) || options.projectBindings()!=null
                && options.projectBindings().containsKey(Long.toString(target.id())));
        result.put("resolved",projectBinding || explicitTarget!=null && (reference.childPath()==null ||
                options.normalizedFieldBindings().containsKey(TransferSelection.referenceKey(resource.key(),reference))));
        result.put("required", true);
        result.put("candidates", candidates);
        result.put("suggestedTargetId", suggested);
        result.put("sameCodeCandidateCount", candidates.size());
        result.put("selectedTargetId", explicitTarget);
        result.put("selectedFieldId", options.normalizedFieldBindings()
                .get(TransferSelection.referenceKey(resource.key(), reference)));
        result.put("resolved", explicitTarget != null || (suggested != null && reference.childPath() == null));
        return result;
    }

    /**
     * 尝试读取预检资源的主键。
     *
     * @param value 待检查的字段值
     * @return 长整型值，解析失败时为 null
     */
    private Long longValue(Object value) {
        if (value instanceof Number number) return number.longValue();
        if (value == null) return null;
        try { return Long.valueOf(String.valueOf(value)); }
        catch (RuntimeException ignored) { return null; }
    }

    /**
     * 校验导出起点，按资源键去重并保留顺序。
     *
     * @param requests 导出起点及其版本选择
     * @return 非空的起点资源键列表
     */
    private List<TransferKey> normalizeRoots(List<TransferRootRequest> requests) {
        if (requests == null || requests.isEmpty()) throw new IllegalArgumentException("请选择至少一个导出资源");
        LinkedHashMap<String, TransferKey> unique = new LinkedHashMap<>();
        for (TransferRootRequest request : requests) {
            TransferKey key = request.key();
            unique.put(key.value(), key);
        }
        return new ArrayList<>(unique.values());
    }

    /**
     * 读取固定规则绑定和原生快照，按需将所属规则加入待导出队列。
     *
     * @param key 包含资源类型与源主键的迁移键
     * @param queue 尚待遍历的上游资源
     * @param warnings 接收导出提示的列表
     * @param includeDependencies 是否递归包含上游配置
     * @return 附带版本重绑要求的迁移资源
     */
    private TransferBundle.Resource exportRuleVersion(TransferKey key, Deque<TransferKey> queue,
                                                       List<String> warnings, boolean includeDependencies) {
        if (ruleVersionBindingMapper == null || ruleDefinitionVersionMapper == null)
            throw new IllegalStateException("规则版本迁移依赖版本绑定数据源");
        RuleVersionBinding binding = ruleVersionBindingMapper.selectById(key.id());
        if (binding == null) throw new IllegalArgumentException("指定规则版本绑定不存在: " + key.value());
        RuleDefinitionVersion snapshot = binding.getSnapshotId() == null ? null : ruleDefinitionVersionMapper.selectById(binding.getSnapshotId());
        if (snapshot == null) throw new IllegalArgumentException("指定规则版本快照不存在: " + key.value());
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("id", binding.getId()); config.put("definitionId", binding.getDefinitionId());
        config.put("versionNo", binding.getVersionNo()); config.put("generation", binding.getGeneration());
        config.put("status", binding.getStatus()); config.put("snapshotId", binding.getSnapshotId());
        config.put("snapshot", CanonicalJson.readMap(CanonicalJson.write(snapshot)));
        List<TransferBundle.Reference> refs = List.of(
                new TransferBundle.Reference("/definitionId", "RULE:" + binding.getDefinitionId(), null));
        if (includeDependencies) queue.addLast(new TransferKey(TransferResourceType.RULE, binding.getDefinitionId()));
        return new TransferBundle.Resource(key.value(), config, refs,
                List.of("目标环境需要在规则发布后重新建立该业务版本绑定"));
    }

    /**
     * 给未随包携带的引用补充安全的同码推荐信息；凭据仍不会进入包。
     *
     * @param resourceType 治理资源类型
     * @param code 原始资源编码
     * @param projectId 所属项目主键
     * @return 可向当前操作人展示的目标候选及必要字段信息
     */
    public List<Map<String, Object>> targetCandidates(String resourceType, String code, Long projectId) {
        TransferResourceType type;
        try {
            type = TransferResourceType.valueOf(resourceType.trim().toUpperCase(Locale.ROOT));
        } catch (RuntimeException invalid) {
            return List.of();
        }
        if (accessGuard != null) accessGuard.requireResource(type.name(), "view");
        if (governedResourceMapper == null || governedResourceVersionMapper == null) return List.of();
        List<GovernedResource> rows = governedResourceMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<GovernedResource>()
                        .eq(GovernedResource::getResourceType, type.name())
                        .in(projectId != null, GovernedResource::getProjectId, projectId != null && projectId > 0 ? List.of(projectId,0L) : List.of(0L)));
        List<Map<String, Object>> result = new ArrayList<>();
        for (GovernedResource row : rows) {
            if (row.getEffectiveVersionId() == null) continue;
            GovernedResourceVersion version = governedResourceVersionMapper.selectById(row.getEffectiveVersionId());
            if (version == null) continue;
            Map<String, Object> configuration = CanonicalJson.readMap(version.getSnapshotJson());
            String candidateCode = identity(configuration, type);
            if (code != null && !code.isBlank() && !code.equals(candidateCode)) continue;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", row.getResourceId());
            item.put("code", candidateCode);
            item.put("name", configuration.get(type.nameField));
            item.put("resourceType", type.name());
            item.put("projectId", row.getProjectId());
            item.put("status", row.getEffectiveStatus());
            if (type == TransferResourceType.DATA_OBJECT || type == TransferResourceType.MODEL) {
                item.put("fields", resourceFields(type.name(), row.getResourceId()));
            }
            result.add(item);
        }
        return result;
    }

    /**
     * 根据可见资源的真实主键补充源端标识。
     *
     * @param resourceType 治理资源类型
     * @param resourceId 业务资源主键
     * @return 名称和编码，无法读取时为空映射
     */
    public Map<String, String> sourceIdentity(String resourceType, Long resourceId) {
        if (accessGuard != null) accessGuard.requireResource(resourceType, "view");
        if (resourceId == null) return Map.of();
        try {
            return resourceIdentity(TransferResourceType.valueOf(resourceType.trim().toUpperCase(Locale.ROOT)), resourceId);
        } catch (RuntimeException invalid) {
            return Map.of();
        }
    }

    /**
     * 提供对象字段或模型输出的最小选择信息。
     *
     * @param resourceType 治理资源类型
     * @param resourceId 业务资源主键
     * @return 可供绑定的字段列表，不可用时为空
     */
    public List<Map<String, Object>> resourceFields(String resourceType, Long resourceId) {
        if (accessGuard != null) accessGuard.requireResource(resourceType, "view");
        boolean model = "MODEL".equalsIgnoreCase(resourceType);
        if (resourceId == null || (!model && !"DATA_OBJECT".equalsIgnoreCase(resourceType)) || adapterRegistry == null) {
            return List.of();
        }
        try {
            Map<String, Object> configuration = CanonicalJson.readMap(
                    adapterRegistry.require(model ? "MODEL" : "DATA_OBJECT").loadEffective(resourceId).snapshotJson());
            Object fields = configuration.get(model ? "outputFields" : "fields");
            if (!(fields instanceof List<?> list)) return List.of();
            List<Map<String, Object>> result = new ArrayList<>();
            for (Object value : list) {
                if (!(value instanceof Map<?, ?> raw)) continue;
                Map<String, Object> field = new LinkedHashMap<>();
                field.put("id", raw.get("id"));
                field.put("code", raw.get(model ? "fieldName" : "varCode"));
                field.put("name", raw.get(model ? "fieldLabel" : "varLabel"));
                field.put("type", raw.get(model ? "fieldType" : "varType"));
                result.add(field);
            }
            return result;
        } catch (RuntimeException ignored) {
            return List.of();
        }
    }

    /**
     * 从受治理的资源读出展示用身份，不用名称反查主键。
     *
     * @param type 迁移资源类型
     * @param resourceId 业务资源主键
     * @return 仅包含编码与名称的映射
     */
    private Map<String, String> resourceIdentity(TransferResourceType type, Long resourceId) {
        if (governedResourceMapper == null || governedResourceVersionMapper == null) return Map.of();
        if (consoleResources != null) consoleResources.require(type.name(), resourceId, "view");
        var row = governedResourceMapper.selectOne(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<GovernedResource>()
                .eq(GovernedResource::getResourceType, type.name()).eq(GovernedResource::getResourceId, resourceId));
        if (row == null || row.getEffectiveVersionId() == null) return Map.of();
        var version = governedResourceVersionMapper.selectById(row.getEffectiveVersionId());
        if (version == null) return Map.of();
        Map<String,Object> config = CanonicalJson.readMap(version.getSnapshotJson());
        Map<String,String> result = new LinkedHashMap<>();
        result.put("code", identity(config, type));
        result.put("name", config.get(type.nameField) == null ? null : String.valueOf(config.get(type.nameField)));
        return result;
    }

    /**
     * 读取嵌套配置时忽略非对象值。
     *
     * @param value 待检查的字段值
     * @return 键值映射，类型不符合时为空
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> object(Object value) {
        return value instanceof Map<?, ?> ? (Map<String, Object>) value : Map.of();
    }

    /**
     * 将依赖路径转换为迁移可读写的指针，并为内嵌 JSON 标注解析边界。
     *
     * @param path 配置字段路径
     * @return 斜杠分隔且已转义的路径
     */
    private String toPointer(String path) {
        if (path == null || !path.startsWith("$")) throw new IllegalArgumentException("上游引用路径无效: " + path);
        String value = path.substring(1);
        if (value.isEmpty()) return "/";
        StringBuilder pointer = new StringBuilder();
        String[] pieces = value.split("\\.");
        for (String piece : pieces) {
            if (piece.isBlank()) continue;
            int bracket = piece.indexOf('[');
                if (bracket >= 0) {
                appendPointer(pointer, piece.substring(0, bracket));
                int close = piece.indexOf(']', bracket);
                if (close < 0) throw new IllegalArgumentException("上游引用路径无效: " + path);
                    String bracketToken = piece.substring(bracket + 1, close);
                    if ("json".equalsIgnoreCase(bracketToken)) pointer.append("/@json");
                    else appendPointer(pointer, bracketToken);
            } else {
                if (!pointer.isEmpty() && JSON_FIELDS.contains(lastToken(pointer))) pointer.append("/@json");
                appendPointer(pointer, piece);
            }
        }
        return pointer.toString();
    }

    /**
     * 对单段属性名转义后追加到迁移指针。
     *
     * @param pointer 正在构建的路径
     * @param token 原始属性名或数组下标
     */
    private void appendPointer(StringBuilder pointer, String token) {
        if (token == null || token.isBlank()) return;
        pointer.append('/').append(token.replace("~", "~0").replace("/", "~1"));
    }

    /**
     * 从迁移指针取出末级属性并还原转义。
     *
     * @param pointer 指向配置属性或数组元素的转义路径
     * @return 末级路径片段
     */
    private String lastToken(StringBuilder pointer) {
        int slash = pointer.lastIndexOf("/");
        String token = slash < 0 ? pointer.toString() : pointer.substring(slash + 1);
        return token.replace("~1", "/").replace("~0", "~");
    }

    /**
     * 根据凭据配置状态及资源类型识别导入后需要目标环境复核的项目。
     *
     * @param type 迁移资源类型
     * @param configuration 待迁移的业务配置
     * @return 去重后的环境核验提示
     */
    private List<String> requiredEnvironmentFields(TransferResourceType type, Map<String, Object> configuration) {
        List<String> fields = new ArrayList<>();
        Object configured = configuration.get("_secretConfigured");
        if (configured instanceof Map<?, ?> map) map.forEach((key, present) -> { if (Boolean.TRUE.equals(present)) fields.add(String.valueOf(key)); });
        if ((type == TransferResourceType.FUNCTION)
                && ("JAVA".equalsIgnoreCase(String.valueOf(configuration.get("implType")))
                || "BEAN".equalsIgnoreCase(String.valueOf(configuration.get("implType"))))) {
            fields.add("目标环境需提供同名 Java 类或 Spring Bean");
        }
        if (type == TransferResourceType.DATABASE || type == TransferResourceType.SFTP || type == TransferResourceType.EXTERNAL_DATASOURCE
                || type == TransferResourceType.EXTERNAL_API) {
            fields.add("目标环境连接、地址和凭据需复核");
        }
        return fields.stream().distinct().toList();
    }

    /**
     * 为当前资源提取对应业务编码，供冲突检查展示。
     *
     * @param configuration 待迁移的业务配置
     * @param type 迁移资源类型
     * @return 资源编码文本，未配置时为空
     */
    private String identity(Map<String, Object> configuration, TransferResourceType type) {
        Object value = configuration.get(type.codeField);
        return value == null ? null : String.valueOf(value);
    }

    /**
     * 将数据对象字段引用定位到包内实际子项，避免按目标端同号字段推断。
     *
     * @param targetType 上游资源类型
     * @param targetId 目标资源主键
     * @param referencedValue 引用位置保存的字段主键
     * @param referencePath 引用在源配置中的字段路径
     * @param fieldPaths 按对象主键缓存的字段路径索引
     * @return 子字段在目标配置中的指针，普通资源引用返回 null
     */
    private String childPath(TransferResourceType targetType, long targetId, Object referencedValue,
                             String referencePath, Map<Long, Map<Long, String>> fieldPaths) {
        if (targetType != TransferResourceType.DATA_OBJECT
                || !DataObjectGovernanceReferences.isFieldReferencePath(referencePath)) return null;
        Long fieldId = longValue(referencedValue);
        var paths = fieldPaths.computeIfAbsent(targetId, id -> {
            var object = CanonicalJson.readMap(adapterRegistry.require(targetType.name()).loadEffective(id).snapshotJson());
            var result = new LinkedHashMap<Long, String>();
            if (object.get("fields") instanceof List<?> list) {
                for (int index = 0; index < list.size(); index++) {
                    if (list.get(index) instanceof Map<?, ?> field) {
                        Long fieldKey = longValue(field.get("id"));
                        if (fieldKey != null) result.putIfAbsent(fieldKey, "/fields/" + index + "/id");
                    }
                }
            }
            return result;
        });
        if (fieldId != null && paths.containsKey(fieldId)) return paths.get(fieldId);
        throw new IllegalArgumentException("离线导出引用的数据对象字段不存在: DATA_OBJECT:" + targetId
                + " 字段 " + referencedValue + "，引用路径 " + referencePath);
    }

    /**
     * 结合目标范围、配置差异和版本策略判定同码资源能否复用、覆盖或需改名。
     *
     * @param resource 当前迁移资源及引用描述
     * @param key 包含资源类型与源主键的迁移键
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @param targets 已经解析的导入目标
     * @param preserveSourceScope 是否保留来源项目和共享全局资源的范围
     * @param sharedResource 是否属于共享上游
     * @param modelFile 供内容核对的模型原件
     * @param review 收集本轮候选和差异证据的上下文
     * @return 冲突详情，无冲突时为空
     */
    private TransferConflict findConflict(TransferBundle.Resource resource, TransferKey key,
                                         TransferImportOptions options, Map<String, PreviewTarget> targets, boolean preserveSourceScope,
                                         boolean sharedResource, com.hengshucredit.rule.server.artifact.DecisionArtifactPackage.Component modelFile, Review review) {
        String code = identity(resource.configuration(), key.type());
        if (key.type() == TransferResourceType.PROJECT) {
            if ("GLOBAL".equals(options.normalizedScope())) {
                targets.put(resource.key(), new PreviewTarget(0L, Map.of(), true));
                return null;
            }
            if (!Boolean.TRUE.equals(options.createProject())) {
                Long bound = options.projectBindings() == null ? null : options.projectBindings().get(String.valueOf(key.id()));
                if (bound == null || bound <= 0) bound = options.targetProjectId();
                if (bound != null && bound > 0) {
                    targets.put(resource.key(), new PreviewTarget(bound, Map.of(), true));
                    if (!preserveSourceScope && "OVERWRITE".equals(options.normalizedResourceActions().getOrDefault(resource.key(), options.normalizedResourcePolicy()))) {
                        var fields = review.settings(resource, bound, targets);
                        if (!fields.fields().isEmpty()) {
                            review.add(resource, bound, bound, Map.of(), Map.of(), fields.fields(), fields.stamp());
                            return new TransferConflict(resource.key(), key.type().name(), code, "PROJECT_SETTINGS_CHANGED",
                                    "PROJECT:" + bound, "OVERWRITE", "将更新目标项目的附属配置");
                        }
                    }
                }
                return bound != null && bound > 0 ? null : new TransferConflict(resource.key(), key.type().name(), code,
                        "TARGET_PROJECT_REQUIRED", null, "SELECT_PROJECT", "请选择目标项目 ID 或新建项目，不能按源项目编码自动绑定");
            }
            if (options.projectCode() != null && !options.projectCode().isBlank()) code = options.projectCode().trim();
            else if ("SUFFIX".equals(options.normalizedResourcePolicy())) code += options.normalizedSuffix();
            if (code == null || governedResourceMapper == null || governedResourceVersionMapper == null) return null;
            List<GovernedResource> projects = governedResourceMapper.selectList(
                    new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<GovernedResource>()
                            .eq(GovernedResource::getResourceType, key.type().name()));
            for (GovernedResource candidate : projects) {
                if (candidate.getEffectiveVersionId() == null) continue;
                GovernedResourceVersion version = governedResourceVersionMapper.selectById(candidate.getEffectiveVersionId());
                if (version == null) continue;
                Map<String, Object> current = CanonicalJson.readMap(version.getSnapshotJson());
                if (!code.equals(identity(current, key.type()))) continue;
                return new TransferConflict(resource.key(), key.type().name(), code,
                        "CONFIG_CONFLICT", "PROJECT:" + candidate.getResourceId(), "SELECT_PROJECT",
                        "目标环境已存在同编码项目，请绑定已有项目或修改项目编码后新建");
            }
            return null;
        }
        boolean newProject = !"GLOBAL".equals(options.normalizedScope()) && Boolean.TRUE.equals(options.createProject());
        long targetProject = "GLOBAL".equals(options.normalizedScope()) ? 0L : options.targetProjectId() == null ? -1L : options.targetProjectId();
        if (!"GLOBAL".equals(options.normalizedScope()) && options.projectBindings() != null) {
            Long mapped = options.projectBindings().get(String.valueOf(resource.configuration().get("projectId")));
            if (mapped != null && mapped > 0) targetProject = mapped;
        }
        boolean updatingProject = preserveSourceScope && options.updatingSetProject();
        if (updatingProject && sharedResource) targetProject = 0;
        boolean protectedGlobal=Boolean.TRUE.equals(resource.configuration().get("_transferProtectedGlobal"));
        if(protectedGlobal) targetProject=0;
        if(resource.configuration().get("_transferGlobalDestination")!=null)
            targetProject=TransferVersionReferences.positive(resource.configuration().get("_transferGlobalDestination"));
        if(resource.configuration().get("_transferNewGlobalProject")!=null) return null;
        var selectedAction=options.decision(resource.key());
        boolean ownerExists=targetProject>=0 && (!newProject || targetProject==0 || resource.configuration().get("_transferGlobalDestination")!=null);
        if (protectedGlobal && !(key.type()==TransferResourceType.FUNCTION && TransferFunctionTargets.reserved(resource.configuration()))) {
            var existing = projectUpdates.find(key.type(),resource.configuration(),0,review.lock);
            if (existing==null || selectedAction!=null && selectedAction.targetId()!=null && existing.id()!=selectedAction.targetId())
                throw new IllegalArgumentException("内置资源仅能绑定目标环境的对应内容：" + code);
            var builtin = fixedVersions.builtin(resource,existing.id(),review.lock);
            if (builtin!=null) review.fixedHeads.put(resource.key(),builtin.getId());
            Map<String,Long> fields = key.type()==TransferResourceType.DATA_OBJECT
                    ? previewFieldIds(resource.configuration(),existing.configuration()) : Map.of();
            targets.put(resource.key(),new PreviewTarget(existing.id(),fields,true));
            return new TransferConflict(resource.key(),key.type().name(),code,"IDENTICAL",
                    key.type()+":"+existing.id(),"REUSE","复用目标环境内置资源");
        }
        if (selectedAction!=null && ownerExists && !options.fixedImport(resource) && "REUSE".equals(selectedAction.action())
                && !(key.type()==TransferResourceType.FUNCTION && TransferFunctionTargets.reserved(resource.configuration()))) {
            var desired=review.configuration(resource,targets,targetProject);
            var match=selectedAction.targetId()==null ? projectUpdates.find(key.type(),desired,targetProject,review.lock)
                    : projectUpdates.byId(key.type(),selectedAction.targetId(),targetProject,review.lock);
            if(match==null) throw TransferPlanIssue.resource(selectedAction,Map.of("resourceCode",code),"targetCode","没有可复用的目标内容");
            Map<String,Long> fields=switch(key.type()){
                case MODEL -> TransferModelFields.existingOutputPaths(resource.configuration(),match.configuration());
                case DATA_OBJECT -> previewFieldIds(resource.configuration(),match.configuration());
                default -> Map.of();
            };
            targets.put(resource.key(),new PreviewTarget(match.id(),fields,true));
            return new TransferConflict(resource.key(),key.type().name(),code,"REVIEWED_REUSE",key.type()+":"+match.id(),"REUSE","按审批选择复用现有内容");
        }
        if (options.fixedImport(resource) && ownerExists
                && !(key.type()==TransferResourceType.FUNCTION && TransferFunctionTargets.reserved(resource.configuration()))) {
            var desired = review.configuration(resource, targets, targetProject);
            var existing = selectedAction!=null && selectedAction.targetId()!=null ? projectUpdates.byId(key.type(),selectedAction.targetId(),targetProject,review.lock)
                    : projectUpdates.find(key.type(), desired, targetProject, review.lock);
            if (existing != null) {
                if (key.type()==TransferResourceType.EXTERNAL_API) {
                    desired.remove("projectId");
                    desired.remove("scope");
                }
                TransferProjectUpdate.preserveConnection(key.type(),desired,existing.configuration());
                var plan = fixedVersions.compare(resource, existing.id(), desired, modelFile, review.lock, selectedAction);
                review.comparisons.put(resource.key(),plan);
                if (selectedAction!=null && "REUSE".equals(selectedAction.action()) && (plan.same()==null
                        || selectedAction.targetVersion()!=null && !Objects.equals(plan.same(),plan.numbered())))
                    throw TransferPlanIssue.resource(selectedAction,Map.of("resourceCode",code),"targetVersion",
                            "所选版本与重绑后的制品不同，请选自动比对以新增独立版本");
                var configuration = plan.same() == null ? existing.configuration() : CanonicalJson.readMap(plan.same().getSnapshotJson());
                var fields = switch(key.type()) {
                    case MODEL -> TransferModelFields.existingOutputPaths(resource.configuration(),configuration);
                    case DATA_OBJECT -> previewFieldIds(resource.configuration(),configuration);
                    default -> Map.<String,Long>of();
                };
                targets.put(resource.key(), new PreviewTarget(existing.id(), fields, plan.same() != null));
                String target = key.type() + ":" + existing.id();
                if (plan.same() != null) {
                    review.matchedHeads.put(resource.key(),plan.same().getId());
                    review.fixedHeads.put(resource.key(), key.type() == TransferResourceType.RULE
                            ? versionTransfers.ruleBinding(existing.id(),plan.same().getDisplayVersion()) : plan.same().getId());
                    return new TransferConflict(resource.key(),key.type().name(),code,"IDENTICAL",target,
                            "REUSE","复用已匹配的目标固定版本 v" + plan.same().getDisplayVersion());
                }
                return new TransferConflict(resource.key(),key.type().name(),code,"FIXED_VERSION",target,
                        "NEW_FIXED", "新建独立业务版本，保留生产最新版和原有固定引用");
            }
        }
        if (selectedAction!=null && selectedAction.targetId()!=null && ownerExists && !"CREATE".equals(selectedAction.action())) {
            var desired=review.configuration(resource,targets,targetProject);
            var target=projectUpdates.byId(key.type(),selectedAction.targetId(),targetProject,review.lock);
            if ("OVERWRITE".equals(selectedAction.action()) || "NEW_VERSION".equals(selectedAction.action())) {
                var fields=switch(key.type()) {
                    case MODEL -> TransferModelFields.existingOutputPaths(resource.configuration(),target.configuration());
                    case DATA_OBJECT -> previewFieldIds(resource.configuration(),target.configuration());
                    default -> Map.<String,Long>of();
                };
                var delta=key.type()==TransferResourceType.RULE ? review.rule(resource,desired,target.id(),targets).fields()
                        : TransferResourceComparison.differences(key.type(),desired,target.configuration());
                boolean same=delta.isEmpty() && "ACTIVE".equals(target.status());
                targets.put(resource.key(),new PreviewTarget(target.id(),fields,same));
                if (!same) review.add(resource,target.id(),targetProject,desired,target.configuration(),delta,target.secretDigest());
                return new TransferConflict(resource.key(),key.type().name(),code,same?"IDENTICAL":"PROJECT_UPDATE_SELECTED",key.type()+":"+target.id(),
                        same?"REUSE":"OVERWRITE",same?"复用相同内容":"按审批方案写入所选目标");
            }
        }
        if (key.type() == TransferResourceType.FUNCTION) {
            boolean platform = TransferFunctionTargets.reserved(resource.configuration());
            boolean shared = preserveSourceScope && "GLOBAL".equals(resource.configuration().get("scope"));
            if (platform || shared || options.updateFunctions()) {
                long owner = platform || shared ? 0L : targetProject;
                var incoming = review.configuration(resource, targets, owner);
                var match = functionTargets.resolve(resource.configuration(), incoming, owner, options.updateFunctions(),
                        preserveSourceScope, review.lock);
                if (match != null) {
                    if (match.reused() || match.update()) targets.put(resource.key(), new PreviewTarget(match.id(), Map.of(), match.reused()));
                    if (match.reused()) {
                    if (fixedVersions!=null && resource.configuration().containsKey(TransferFreeze.META)) {
                        var builtin = fixedVersions.builtin(resource, match.id(), review.lock);
                        if (builtin!=null) review.fixedHeads.put(resource.key(),builtin.getId());
                    }
                    return null;
                }
                    if (match.update()) review.add(resource, match.id(), owner, incoming, match.current(),
                            TransferResourceComparison.differences(key.type(), incoming, match.current()), "");
                    return new TransferConflict(resource.key(), key.type().name(), code, match.type(),
                            match.id() == null ? null : "FUNCTION:" + match.id(), match.action(), match.message());
                }
            }
        }
        if (updatingProject && key.type() != TransferResourceType.RULE_VERSION) {
            var incoming = review.configuration(resource, targets, targetProject);
            var match = projectUpdates.find(key.type(), incoming, targetProject, review.lock);
            if (match != null) {
                TransferProjectUpdate.preserveConnection(key.type(), incoming, match.configuration());
                String action = TransferProjectUpdate.action(key.type(), incoming, match.configuration(), match.status(), sharedResource,modelFile);
                var extras = sharedResource ? new TransferPageSettings.Review(List.of(), "") : review.settings(resource, match.id(), targets);
                var changes = new ArrayList<>(extras.fields());
                String comparisonStamp = java.util.Objects.toString(match.secretDigest(), "") + extras.stamp();
                if (key.type() == TransferResourceType.RULE && "OVERWRITE".equals(action)) {
                    var rule = review.rule(resource, incoming, match.id(), targets);
                    changes.addAll(rule.fields());
                    comparisonStamp += rule.stamp();
                    if (changes.isEmpty()) action = "REUSE";
                } else if ("OVERWRITE".equals(action)) changes.addAll(TransferResourceComparison.differences(key.type(), incoming, match.configuration()));
                else if ("REUSE".equals(action) && !changes.isEmpty()) action = "OVERWRITE";
                Map<String,Long> fields = new LinkedHashMap<>();
                if (key.type() == TransferResourceType.DATA_OBJECT) fields.putAll(previewFieldIds(resource.configuration(), match.configuration()));
                if (key.type() == TransferResourceType.MODEL) fields.putAll(TransferModelFields.existingOutputPaths(resource.configuration(), match.configuration()));
                if (!"BLOCK".equals(action)) targets.put(resource.key(), new PreviewTarget(match.id(),fields,"REUSE".equals(action)));
                if ("REUSE".equals(action)) return null;
                if ("OVERWRITE".equals(action) && projectUpdates.hasPendingDraft(key.type(),match.id()))
                    return new TransferConflict(resource.key(),key.type().name(),code,"PENDING_DRAFT",key.type().name() + ":" + match.id(),"BLOCK",code + " 已有编辑或审批中的草稿");
                if ("OVERWRITE".equals(action)) review.add(resource, match.id(), targetProject, incoming, match.configuration(), changes, comparisonStamp);
                return new TransferConflict(resource.key(),key.type().name(),code,
                        "BLOCK".equals(action) ? "INCOMPATIBLE_RESOURCE" : "PROJECT_UPDATE_SELECTED",key.type().name() + ":" + match.id(),action,
                        "BLOCK".equals(action) ? code + " 的范围、类型或函数配置不允许覆盖" : code + " 将更新至所选项目，保留目标 ID");
            }
        }
        if (code == null || governedResourceMapper == null || governedResourceVersionMapper == null) return null;
        if (newProject && key.type() != TransferResourceType.RULE) return null;
        com.hengshucredit.rule.model.entity.RuleDefinition occupiedRule = key.type() == TransferResourceType.RULE && ruleDefinitionMapper != null
                ? ruleDefinitionMapper.selectOne(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.hengshucredit.rule.model.entity.RuleDefinition>()
                .eq(com.hengshucredit.rule.model.entity.RuleDefinition::getRuleCode, code)) : null;
        // 整包复核时已应用用户确认的目标编码，不可等到审批通过后再改名或失败。
        if (occupiedRule != null && selectedAction != null && ("CREATE".equals(selectedAction.action())
                || newProject || !Objects.equals(occupiedRule.getProjectId(), targetProject))) {
            throw occupiedRuleCode(selectedAction, code);
        }
        if (occupiedRule != null && (newProject || !java.util.Objects.equals(occupiedRule.getProjectId(), targetProject))) {
            return ruleCodeConflict(resource, code, occupiedRule.getId());
        }
        if (newProject) return null;
        if (targetProject < 0) return new TransferConflict(resource.key(), key.type().name(), code,
                "TARGET_PROJECT_REQUIRED", null, "SELECT_PROJECT", "项目级资源需要先选择目标项目");
        var incoming = review.configuration(resource, targets, targetProject);
        String targetCode = identity(incoming, key.type());
        for (GovernedResource candidate : review.candidates(key.type(), targetProject, targetCode)) {
            GovernedResourceVersion version = review.version(candidate);
            if (version == null) continue;
            Map<String, Object> current = CanonicalJson.readMap(version.getSnapshotJson());
            if (key.type() == TransferResourceType.DATA_OBJECT) {
                current = CanonicalJson.readMap(adapterRegistry.require(key.type().name()).loadEffective(candidate.getResourceId()).snapshotJson());
            }
            if (!targetCode.equals(identity(current, key.type()))) continue;
            if (key.type() == TransferResourceType.EXTERNAL_API && resource.references().stream().anyMatch(ref -> "/datasourceId".equals(ref.path()))
                    && !Objects.equals(longValue(incoming.get("datasourceId")), longValue(current.get("datasourceId")))) continue;
            if (key.type() == TransferResourceType.MODEL && secretCodec != null) {
                current = secretCodec.restore(new ResourceSnapshot(version.getSnapshotJson(), candidate.getEffectiveStatus(),
                        version.getSecretPayloadCiphertext(), version.getSecretDigest()));
            }
            String conflictType = TransferResourceComparison.importConflict(key.type(), incoming, current, new ResourceSnapshot(version.getSnapshotJson(),
                    candidate.getEffectiveStatus(), version.getSecretPayloadCiphertext(), version.getSecretDigest()), adapterRegistry, modelFile);
            String defaultAction = key.type() == TransferResourceType.VARIABLE
                    ? options.normalizedVariablePolicy() : options.normalizedResourcePolicy();
            String action = options.normalizedResourceActions().getOrDefault(resource.key(), defaultAction);
            boolean canReuse = key.type() == TransferResourceType.VARIABLE
                    ? TransferResourceComparison.reusable(key.type(), incoming, current, candidate.getEffectiveStatus())
                    : "IDENTICAL".equals(conflictType);
            boolean legacyConnectionOverwrite = "OVERWRITE".equals(action) && options.overwriteSelection() == null
                    && Set.of(TransferResourceType.DATABASE, TransferResourceType.SFTP, TransferResourceType.EXTERNAL_API,
                              TransferResourceType.EXTERNAL_DATASOURCE).contains(key.type());
            boolean sameForSuffix = "IDENTICAL".equals(conflictType);
            if ("SUFFIX".equals(action) && key.type() == TransferResourceType.RULE) {
                sameForSuffix = "ACTIVE".equals(candidate.getEffectiveStatus())
                        && java.util.Objects.equals(current.get("modelType"), incoming.get("modelType"))
                        && review.rule(resource, incoming, candidate.getResourceId(), targets).fields().isEmpty();
            }
            if ("SUFFIX".equals(action) && sameForSuffix && review.settings(resource, candidate.getResourceId(), targets).fields().isEmpty()) {
                conflictType = "IDENTICAL";
                action = "REUSE";
                canReuse = true;
            }
            if ("OVERWRITE".equals(action)) {
                if ("TYPE_CONFLICT".equals(conflictType) || key.type() == TransferResourceType.RULE &&
                        !java.util.Objects.equals(current.get("modelType"), incoming.get("modelType")))
                    return new TransferConflict(resource.key(),key.type().name(),code,"TYPE_CONFLICT",key.type().name() + ":" + candidate.getResourceId(),"SUFFIX","目标资源类型不兼容，请更改策略");
                var extras = review.settings(resource, candidate.getResourceId(), targets);
                var changes = new ArrayList<>(extras.fields());
                String stamp = candidate.getEffectiveVersionId() + ":" + version.getSecretDigest() + ":" + extras.stamp();
                if (key.type() == TransferResourceType.RULE) {
                    var rule = review.rule(resource, incoming, candidate.getResourceId(), targets);
                    changes.addAll(rule.fields());
                    stamp += rule.stamp();
                } else if (!"IDENTICAL".equals(conflictType)) {
                    changes.addAll(TransferResourceComparison.differences(key.type(), incoming, current));
                    if (changes.isEmpty()) changes.add(conflictType);
                }
                if (changes.isEmpty()) {
                    conflictType = "IDENTICAL";
                    action = "REUSE";
                    canReuse = true;
                } else {
                    review.add(resource, candidate.getResourceId(), targetProject, incoming, current, changes, stamp);
                }
            }
            if (("REUSE".equals(action) && canReuse) || "OVERWRITE".equals(action)) {
                boolean reused = "REUSE".equals(action) && canReuse;
                Map<String, Long> childIds = key.type() == TransferResourceType.DATA_OBJECT
                        ? previewFieldIds(resource.configuration(), current) : Map.of();
                if (key.type() == TransferResourceType.MODEL && !reused)
                    childIds = TransferModelFields.existingOutputPaths(resource.configuration(), current);
                if (key.type() == TransferResourceType.MODEL && reused) {
                    var fields = TransferModelFields.outputMapping(resource.configuration(), current);
                    Map<String,Long> modelChildren = new LinkedHashMap<>();
                    fields.forEach((source, actual) -> modelChildren.put(TransferModelFields.outputPath(resource.configuration(), source), actual));
                    childIds = modelChildren;
                }
                targets.put(resource.key(), new PreviewTarget(candidate.getResourceId(), childIds, reused));
            }
            if ("REUSE".equals(action) && !canReuse) action = "SUFFIX";
            return new TransferConflict(resource.key(), key.type().name(), code, conflictType,
                    key.type().name() + ":" + candidate.getResourceId(), legacyConnectionOverwrite && "IDENTICAL".equals(conflictType) ? "OVERWRITE" : action,
                    canReuse ? "目标环境已存在可复用的同编码资源，请确认复用、覆盖或添加后缀"
                            : "同编码资源的类型、配置、状态或环境凭据未匹配，不能复用；请更改为覆盖或添加后缀（类型冲突只能添加后缀）");
        }
        if (occupiedRule != null && selectedAction != null) throw occupiedRuleCode(selectedAction, code);
        return occupiedRule == null ? null : ruleCodeConflict(resource, code, occupiedRule.getId());
    }

    private static TransferPlanIssue occupiedRuleCode(TransferImportDecisions.Row row, String code) {
        return TransferPlanIssue.resource(row, Map.of("resourceCode", code), "targetCode",
                "目标规则编码已被占用，请在核对表中填写未使用的编码：" + code);
    }

    /**
     * 为跨项目或未发布规则的全库编码冲突提示新建并追加后缀。
     *
     * @param resource 当前迁移资源及引用描述
     * @param code 被占用的规则编码
     * @param existingId 已匹配的目标主键，新建时为空
     * @return 禁止跨项目复用或覆盖的冲突提示
     */
    private TransferConflict ruleCodeConflict(TransferBundle.Resource resource, String code, Long existingId) {
        return new TransferConflict(resource.key(), "RULE", code, "RULE_CODE_CONFLICT", "RULE:" + existingId, "SUFFIX",
                "规则编码在全库唯一；其他项目或未发布规则已使用该编码，请选择新建并追加后缀，不能跨项目复用或覆盖");
    }

    /**
     * 在副本中先替换已知上游身份和自动计费编码，供预检按目标内容比较。
     *
     * @param resource 当前迁移资源及引用描述
     * @param targets 已经解析的导入目标
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @return 重写后的候选配置
     */
    private Map<String, Object> previewConfiguration(TransferBundle.Resource resource, Map<String, PreviewTarget> targets,
                                                     TransferImportOptions options) {
        Map<String, Object> value = TransferBundle.copyConfiguration(resource.configuration());
        TransferFreeze.strip(value);
        var versionPaths = new LinkedHashSet<String>();
        for (var version : TransferVersionReferences.scan(resource.configuration())) {
            versionPaths.add(version.path());
            versionPaths.addAll(version.ownedPaths());
        }
        for (TransferBundle.Reference reference : resource.references()) {
            if (versionPaths.contains(reference.path())) continue;
            PreviewTarget target = targets.get(reference.targetKey());
            Object replacement = "UNRESOLVED_TARGET:" + reference.targetKey();
            if (reference.external()) {
                Long bound = reference.childPath() == null ? options.normalizedResourceBindings().get(reference.targetKey())
                        : options.normalizedFieldBindings().get(TransferSelection.referenceKey(resource.key(), reference));
                if (bound != null) replacement = bound;
            } else if (target != null) {
                if (reference.childPath() == null) replacement = target.id();
                else {
                    Long childId = target.childIds().get(reference.childPath());
                    if (childId != null) replacement = childId;
                }
            }
            if (resource.key().startsWith("RULE:") && reference.targetKey().startsWith("VARIABLE:")
                    && reference.childPath() == null && replacement instanceof Long targetId && adapterRegistry != null)
                TransferJsonPath.replace(value, reference.path(), targetId, owner -> OfflineResourceImportService.completeVariableType(owner, reference.path(), () -> {
                    var snapshot = adapterRegistry.require("VARIABLE").loadEffective(targetId);
                    return java.util.Objects.toString(CanonicalJson.readMap(snapshot.snapshotJson()).get("varType"), "");
                }));
            else TransferJsonPath.replace(value, reference.path(), replacement);
        }
        if (resource.key().startsWith("BILLING_CONFIG:") && "API".equals(value.get("billingTarget"))
                && ("API_" + resource.configuration().get("targetRefId")).equals(value.get("billingCode"))) {
            if (value.get("targetRefId") instanceof Number id) TransferResourceComparison.rebindApiBilling(value, id.longValue());
            else value.put("billingCode", "API_" + value.get("targetRefId"));
        }
        return value;
    }

    /**
     * 通过对象完整结构匹配字段，按包内字段顺序建立预览索引。
     *
     * @param source 源资源配置
     * @param target 目标资源配置
     * @return 源字段 JSON 路径到真实目标主键的映射
     */
    private Map<String, Long> previewFieldIds(Map<String, Object> source, Map<String, Object> target) {
        Map<Long, Long> ids = TransferObjectFieldIndex.of(source).matchingIds(TransferObjectFieldIndex.of(target));
        Map<String, Long> result = new LinkedHashMap<>();
        if (source.get("fields") instanceof List<?> fields) {
            for (int i = 0; i < fields.size(); i++) {
                Map<?, ?> field = (Map<?, ?>) fields.get(i);
                Long targetId = ids.get(Long.valueOf(String.valueOf(field.get("id"))));
                if (targetId != null) result.put("/fields/" + i + "/id", targetId);
            }
        }
        return result;
    }

    /**
     * 补齐附属配置涉及的规则 ID 后比较目标设置。
     *
     * @param resource 当前迁移资源及引用描述
     * @param targetId 目标资源主键
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @param included 本次包含的资源索引
     * @param mapped 已确定的源键到目标主键映射
     * @param lock 是否为后续写入锁定目标记录
     * @return 附属配置差异字段及核验标记
     */
    TransferPageSettings.Review reviewSettings(TransferBundle.Resource resource, long targetId, TransferImportOptions options,
                                             Map<String,TransferBundle.Resource> included, Map<String,Long> mapped, boolean lock) {
        if (resource.pageSettings().isEmpty()) return new TransferPageSettings.Review(List.of(), "");
        var ids = new LinkedHashMap<>(mapped);
        // 附属用例在整包写入后处理，上下文规则可能位于变量之后，预检仍按实际目标 ID 比较。
        for (var setting : resource.pageSettings()) {
            if (setting.get("contextDefinitionId") == null) continue;
            String ruleKey = "RULE:" + setting.get("contextDefinitionId");
            var rule = included.get(ruleKey);
            if (ids.containsKey(ruleKey) || rule == null || Boolean.TRUE.equals(options.createProject()) || ruleDefinitionMapper == null) continue;
            if (!options.updatingSetProject() && "SUFFIX".equals(options.normalizedResourceActions().getOrDefault(ruleKey, options.normalizedResourcePolicy()))) continue;
            Long owner = "GLOBAL".equals(options.normalizedScope()) ? Long.valueOf(0L) : options.targetProjectId();
            if (options.projectBindings() != null) owner = options.projectBindings().getOrDefault(String.valueOf(rule.configuration().get("projectId")), owner);
            var match = ruleDefinitionMapper.selectOne(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.hengshucredit.rule.model.entity.RuleDefinition>()
                    .eq(com.hengshucredit.rule.model.entity.RuleDefinition::getRuleCode, rule.configuration().get("ruleCode"))
                    .eq(com.hengshucredit.rule.model.entity.RuleDefinition::getProjectId, owner));
            if (match != null) ids.put(ruleKey, match.getId());
        }
        return pageSettings.review(resource, targetId, ids, lock);
    }

    /**
     * 一轮迁移预检的复核上下文。缓存各目标范围的同码候选，记录配置差异、覆盖令牌和期望内容摘要。
     */
    private final class Review {
        /**
         * 将候选查询缓存限制在同一资源类别与项目内，避免跨项目误用同名配置。
         *
         * @param type 目标资源类别
         * @param projectId 目标项目主键，全局范围使用零
         */
        private record Scope(TransferResourceType type, long projectId) {}
        private final Map<Scope, Map<String, List<GovernedResource>>> byCode = new LinkedHashMap<>();
        private final Map<Long, GovernedResourceVersion> variableHeads = new LinkedHashMap<>();
        private final Set<TransferResourceType> repeated = java.util.EnumSet.noneOf(TransferResourceType.class);

        private GovernedResourceVersion version(GovernedResource row) {
            Long id = row.getEffectiveVersionId();
            if (id == null) return null;
            var loaded = variableHeads.get(id);
            return loaded != null ? loaded : governedResourceVersionMapper.selectById(id);
        }

        // 只索引本轮预检中有权查看的候选行。按编码筛选后仍按真实 ID 加载并比较，保留同码 API 的数据源校验。
        /**
         * 在一次预览中按资源类型和项目缓存同编码候选，避免反复全量查询。
         *
         * @param type 迁移资源类型
         * @param project 目标项目主键
         * @param code 待匹配的资源编码
         * @return 当前范围内的同码治理记录
         */
        List<GovernedResource> candidates(TransferResourceType type, long project, String code) {
            var scope = new Scope(type, project);
            var index = byCode.get(scope);
            if (index == null) {
                var rows = governedResourceMapper.selectList(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<GovernedResource>()
                        .eq(GovernedResource::getResourceType, type.name()).eq(GovernedResource::getProjectId, project).last(lock, "FOR UPDATE"));
                if (!repeated.contains(type)) return rows;
                index = new LinkedHashMap<>();
                if (type == TransferResourceType.VARIABLE) {
                    variableHeads.putAll(new TransferSnapshots(governedResourceMapper, governedResourceVersionMapper)
                            .load(rows.stream().map(GovernedResource::getEffectiveVersionId).toList()));
                }
                for (var row : rows) {
                    if (row.getEffectiveVersionId() == null) continue;
                    var version = type == TransferResourceType.VARIABLE ? variableHeads.get(row.getEffectiveVersionId())
                            : governedResourceVersionMapper.selectById(row.getEffectiveVersionId());
                    if (version == null) continue;
                    String snapshot = type == TransferResourceType.DATA_OBJECT
                            ? adapterRegistry.require(type.name()).loadEffective(row.getResourceId()).snapshotJson()
                            : version.getSnapshotJson();
                    String candidateCode = identity(CanonicalJson.readMap(snapshot), type);
                    index.computeIfAbsent(candidateCode, ignored -> new ArrayList<>()).add(row);
                }
                byCode.put(scope, index);
            }
            return index.getOrDefault(code, List.of());
        }

        final String digest;
        final TransferImportOptions options;
        final boolean lock;
        final Map<String,TransferBundle.Resource> included;
        final List<TransferOverwriteCandidate> items = new ArrayList<>();
        final Map<String,String> desiredSignatures = new LinkedHashMap<>();
        final Map<String,Long> fixedHeads = new LinkedHashMap<>();
        private final Map<String,TransferFixedVersionPlan.Choice> comparisons = new LinkedHashMap<>();
        private final Map<String,Long> matchedHeads = new LinkedHashMap<>();

        /**
         * 初始化当前预检的覆盖复核状态并识别重复出现的资源类别。
         *
         * @param digest 迁移包内容摘要
         * @param options 目标范围、逐项策略和显式绑定等导入选项
         * @param lock 是否为后续写入锁定目标记录
         * @param included 本次包含的资源索引
         */
        Review(String digest, TransferImportOptions options, boolean lock, Map<String,TransferBundle.Resource> included) {
            this.digest = digest;
            this.options = options;
            this.lock = lock;
            this.included = included;
            var seen = java.util.EnumSet.noneOf(TransferResourceType.class);
            for (String key : included.keySet()) {
                var type = TransferKey.parse(key).type();
                if (!seen.add(type)) repeated.add(type);
            }
        }

        /**
         * 合并预检成功的目标与显式外部绑定，供引用重写。
         *
         * @param targets 已经解析的导入目标
         * @return 源键到目标主键的完整映射
         */
        Map<String,Long> mappedIds(Map<String, PreviewTarget> targets) {
            var ids = new LinkedHashMap<>(options.normalizedResourceBindings());
            targets.forEach((key, target) -> ids.put(key, target.id()));
            return ids;
        }

        /**
         * 比较单项资源附带的页面设置，无附属项时跳过读取。
         *
         * @param resource 当前迁移资源及引用描述
         * @param targetId 目标资源主键
         * @param targets 已经解析的导入目标
         * @return 设置差异及其核验标记
         */
        TransferPageSettings.Review settings(TransferBundle.Resource resource, long targetId, Map<String, PreviewTarget> targets) {
            if (resource.pageSettings().isEmpty()) return new TransferPageSettings.Review(List.of(), "");
            return reviewSettings(resource, targetId, options, included, mappedIds(targets), lock);
        }

        /**
         * 在已匹配的目标身份上预演普通及版本引用重写，无法确定版本时显式标记。
         *
         * @param resource 当前迁移资源及引用描述
         * @param targets 已经解析的导入目标
         * @param owner 目标项目主键
         * @return 本次比较所用的候选配置
         */
        Map<String,Object> configuration(TransferBundle.Resource resource, Map<String,PreviewTarget> targets, long owner) {
            var resolved = previewConfiguration(resource, targets, options);
            if (!TransferVersionReferences.scan(resource.configuration()).isEmpty()) {
                Map<String, Map<Long,Long>> children = new LinkedHashMap<>();
                for (var ref : resource.versionReferences()) {
                    String key = TransferVersionService.includedVersion(ref, included);
                    if (key == null) continue;
                    var target = targets.get(key);
                    if (target == null || !target.reused()) {
                        resolved.put("_unresolvedTransferVersion", true);
                        return resolved;
                    }
                    Map<Long,Long> fields = new LinkedHashMap<>();
                    target.childIds().forEach((path, id) -> fields.put(longValue(TransferJsonPath.read(included.get(key).configuration(), path)), id));
                    children.put(key, fields);
                }
                try {
                    versionTransfers.rewrite(resolved, resource, options, mappedIds(targets), owner, included, children, fixedHeads);
                } catch (IllegalArgumentException | IllegalStateException unresolved) {
                    resolved.put("_unresolvedTransferVersion", true);
                }
            }
            return resolved;
        }

        /**
         * 比较规则设计和输入输出契约，涉及待变更的上游时避免过早判定为相同。
         *
         * @param resource 当前迁移资源及引用描述
         * @param incoming 按目标身份改写后的导入配置
         * @param targetId 目标资源主键
         * @param targets 已经解析的导入目标
         * @return 差异字段与当前目标的核验标记
         */
        TransferPageSettings.Review rule(TransferBundle.Resource resource, Map<String,Object> incoming, long targetId,
                                          Map<String,PreviewTarget> targets) {
            // 待写入的上游可能在同一事务中生成新的版本或字段 ID，不能以当前生产依赖提前判定规则相同。
            boolean changing = resource.references().stream().anyMatch(ref -> !ref.external() && !ref.targetKey().startsWith("PROJECT:")
                    && (targets.get(ref.targetKey()) == null || !targets.get(ref.targetKey()).reused()));
            if (incoming.containsKey("_unresolvedTransferVersion")) return new TransferPageSettings.Review(List.of("固定版本依赖"), "");
            if (changing || draftService == null || resource.references().stream().anyMatch(ref -> ref.external()
                    && (!options.normalizedResourceBindings().containsKey(ref.targetKey())
                    || ref.childPath() != null && !options.normalizedFieldBindings().containsKey(TransferSelection.referenceKey(resource.key(),ref)))))
                return new TransferPageSettings.Review(List.of("规则设计或依赖"), "");
            var comparison = draftService.compareImport(targetId, incoming, !Boolean.TRUE.equals(options.publishRules())
                    && !options.updatingSetProject());
            return new TransferPageSettings.Review(comparison.differences(), comparison.stamp());
        }

        /**
         * 为普通生产版本登记待复核的覆盖项。
         *
         * @param resource 当前迁移资源及引用描述
         * @param id 目标业务主键
         * @param owner 目标项目主键
         * @param incoming 按目标身份改写后的导入配置
         * @param current 当前目标配置
         * @param changed 已确认变化的配置项
         * @param stamp 目标当前状态的核验标记
         */
        void add(TransferBundle.Resource resource, long id, long owner, Map<String,Object> incoming, Map<String,Object> current,
                 List<String> changed, String stamp) {
            add(resource,id,owner,incoming,current,changed,stamp,null);
        }

        /**
         * 绑定包摘要、源键、目标身份和差异信息生成覆盖令牌，记录可选业务版本号。
         *
         * @param resource 当前迁移资源及引用描述
         * @param id 目标业务主键
         * @param owner 目标项目主键
         * @param incoming 按目标身份改写后的导入配置
         * @param current 当前目标配置
         * @param changed 本次差异字段列表
         * @param stamp 当前配置核验标记
         * @param optionalFixedVersion 要覆盖的固定版本号，普通版本传 null
         */
        void add(TransferBundle.Resource resource, long id, long owner, Map<String,Object> incoming, Map<String,Object> current,
                 List<String> changed, String stamp, Integer optionalFixedVersion) {
            TransferResourceType type = TransferKey.parse(resource.key()).type();
            var fields = changed.isEmpty() ? List.of("配置状态") : changed.stream()
                    .map(field -> "_unresolvedTransferVersion".equals(field) ? "固定版本依赖" : field).distinct().sorted().toList();
            var target = type + ":" + id;
            var targetState = new LinkedHashMap<>(current);
            if (targetState.get("modelContent") instanceof String file) targetState.put("modelContent", ModelFileStore.contentDigest(file));
            var desired = TransferResourceComparison.normalize(type, incoming);
            if (type == TransferResourceType.FUNCTION)
                desiredSignatures.put(resource.key(), confirmationSigner.sign("offline-transfer-desired-function-v1",
                        CanonicalJson.write(List.of(target, owner, desired))));
            String token = confirmationSigner.sign("offline-transfer-overwrite-v1", CanonicalJson.write(
                    List.of(digest, resource.key(), target, owner, fields, Objects.toString(stamp,""),
                            desired, targetState,
                            options.normalizedVersionBindings(), options.normalizedResourceBindings(), options.normalizedFieldBindings())));
            items.add(new TransferOverwriteCandidate(resource.key(), target, type.name(),
                    identity(resource.configuration(), type), owner, fields, token, optionalFixedVersion));
        }
    }

    /**
     * 描述预检中已匹配的目标，供后续资源在比较前重写上游引用。
     *
     * @param id 目标业务主键
     * @param childIds 源配置内子字段路径到实际目标 ID 的映射
     * @param reused 是否可以直接使用已有配置
     */
    private record PreviewTarget(Long id, Map<String, Long> childIds, boolean reused) { }

}
