package com.hengshucredit.rule.server.transfer;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hengshucredit.rule.model.dto.GovernanceReviewRequest;
import com.hengshucredit.rule.model.dto.GovernanceSubmitRequest;
import com.hengshucredit.rule.model.dto.RuleListRecordChangeRequest;
import com.hengshucredit.rule.model.entity.OfflineTransferLog;
import com.hengshucredit.rule.model.entity.RuleListRecord;
import com.hengshucredit.rule.model.entity.RuleRevision;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.governance.GovernanceApprovalService;
import com.hengshucredit.rule.server.mapper.RuleRevisionMapper;
import com.hengshucredit.rule.server.mapper.RuleProjectMapper;
import com.hengshucredit.rule.model.entity.RuleProject;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.security.ConsoleResourceAccess;
import com.hengshucredit.rule.server.service.OfflineTransferLogService;
import com.hengshucredit.rule.server.service.RuleListChangeBatchService;
import jakarta.annotation.Resource;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** 子包使用彼此独立的源 ID 空间；整个合集在同一个数据库事务中生效。 */
@Service
@RequiredArgsConstructor
public class TransferProjectSetService {
    private static final int MAX_BYTES = 512 * 1024 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper();
    private final OfflineResourceTransferService transfer;
    private final OfflineResourceImportService importer;
    private final OfflineTransferLogService logs;
    private final TransferInstallationBindings installation;

    @Resource private RuleListChangeBatchService changes;
    @Resource private GovernanceApprovalService approvals;
    @Resource private ConsoleResourceAccess access;

    /**
     * 项目子包主动声明的名单演示记录，只允许写入本次新建且未跳过的项目名单。
     *
     * @param libraryKey 包内名单库的资源键
     * @param itemType 名单内容类型
     * @param itemContent 待添加的样例值
     * @param reason 样例说明或加入原因
     */
    public record ExampleRecord(String libraryKey, String itemType, String itemContent, String reason) { }
    @Resource private RuleRevisionMapper revisions;

    @Resource private ConsoleProjectAccess projectAccess;
    @Resource private RuleProjectMapper projectMapper;

    /**
     * 仅解析合集头部清单，供导入前选择项目成员。
     *
     * @param file 上传的项目合集归档
     * @return 包含成员编码的清单
     */
    Map<String,Object> inventory(java.nio.file.Path file) {
        try(var zip=new ZipInputStream(new java.io.BufferedInputStream(Files.newInputStream(file)))) {
            var manifest=JSON.readValue(read(zip,"project-set.json",64*1024),Manifest.class);
            if (!"TIANSHU_PROJECT_SET_V1".equals(manifest.format()) || manifest.projects()==null || manifest.projects().isEmpty())
                throw new IllegalArgumentException("项目合集清单无效");
            return Map.of("members",manifest.projects().stream().map(member->Map.of("code",member.code())).toList());
        } catch(IOException e) { throw new IllegalArgumentException("读取项目合集清单失败",e); }
    }

    /**
     * 合集清单中的项目成员声明，读取子包时核对实际项目和文件摘要。
     *
     * @param code 项目编码
     * @param sha256 原始子包的内容摘要
     * @param records 明确附带的名单样例
     * @param restorePublished 是否根据来源发布状态恢复发布步骤
     */
    public record Member(String code, String sha256, List<ExampleRecord> records, boolean restorePublished) {
        /**
         * 固化子包身份与随包名单样例，未携带样例时使用空列表。
         *
         * @param code 项目成员编码
         * @param sha256 子包完整内容摘要
         * @param records 明确提供的名单样例
         * @param restorePublished 是否保留来源发布意图
         */
        public Member { records = records == null ? List.of() : List.copyOf(records); }
    }
    /**
     * 按顺序声明合集包含的全部子包，实际归档条目须与清单逐项匹配。
     *
     * @param format 受支持的合集格式标识
     * @param projects 按归档排列的项目成员
     */
    public record Manifest(String format, List<Member> projects) { }
    /**
     * 迁移血缘图中的包内关联，用于从依赖方追溯上游位置。
     *
     * @param targetKey 上游资源的包内键
     * @param path 发生引用的字段路径或用例上下文
     */
    public record LineageReference(String targetKey, String path) { }
    /**
     * 一个项目子包中参与血缘展示的资源节点。
     *
     * @param key 包内唯一资源键
     * @param resourceCode 来源业务编码
     * @param resourceType 资源类别
     * @param sourceResourceId 源主键的字符串表示
     * @param references 可定位到上游的包内引用列表
     */
    public record LineageResource(String key, String resourceCode, String resourceType, String sourceResourceId,
                                  List<LineageReference> references) { }
    /**
     * 子包原始资源的依赖关系，用于展示导出起点和解释资源跳过原因。
     *
     * @param roots 本子包的导出起点
     * @param resources 带引用路径的资源节点
     */
    public record Lineage(List<String> roots, List<LineageResource> resources) {
        /**
         * 从包内引用、固定版本所属资源与用例上下文提取成员血缘。
         *
         * @param bundle 迁移资源清单、起点与警告
         * @return 含根资源及各项依赖路径的成员血缘
         */
        static Lineage from(TransferBundle bundle) {
            var index = TransferSelection.index(bundle.resources());
            return new Lineage(bundle.roots(), bundle.resources().stream().map(resource -> {
                var key = TransferKey.parse(resource.key());
                var references = new java.util.LinkedHashSet<LineageReference>();
                for (var ref : resource.references()) {
                    if (!ref.external()) references.add(new LineageReference(ref.targetKey(), ref.path()));
                }
                for (var version : resource.versionReferences()) {
                    String model = TransferVersionService.ownerKey(version);
                    if (index.containsKey(model)) references.add(new LineageReference(model, Objects.toString(version.get("path"), "")));
                }
                for (var setting : resource.pageSettings()) {
                    if (setting.get("contextDefinitionId") != null)
                        references.add(new LineageReference("RULE:" + setting.get("contextDefinitionId"), "测试用例上下文"));
                }
                return new LineageResource(resource.key(), Objects.toString(resource.configuration().get(key.type().codeField), ""),
                        key.type().name(), Long.toString(key.id()), List.copyOf(references));
            }).toList());
        }
    }
    /**
     * 预检或实际执行时未写入的资源，保留主动选择和依赖传播造成的跳过信息。
     *
     * @param sourceKey 源资源键
     * @param resourceCode 原有业务编码
     * @param reason 未执行的具体原因
     * @param selected 该项是否原本在已选覆盖清单中
     */
    public record SkippedResource(String sourceKey, String resourceCode, String reason, boolean selected) { }
    /**
     * 单个项目的预检或应用结果，汇总可执行范围、授权缺口、环境绑定和具体差异。
     *
     * @param code 成员项目编码
     * @param resources 本次清单资源数
     * @param settings 纳入处理的附属配置数
     * @param exampleRecords 符合导入条件的名单样例数
     * @param installationBound 是否提供了本机安装绑定
     * @param issues 仍会阻止本项目写入的问题
     * @param lineage 子包原始依赖关系
     * @param functionUpdates 需更新的函数编码
     * @param resourceUpdates 需更新的业务资源说明
     * @param overwriteCandidates 可供确认的覆盖项
     * @param skippedResources 因选择或依赖被跳过的资源
     * @param overwriteWarnings 其他来源也指向同一目标时的提示
     * @param reviewRows 带项目标识和环境复核状态的逐项明细
     */
    public record Project(String code, int resources, int settings, int exampleRecords, boolean installationBound,
                          List<String> issues, Lineage lineage, List<String> functionUpdates, List<String> resourceUpdates,
                          List<TransferOverwriteCandidate> overwriteCandidates, List<SkippedResource> skippedResources, List<String> overwriteWarnings,
                          List<Map<String,Object>> reviewRows) {
        /**
         * 保留成员身份和配置数量，替换本次复核的处理结论。
         *
         * @param issues 阻断问题
         * @param functionUpdates 待更新函数
         * @param resourceUpdates 待更新资源
         * @param candidates 可选择的覆盖项
         * @param skipped 跳过的资源
         * @param warnings 共享目标预警
         * @return 含最新问题、覆盖和跳过明细的成员结果
         */
        Project withOutcome(List<String> issues, List<String> functionUpdates, List<String> resourceUpdates,
                            List<TransferOverwriteCandidate> candidates, List<SkippedResource> skipped, List<String> warnings) {
            return new Project(code, resources, settings, exampleRecords, installationBound, issues, lineage,
                    functionUpdates, resourceUpdates, candidates, skipped, warnings, reviewRows);
        }
    }
    /**
     * 迁移后的可恢复交付步骤，使用资源与动作主键锁定实际导入的申请或修订。
     *
     * @param type 规则或实验类型
     * @param code 展示用业务编码
     * @param targetId 目标定义或实验主键
     * @param actionId 规则修订 ID 或实验申请 ID
     * @param digest 规则内容摘要或实验快照摘要
     * @param lockVersion 供规则草稿并发核验的版本号
     */
    public record Step(String type, String code, String targetId, String actionId, String digest, Integer lockVersion) { }
    /**
     * 整个项目合集的处理结果，区分预检就绪、已写入和仍需执行的发布步骤。
     *
     * @param digest 本次选择与目标状态的确认摘要
     * @param projects 逐成员处理明细
     * @param ready 本轮预检是否允许写入
     * @param applied 本次或已恢复的导入是否完成资源写入
     * @param publicationCount 计划继续发布的资源数量
     * @param steps 可恢复的发布步骤
     * @param deliveries 按用户逐项选择生成的后续交付明细
     * @param resources 各成员实际写入或复用的资源结果
     */
    public record Result(String digest, List<Project> projects, boolean ready, boolean applied, int publicationCount, List<Step> steps,
                         List<Map<String,Object>> deliveries, List<Map<String,Object>> resources) {
        /**
         * 构造尚未单独记录逐项交付与实际写入明细的合集结果。
         *
         * @param digest 本轮预检确认摘要
         * @param projects 各成员处理结论
         * @param ready 是否可执行导入
         * @param applied 是否已有导入结果
         * @param publicationCount 需发布的资源数量
         * @param steps 后续发布步骤
         */
        public Result(String digest,List<Project> projects,boolean ready,boolean applied,int publicationCount,List<Step> steps) {
            this(digest,projects,ready,applied,publicationCount,steps,List.of(),List.of());
        }
    }
    /**
     * 从同一账户的成功导入记录恢复的成员处理结果，供中断后继续发布。
     *
     * @param confirmation 原确认摘要
     * @param selectionDigest 原覆盖选择摘要
     * @param steps 先前登记的发布步骤
     * @param functionUpdates 当时更新的函数
     * @param resourceUpdates 当时更新的业务资源
     * @param skippedResources 原导入跳过的资源明细
     */
    record Prior(String confirmation, String selectionDigest, List<Step> steps, List<String> functionUpdates, List<String> resourceUpdates,
                 List<SkippedResource> skippedResources) { }
    /**
     * 已完成预检、等待同一事务写入的成员，保留独立的选择和附件位置。
     *
     * @param member 成员的原始清单声明
     * @param archive 通过摘要核对的临时子包路径
     * @param options 本成员实际应用的导入选项
     * @param profile 按子包装入的本机凭据绑定
     * @param published 本成员需要继续发布的资源键与编码
     * @param overwrites 本次确认的源键与覆盖目标键
     * @param skipped 当前决定跳过的资源键集合
     */
    private record Pending(Member member, java.nio.file.Path archive, TransferImportOptions options,
                           TransferInstallationBindings.Profile profile, Map<String,String> published,
                           Map<String,String> overwrites, java.util.Set<String> skipped) { }
    /**
     * 发现多个成员拟更新同一目标时用于核对内容一致性的记录。
     *
     * @param member 项目成员标识
     * @param resourceCode 提出变更的来源编码
     * @param signature 改写为目标身份后的配置签名
     * @param active 该更新是否实际入选
     */
    private record SharedChange(String member, String resourceCode, String signature, boolean active) { }

    /**
     * 按保留既有函数的缺省策略预检项目合集。
     *
     * @param file 上传的项目合集归档
     * @return 本轮确认摘要、各成员结论及可用的后续发布步骤
     */
    @Transactional(readOnly = true)
    public Result preview(MultipartFile file) { return preview(file, false); }

    /**
     * 在预检中选择是否更新函数，默认不绑定已有项目。
     *
     * @param file 上传的项目合集归档
     * @param updateFunctions 是否允许更新目标函数
     * @return 本轮确认摘要、各成员结论及可用的后续发布步骤
     */
    @Transactional(readOnly = true)
    public Result preview(MultipartFile file, boolean updateFunctions) { return preview(file, updateFunctions, Map.of()); }

    /**
     * 根据成员到真实项目 ID 的绑定预检新增或更新。
     *
     * @param file 上传的项目合集归档
     * @param updateFunctions 是否允许更新目标函数
     * @param setTargets 项目合集中各成员对应的目标项目
     * @return 本轮确认摘要、各成员结论及可用的后续发布步骤
     */
    @Transactional(readOnly = true)
    public Result preview(MultipartFile file, boolean updateFunctions, Map<String,Long> setTargets) {
        return preview(file, updateFunctions, setTargets, null);
    }

    /**
     * 预览按成员确认的覆盖项，默认随包核对固定用例。
     *
     * @param file 上传的项目合集归档
     * @param updateFunctions 是否允许更新目标函数
     * @param setTargets 项目合集中各成员对应的目标项目
     * @param selections 按成员编码隔离的覆盖选择
     * @return 本轮确认摘要、各成员结论及可用的后续发布步骤
     */
    @Transactional(readOnly = true)
    public Result preview(MultipartFile file, boolean updateFunctions, Map<String,Long> setTargets,
                          Map<String,Map<String,String>> selections) {
        return preview(file, updateFunctions, setTargets, selections, false);
    }

    /**
     * 以只读方式核实合集完整性、项目权限、覆盖计划和测试用例选择。
     *
     * @param file 上传的项目合集归档
     * @param updateFunctions 是否允许更新目标函数
     * @param setTargets 项目合集中各成员对应的目标项目
     * @param selections 按成员编码隔离的覆盖选择
     * @param skipTestCases 是否跳过随包携带的固定用例
     * @return 本轮确认摘要、各成员结论及可用的后续发布步骤
     */
    @Transactional(readOnly = true)
    public Result preview(MultipartFile file, boolean updateFunctions, Map<String,Long> setTargets,
                          Map<String,Map<String,String>> selections, boolean skipTestCases) {
        return process(file, null, null, updateFunctions, setTargets, selections, skipTestCases);
    }

    /**
     * 按确认摘要应用项目合集，默认沿用目标函数。
     *
     * @param file 上传的项目合集归档
     * @param digest 合集内容与已选操作的确认摘要
     * @param actor 当前操作人标识
     * @return 本轮确认摘要、各成员结论及可用的后续发布步骤
     */
    @Transactional
    public Result apply(MultipartFile file, String digest, String actor) {
        return apply(file, digest, actor, false);
    }

    /**
     * 按已确认的函数更新选项执行合集导入。
     *
     * @param file 上传的项目合集归档
     * @param digest 合集内容与已选操作的确认摘要
     * @param actor 当前操作人标识
     * @param updateFunctions 是否允许更新目标函数
     * @return 本轮确认摘要、各成员结论及可用的后续发布步骤
     */
    @Transactional
    public Result apply(MultipartFile file, String digest, String actor, boolean updateFunctions) {
        return apply(file, digest, actor, updateFunctions, Map.of());
    }

    /**
     * 依据确认的项目绑定执行导入，未绑定成员按新项目处理。
     *
     * @param file 上传的项目合集归档
     * @param digest 合集内容与已选操作的确认摘要
     * @param actor 当前操作人标识
     * @param updateFunctions 是否允许更新目标函数
     * @param setTargets 项目合集中各成员对应的目标项目
     * @return 本轮确认摘要、各成员结论及可用的后续发布步骤
     */
    @Transactional
    public Result apply(MultipartFile file, String digest, String actor, boolean updateFunctions, Map<String,Long> setTargets) {
        return apply(file, digest, actor, updateFunctions, setTargets, null);
    }

    /**
     * 仅应用本次按成员确认的覆盖项及其可执行依赖。
     *
     * @param file 上传的项目合集归档
     * @param digest 合集内容与已选操作的确认摘要
     * @param actor 当前操作人标识
     * @param updateFunctions 是否允许更新目标函数
     * @param setTargets 项目合集中各成员对应的目标项目
     * @param selections 按成员编码隔离的覆盖选择
     * @return 本轮确认摘要、各成员结论及可用的后续发布步骤
     */
    @Transactional
    public Result apply(MultipartFile file, String digest, String actor, boolean updateFunctions, Map<String,Long> setTargets,
                        Map<String,Map<String,String>> selections) {
        return apply(file, digest, actor, updateFunctions, setTargets, selections, false);
    }

    /**
     * 强制提供预检摘要后按同一组目标、覆盖和用例策略执行导入。
     *
     * @param file 上传的项目合集归档
     * @param digest 合集内容与已选操作的确认摘要
     * @param actor 当前操作人标识
     * @param updateFunctions 是否允许更新目标函数
     * @param setTargets 项目合集中各成员对应的目标项目
     * @param selections 按成员编码隔离的覆盖选择
     * @param skipTestCases 是否跳过随包携带的固定用例
     * @return 本轮确认摘要、各成员结论及可用的后续发布步骤
     */
    @Transactional
    public Result apply(MultipartFile file, String digest, String actor, boolean updateFunctions, Map<String,Long> setTargets,
                        Map<String,Map<String,String>> selections, boolean skipTestCases) {
        if (digest == null || !digest.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("请先预检项目合集");
        return process(file, digest, actor, updateFunctions, setTargets, selections, skipTestCases);
    }

    /**
     * 将上传文件与大小传入合集处理流程，读取失败时转为明确的参数错误。
     *
     * @param file 上传的项目合集归档
     * @param expected 已确认的预检摘要，预览时传空
     * @param actor 当前操作人标识
     * @param updateFunctions 是否允许更新目标函数
     * @param setTargets 项目合集中各成员对应的目标项目
     * @param selections 按成员编码隔离的覆盖选择
     * @param skipTestCases 是否跳过随包携带的固定用例
     * @return 本轮确认摘要、各成员结论及可用的后续发布步骤
     */
    private Result process(MultipartFile file, String expected, String actor, boolean updateFunctions, Map<String,Long> setTargets,
                           Map<String,Map<String,String>> selections, boolean skipTestCases) {
        try {
            return process(file.getInputStream(), file.getSize(), expected, actor, updateFunctions, setTargets, selections, skipTestCases, TransferProgress.NONE);
        } catch (IOException invalid) {
            throw new IllegalArgumentException("无法读取项目合集", invalid);
        }
    }

    /**
     * 从输入流预检或应用合集，兼容仅使用按成员覆盖选项的请求。
     *
     * @param input 原始合集ZIP输入流
     * @param size 原始文件字节数
     * @param expected 已确认的预检摘要，预览时传空
     * @param actor 当前操作人标识
     * @param updateFunctions 是否允许更新目标函数
     * @param setTargets 项目合集中各成员对应的目标项目
     * @param selections 按成员编码隔离的覆盖选择
     * @param skipTestCases 是否跳过随包携带的固定用例
     * @param progress 接收阶段进度和说明的回调
     * @return 本轮确认摘要、各成员结论及可用的后续发布步骤
     */
    Result process(java.io.InputStream input, long size, String expected, String actor, boolean updateFunctions,
                   Map<String,Long> setTargets, Map<String,Map<String,String>> selections, boolean skipTestCases, TransferProgress progress) {
        return process(input,size,expected,actor,updateFunctions,setTargets,selections,skipTestCases,progress,null);
    }

    /**
     * 在合集处理过程中应用逐资源确认决定，无需单独收集原包清单。
     *
     * @param input 原始合集ZIP输入流
     * @param size 原始文件字节数
     * @param expected 已确认的预检摘要，预览时传空
     * @param actor 当前操作人标识
     * @param updateFunctions 是否允许更新目标函数
     * @param setTargets 项目合集中各成员对应的目标项目
     * @param selections 按成员编码隔离的覆盖选择
     * @param skipTestCases 是否跳过随包携带的固定用例
     * @param progress 接收阶段进度和说明的回调
     * @param decisions 逐项确认的导入动作与交付方式
     * @return 本轮确认摘要、各成员结论及可用的后续发布步骤
     */
    Result process(java.io.InputStream input, long size, String expected, String actor, boolean updateFunctions,
                   Map<String,Long> setTargets, Map<String,Map<String,String>> selections, boolean skipTestCases, TransferProgress progress, TransferImportDecisions decisions) {
        return process(input,size,expected,actor,updateFunctions,setTargets,selections,skipTestCases,progress,decisions,null);
    }

    /**
     * 逐个验证成员身份、长度和摘要，在首次写入前冻结所有成员的目标及差异。未提供确认摘要时仅返回预检结果。
     *
     * @param input 原始合集ZIP输入流
     * @param size 原始文件字节数
     * @param expected 已确认的预检摘要，预览时传空
     * @param actor 当前操作人标识
     * @param updateFunctions 是否允许更新目标函数
     * @param setTargets 项目合集中各成员对应的目标项目
     * @param selections 按成员编码隔离的覆盖选择
     * @param skipTestCases 是否跳过随包携带的固定用例
     * @param progress 接收阶段进度和说明的回调
     * @param decisions 逐项确认的导入动作与交付方式
     * @param inventory 按成员收集原包条目的清单
     * @return 本轮确认摘要、各成员结论及可用的后续发布步骤
     */
    Result process(java.io.InputStream input, long size, String expected, String actor, boolean updateFunctions,
                   Map<String,Long> setTargets, Map<String,Map<String,String>> selections, boolean skipTestCases,
                   TransferProgress progress, TransferImportDecisions decisions, TransferPackageInventory inventory) {
        try (var files = new MemberFiles(); var zip = new ZipInputStream(new java.io.BufferedInputStream(input, 65536))) {
            if (size <= 0 || size > MAX_BYTES) throw new IllegalArgumentException("项目合集为空或超过 512 MiB");
            progress.report(0, "读取项目清单并校验预检摘要");
            byte[] header = read(zip, "project-set.json", 64 * 1024);
            String digest = Sha256Digests.bytes(header);
            // 默认选项沿用原摘要，使旧导入记录仍可恢复发布步骤。
            if (updateFunctions) digest = Sha256Digests.text("project-set:updateFunctions=true:" + digest);
            if (skipTestCases) digest = Sha256Digests.text("project-set:skipTestCases=true:" + digest);
            var targets = TransferImportOptions.validateSetTargets(setTargets);
            if (!targets.isEmpty()) digest = Sha256Digests.text(digest + ":setTargets:" + CanonicalJson.write(targets));
            if (decisions==null && expected != null && targets.isEmpty() && !updateFunctions && !digest.equals(expected)) throw new IllegalArgumentException("项目合集、目标绑定或函数更新选项已变化，请重新预检");
            Manifest manifest = JSON.readValue(header, Manifest.class);
            if (!"TIANSHU_PROJECT_SET_V1".equals(manifest.format()) || manifest.projects() == null
                    || manifest.projects().isEmpty() || manifest.projects().size() > 16)
                throw new IllegalArgumentException("项目合集清单无效");
            int remaining = MAX_BYTES - header.length;
            var codes = new HashSet<String>();
            for (Member member : manifest.projects()) {
                if (member == null || member.code() == null || member.code().isBlank() || !codes.add(member.code())
                        || member.sha256() == null || !member.sha256().matches("[a-f0-9]{64}"))
                    throw new IllegalArgumentException("项目编码或子包摘要无效");
            }
            if (!codes.containsAll(targets.keySet())) throw new IllegalArgumentException("目标绑定包含清单外的项目编码");
            if (selections != null && !codes.containsAll(selections.keySet()))
                throw new IllegalArgumentException("覆盖选择包含清单外的项目编码");
            // 缺省成员与显式空成员都表示不覆盖；唯有整个参数缺省沿用旧客户端语义。
            var memberSelections = new LinkedHashMap<String,Map<String,String>>();
            if (selections != null) for (String code : codes) {
                var selection = selections.getOrDefault(code, Map.of());
                if (selection == null) throw new IllegalArgumentException("合集成员的覆盖选择不能为空值");
                memberSelections.put(code, selection);
            }
            String selectionDigest = selections == null ? null : Sha256Digests.text(CanonicalJson.write(memberSelections));
            for (long id : targets.values().stream().sorted().toList()) {
                var scope = projectAccess == null ? null : projectAccess.current();
                if (expected != null || scope == null || scope.can("transfer:import", id)) requireTarget(id, expected != null);
            }
            List<Project> projects = new ArrayList<>();
            int publicationCount = 0;
            var tokens = new LinkedHashMap<String,Map<String,String>>();
            var plans = new LinkedHashMap<String,Map<String,String>>();
            var sharedChanges = new LinkedHashMap<String,List<SharedChange>>();
            var pending = new ArrayList<Pending>();
            boolean canRecover = decisions==null;
            int memberIndex = 0;
            for (Member member : manifest.projects()) {
                int count = manifest.projects().size();
                int previewEnd = expected == null ? 100 : 50;
                var memberProgress = progress.range(previewEnd * projects.size() / count, previewEnd * (projects.size() + 1) / count,
                        "项目 " + (projects.size() + 1) + "/" + count + " · " + member.code() + " · ");
                memberProgress.report(0, "读取子包并核对 SHA-256");
                ZipEntry entry = checkedEntry(zip, "projects/" + (++memberIndex) + ".zip", remaining);
                remaining -= Math.toIntExact(entry.getSize());
                var spool = files.create();
                var hasher = sha256();
                if (Files.copy(new DigestInputStream(zip, hasher), spool,
                        StandardCopyOption.REPLACE_EXISTING) != entry.getSize())
                    throw new IllegalArgumentException("项目子包大小不匹配");
                if (!member.sha256().equals(HexFormat.of().formatHex(hasher.digest())))
                    throw new IllegalArgumentException("子包摘要不符：" + member.code());
                memberProgress.report(10, "校验配置清单、模型文件和扩展摘要");
                var decoded = TransferArchivedRuleVersions.expand(new TransferBundleCodec().decodeDeferred(spool));
                if (!member.sha256().equals(decoded.packageDigest())) throw new IllegalArgumentException("子包摘要不符：" + member.code());

                if (inventory != null) inventory.capture(member.code(),decoded.bundle());
                if (decisions!=null && (decisions.projects().get(member.code())!=null
                        && "SKIP".equals(decisions.projects().get(member.code()).mode()) || decisions.rows()!=null && decisions.member(member.code()).isEmpty())) continue;
                Long target = targets.get(member.code());
                var options = memberOptions(member, decoded.bundle(), target, updateFunctions)
                        .withOverwriteSelection(memberSelections.get(member.code())).withSkippedTestCases(skipTestCases).reviewedMember(member.code(),decisions);
                // 在第一笔写入前锁住所有成员的目标并保留各自的候选，后续成员仍按原确认选择执行。
                var preview = transfer.preview(decoded, options, memberProgress.range(20, 97, ""), true, expected != null);
                if (target != null && projectAccess != null && projectAccess.current() != null && !projectAccess.current().can("transfer:import", target)) {
                    var issues = new ArrayList<>(labels(preview.get("permissionIssues")));
                    issues.add("目标项目 #" + target + " 需要 transfer:import");
                    preview = new LinkedHashMap<>(preview);
                    preview.put("permissionIssues", issues);
                }
                canRecover &= labels(preview.get("permissionIssues")).isEmpty();
                var operatorScope = projectAccess == null ? null : projectAccess.current();
                var profile = target == null && labels(preview.get("permissionIssues")).isEmpty()
                        && (operatorScope == null || operatorScope.globalCan("system:edit"))
                        ? installation.load(member.sha256()) : TransferInstallationBindings.Profile.EMPTY;
                var skipped = new HashSet<>(labels(preview.get("skippedResourceKeys")));
                Project project = summarize(member, preview, profile, decoded.bundle(), updateFunctions, target != null, skipped, options.overwriteSelection());
                var memberTokens = new LinkedHashMap<String,String>();
                var signatures = (Map<?,?>)preview.getOrDefault("desiredSignatures", Map.of());
                for (var candidate : project.overwriteCandidates()) {
                    memberTokens.put(candidate.sourceKey(), candidate.token());
                    sharedChanges.computeIfAbsent(candidate.targetKey(), ignored -> new ArrayList<>()).add(new SharedChange(
                            member.code(), candidate.resourceCode(), (String)signatures.get(candidate.sourceKey()), !skipped.contains(candidate.sourceKey())));
                }
                if (!memberTokens.isEmpty()) tokens.put(member.code(), memberTokens);
                Map<String,String> overwrites = new LinkedHashMap<>();
                for (Object value : (List<?>) preview.get("conflicts")) {
                    if (value instanceof TransferConflict c && "OVERWRITE".equals(c.recommendedAction())) {
                        overwrites.put(c.resourceKey(), c.existingResourceKey());
                    }
                }
                plans.put(member.code(), Map.copyOf(overwrites));
                overwrites.keySet().removeAll(skipped);
                Map<String,String> published = new LinkedHashMap<>();
                if (member.restorePublished() || decisions!=null) for (Object item : (List<?>) preview.get("resources")) {
                    var row = (Map<?,?>)item;
                    if (Boolean.TRUE.equals(row.get("sourcePublished")) && !Boolean.TRUE.equals(row.get("reused"))
                            && !skipped.contains(row.get("key")))
                        published.put((String)row.get("key"), (String)row.get("resourceCode"));
                }
                publicationCount += published.size();
                projects.add(project);
                pending.add(new Pending(member, spool, options, profile, published, overwrites, skipped));
            }
            if (decisions!=null && projects.isEmpty()) throw new IllegalArgumentException("没有勾选需要导入的资源");
            if (zip.getNextEntry() != null) throw new IllegalArgumentException("合集含清单外文件");
            boolean lookup = !targets.isEmpty() || selections != null || expected == null && manifest.projects().stream().anyMatch(Member::restorePublished);
            boolean freshChoices = expected == null && selections == null && !tokens.isEmpty();
            if (decisions == null && lookup && !freshChoices && canRecover) {
                // 无剩余差异时，重新打开文件可找回上次发布步骤。仍有候选时只匹配同一份选择。
                boolean discover = expected == null && selections == null && tokens.isEmpty();
                var previous = recover(pending, projects, digest, selectionDigest, expected, discover);
                if (previous != null) return previous;
            }
            checkSharedTargets(sharedChanges, projects, expected != null || selections != null);
            String confirmation = targets.isEmpty() ? digest : Sha256Digests.text(digest + ":" + CanonicalJson.write(plans));
            if (decisions!=null) confirmation=Sha256Digests.text(confirmation+":"+CanonicalJson.write(decisions));
            if (!tokens.isEmpty()) confirmation = Sha256Digests.text(confirmation + ":overwriteCandidates:" + CanonicalJson.write(tokens));
            verifyConfirmation(expected, confirmation);
            boolean ready = projects.stream().allMatch(project -> project.issues().isEmpty());
            if (expected == null) return new Result(confirmation, projects, ready, false, publicationCount, List.of());
            for (var project : projects) {
                if (!project.issues().isEmpty()) throw new IllegalArgumentException(project.code() + "：" + String.join("，", project.issues()));
                var chosen = memberSelections.get(project.code());
                if (chosen != null && !tokens.getOrDefault(project.code(), Map.of()).entrySet().containsAll(chosen.entrySet()))
                    throw new IllegalArgumentException(project.code() + "：覆盖项或目标配置已变化，请重新预检");
            }
            var steps = new ArrayList<Step>();
            var deliveries = new ArrayList<Map<String,Object>>();
            var actualRows = new ArrayList<Map<String,Object>>();
            var updatedTargets = new HashSet<String>();
            for (int i = 0; i < pending.size(); i++) {
                var item = pending.get(i);
                var part = progress.range(50 + 50 * i / pending.size(), 50 + 50 * (i + 1) / pending.size(), item.member().code() + " · ");
                var decoded = TransferArchivedRuleVersions.expand(new TransferBundleCodec().decodeDeferred(item.archive()));
                var project = projects.get(i);
                var applied = importer.apply(decoded, item.options(), actor, item.profile(), true, false, part.range(0, 95, ""),
                        item.options().overwriteSelection() == null ? null : project.overwriteCandidates());
                if(decisions!=null) {
                    deliveries.addAll(reviewedSteps(applied,item.options()));
                    for(Object raw:(List<?>)applied.get("resources")) {
                        var row=CanonicalJson.readMap(CanonicalJson.write(raw));
                        row.put("member",item.member().code()); actualRows.add(row);
                    }
                }
                if (decisions==null && (!targets.isEmpty() || selections != null)) checkAppliedUpdates(applied, item.overwrites(), updatedTargets);
                if (!item.options().updatingSetProject()) addExamples(item.member(), applied, actor, item.skipped());
                var memberSteps = publicationSteps(applied, item.published());
                steps.addAll(memberSteps);
                applied.put("projectSetDigest", digest);
                applied.put("projectSetConfirmation", confirmation);
                if (selectionDigest != null) applied.put("projectSetSelectionDigest", selectionDigest);
                applied.put("functionUpdates", projects.get(i).functionUpdates());
                applied.put("resourceUpdates", projects.get(i).resourceUpdates());
                var skipped = skippedResources((List<?>)applied.get("resources"), project.lineage(), item.options().overwriteSelection(), true);
                projects.set(i, project.withOutcome(project.issues(), project.functionUpdates(), project.resourceUpdates(),
                        project.overwriteCandidates(), skipped, project.overwriteWarnings()));
                applied.put("skippedResources", skipped);
                applied.put("options", item.options());
                applied.put("publicationSteps", memberSteps);
                logs.recordDecodedImport(decoded, decoded.packageDigest(), applied, actor, null);
            }
            return new Result(confirmation, projects, true, true, publicationCount, steps,deliveries,actualRows);
        } catch (IOException invalid) {
            throw new IllegalArgumentException("无法读取项目合集：" + invalid.getMessage(), invalid);
        }
    }

    /**
     * 对不同成员写向同一目标的配置进行交叉核对，确认后仍有内容差异时加入阻断原因。
     *
     * @param changes 按目标归组的候选变化
     * @param projects 原地更新警告和问题的成员列表
     * @param confirmed 是否已收到明确的覆盖选择
     */
    private static void checkSharedTargets(Map<String,List<SharedChange>> changes, List<Project> projects, boolean confirmed) {
        var warnings = new LinkedHashMap<String,List<String>>();
        var blockers = new LinkedHashMap<String,List<String>>();
        for (var group : changes.entrySet()) {
            var entries = group.getValue();
            if (entries.stream().map(SharedChange::member).distinct().count() < 2 || equivalent(entries)) continue;
            String sources = String.join("、", entries.stream().map(item -> item.member() + " / " + item.resourceCode()).toList());
            String message = sources + " 对同一目标 " + group.getKey() + " 提供了不同的配置，请只选择内容一致的来源";
            var active = entries.stream().filter(SharedChange::active).toList();
            for (String code : entries.stream().map(SharedChange::member).distinct().toList())
                warnings.computeIfAbsent(code, unused -> new ArrayList<>()).add(message);
            if (confirmed && !equivalent(active)) {
                for (String code : active.stream().map(SharedChange::member).distinct().toList())
                    blockers.computeIfAbsent(code, unused -> new ArrayList<>()).add(message);
            }
        }
        for (int i = 0; i < projects.size(); i++) {
            var p = projects.get(i);
            if (!warnings.containsKey(p.code())) continue;
            var issues = new ArrayList<>(p.issues());
            issues.addAll(blockers.getOrDefault(p.code(), List.of()));
            projects.set(i, p.withOutcome(issues, p.functionUpdates(), p.resourceUpdates(),
                    p.overwriteCandidates(), p.skippedResources(), warnings.get(p.code())));
        }
    }

    /**
     * 对共享目标比较各成员的期望配置签名。
     *
     * @param changes 指向同一目标的更新集合
     * @return 不足两项或签名明确且相同时为 true
     */
    private static boolean equivalent(List<SharedChange> changes) {
        return changes.size() < 2 || changes.get(0).signature() != null
                && changes.stream().allMatch(change -> changes.get(0).signature().equals(change.signature()));
    }

    /**
     * 从相同确认记录恢复整套成员的发布步骤，拒绝部分匹配导致重复写入。
     *
     * @param pending 已通过归档校验的成员
     * @param projects 当前预检的项目结果
     * @param digest 合集内容与已选操作的确认摘要
     * @param selectionDigest 成员覆盖选择的摘要
     * @param expected 已确认的预检摘要，预览时传空
     * @param discover 是否允许发现旧的成功导入记录
     * @return 恢复出的已导入结果，无匹配记录时为 null
     */
    private Result recover(List<Pending> pending, List<Project> projects, String digest, String selectionDigest,
                           String expected, boolean discover) {
        var restored = new ArrayList<Project>();
        var steps = new ArrayList<Step>();
        Prior first = null;
        for (int i = 0; i < pending.size(); i++) {
            var item = pending.get(i);
            var prior = previousSteps(digest, item.member().sha256(), item.options().targetProjectId(), selectionDigest, expected, discover);
            if (prior == null) continue;
            if (first != null && (!first.confirmation().equals(prior.confirmation())
                    || !Objects.equals(first.selectionDigest(), prior.selectionDigest())))
                throw new IllegalStateException("项目合集的确认记录不一致");
            first = prior;
            var p = projects.get(i);
            restored.add(p.withOutcome(List.of(), prior.functionUpdates(), prior.resourceUpdates(), List.of(), prior.skippedResources(), List.of()));
            steps.addAll(prior.steps());
        }
        if (first == null) return null;
        if (restored.size() != projects.size()) throw new IllegalStateException("项目合集的已有导入记录不完整，请核对迁移记录");
        verifyConfirmation(expected, first.confirmation());
        return new Result(first.confirmation(), restored, false, true, steps.size(), steps);
    }

    /**
     * 对比提交与当前确认摘要，阻止使用过期选项写入。
     *
     * @param expected 已确认的预检摘要，预览时传空
     * @param actual 根据本轮目标与差异计算的实际确认摘要
     */
    private static void verifyConfirmation(String expected, String actual) {
        if (expected != null && !expected.equals(actual)) throw new IllegalArgumentException("合集选项或目标更新清单已变化，请重新预检");
    }

    /**
     * 检查实际覆盖的目标是否与成员方案一致，防止跨成员将不同内容写到同一目标。
     *
     * @param applied 本成员的实际导入回执
     * @param selected 已确认的源键与目标键
     * @param updatedTargets 已被其他成员写入的目标集合
     */
    private static void checkAppliedUpdates(Map<String,Object> applied, Map<String,String> selected, java.util.Set<String> updatedTargets) {
        for (Object raw : (List<?>)applied.get("resources")) {
            var row = (Map<?,?>)raw;
            String source = String.valueOf(row.get("sourceKey"));
            if (!"OVERWRITTEN".equals(row.get("status")) && !selected.containsKey(source)) continue;
            String actual = TransferKey.parse(source).type().name() + ":" + row.get("targetId");
            if (!actual.equals(selected.get(source)))
                throw new IllegalArgumentException("实际更新的目标资源已变化，请重新预检：" + source);
            // 新建依赖在预检时尚无现场 ID；重复命中同一目标，第二份定义必须与已生效的内容一致。
            if (!updatedTargets.add(actual) && !"REUSED".equals(row.get("status")))
                throw new IllegalArgumentException("多个成员映射到同一目标后的配置不一致，请选择一个来源：" + actual);
        }
    }

    /**
     * 集中管理一轮项目合集处理中的临时子包文件，退出读取或导入作用域时统一清理。
     */
    private static final class MemberFiles implements AutoCloseable {
        private final List<java.nio.file.Path> paths = new ArrayList<>();
        /**
         * 创建用于校验和重复读取子包的临时 ZIP 并登记待清理路径。
         *
         * @return 新建的临时文件路径
         * @throws IOException 文件创建失败
         */
        java.nio.file.Path create() throws IOException {
            var file = Files.createTempFile("tianshu-project-set-", ".zip");
            paths.add(file);
            return file;
        }
        /**
         * 处理结束后清理本次登记的所有子包临时文件。
         *
         * @throws IOException 临时文件删除失败
         */
        @Override public void close() throws IOException {
            for (var path : paths) Files.deleteIfExists(path);
        }
    }

    /**
     * 核对目标项目的导入权限和存续状态，执行阶段可锁定目标行。
     *
     * @param id 绑定的目标项目 ID
     * @param lock 是否为后续写入锁定目标记录
     */
    void requireTarget(long id, boolean lock) {
        access.requirePermission("PROJECT", id, "transfer:import");
        var query = new QueryWrapper<RuleProject>().select("id", "status").eq("id", id);
        if (lock) query.last("FOR UPDATE");
        var project = projectMapper.selectOne(query);
        if (project == null || Integer.valueOf(-1).equals(project.getStatus()))
            throw new IllegalArgumentException("目标项目不存在或已删除，ID=" + id);
    }

    /**
     * 根据是否指定既有目标，为当前子包创建独立的项目和资源绑定选项。
     *
     * @param member 当前成员的来源编码、摘要和样例配置
     * @param bundle 迁移资源清单、起点与警告
     * @param target 已选择的目标项目主键，未指定时创建项目
     * @param updateFunctions 是否允许更新目标函数
     * @return 面向当前成员的新建或更新配置
     */
    private static TransferImportOptions memberOptions(Member member, TransferBundle bundle, Long target, boolean updateFunctions) {
        if (target == null)
            return new TransferImportOptions(null, "PROJECT", "REUSE", "REUSE", "", true, member.code(), null, Map.of())
                    .withUpdateFunctions(updateFunctions);
        var sources = bundle.resources().stream().filter(r -> r.key().startsWith("PROJECT:")).toList();
        if (sources.size() != 1 || !member.code().equals(sources.get(0).configuration().get("projectCode")))
            throw new IllegalArgumentException("合集成员与源项目不匹配");
        String sourceId = Long.toString(TransferKey.parse(sources.get(0).key()).id());
        for (var resource : bundle.resources()) {
            Object owner = resource.configuration().get("projectId");
            if (owner != null && !"0".equals(owner.toString()) && !sourceId.equals(owner.toString()))
                throw new IllegalArgumentException("合集资源不属于成员项目：" + resource.key());
        }
        return new TransferImportOptions(target, "PROJECT", "REUSE", "OVERWRITE", "", false, member.code(), null,
                Map.of(sourceId, target), false, List.of(), Map.of(), Map.of(), Map.of(), Map.of(), updateFunctions,
                Map.of(member.code(), target));
    }

    /**
     * 汇总成员权限、环境、冲突和附属项，核实归属并收集后续可确认的覆盖目标。
     *
     * @param member 当前成员的来源编码、摘要和样例配置
     * @param preview 本成员的资源预检结果
     * @param profile 本机安装覆盖配置
     * @param bundle 迁移资源清单、起点与警告
     * @param updateFunctions 是否允许更新目标函数
     * @param updateProject 是否更新已存在项目
     * @param skipped 跳过的资源键集合
     * @param selection 用户确认的覆盖项目及对应令牌
     * @return 单个项目的预检结论
     */
    private static Project summarize(Member member, Map<String,Object> preview, TransferInstallationBindings.Profile profile,
                                     TransferBundle bundle, boolean updateFunctions, boolean updateProject, java.util.Set<String> skipped,
                                     Map<String,String> selection) {
        String code = member.code();
        if (member.records().size() > 100) throw new IllegalArgumentException("每个子包最多附带 100 条显式名单样例");
        var libraries = new HashSet<String>();
        var keys = new HashSet<String>();
        var rows = (List<?>) preview.get("resources");
        int projectCount = 0, settings = 0;
        for (Object item : rows) {
            var row = (Map<?,?>) item;
            keys.add(String.valueOf(row.get("key")));
            if ("LIST_LIBRARY".equals(row.get("resourceType")) && "PROJECT".equals(row.get("scope")))
                libraries.add(String.valueOf(row.get("key")));
            if ("PROJECT".equals(row.get("resourceType"))) {
                projectCount++;
                if (!code.equals(row.get("resourceCode"))) throw new IllegalArgumentException("清单项目与子包不匹配：" + code);
            }
            if (!skipped.contains(row.get("key")) && row.get("pageSettingCount") instanceof Number number) settings += number.intValue();
        }
        if (projectCount!=1 && (projectCount!=0 || bundle.resources().stream().filter(r->r.key().startsWith("PROJECT:")).count()!=1))
            throw new IllegalArgumentException("每个子包必须包含一个项目");
        List<String> issues = new ArrayList<>(labels(preview.get("permissionIssues")));
        List<String> functionUpdates = new ArrayList<>();
        List<String> resourceUpdates = new ArrayList<>();
        if (preview.get("modelScanIssue") instanceof String issue) issues.add(issue);
        issues.addAll(labels(preview.get("missingPythonEnvironments")));
        var conflicts = (List<?>) preview.get("conflicts");
        boolean chooseProject = !updateProject && conflicts.stream().anyMatch(value -> value instanceof TransferConflict conflict
                && "PROJECT".equals(conflict.resourceType()) && "SELECT_PROJECT".equals(conflict.recommendedAction()));
        for (Object value : conflicts) {
            if (value instanceof TransferConflict conflict && !skipped.contains(conflict.resourceKey())) {
                if ("FIXED_VERSION".equals(conflict.conflictType()) && java.util.Set.of("NEW_FIXED","OVERWRITE_FIXED").contains(conflict.recommendedAction())) continue;
                if (chooseProject && "RULE_CODE_CONFLICT".equals(conflict.conflictType())) continue;
                if (java.util.Set.of("IDENTICAL","REVIEWED_REUSE").contains(conflict.conflictType()) && "REUSE".equals(conflict.recommendedAction())) continue;
                if (updateFunctions && "FUNCTION".equals(conflict.resourceType())
                        && "FUNCTION_UPDATE_SELECTED".equals(conflict.conflictType())
                        && "OVERWRITE".equals(conflict.recommendedAction())) {
                    functionUpdates.add(conflict.resourceCode());
                } else if (updateProject && "PROJECT_UPDATE_SELECTED".equals(conflict.conflictType())
                        && "OVERWRITE".equals(conflict.recommendedAction())) {
                    resourceUpdates.add(conflict.resourceType() + " · " + conflict.resourceCode() + " → " + conflict.existingResourceKey());
                } else {
                    issues.add(conflict.resourceType() + " · " + conflict.resourceCode() + "（" + conflict.resourceKey() + "）：" + conflict.message());
                }
            }
        }
        for(Object external:(List<?>)preview.get("associations")) {
            if (external instanceof Map<?,?> ref && !Boolean.TRUE.equals(ref.get("resolved")))
                issues.add("外部关联 "+ref.get("sourceResourceKey")+" "+ref.get("path")+"：请选择 "+ref.get("targetResourceType")+" "+ref.get("targetCode")+" 的目标资源或字段");
        }
        for (var item : (List<?>) preview.get("versionAssociations")) {
            var ref = (Map<?,?>) item;
            if (!Boolean.TRUE.equals(ref.get("valid"))) issues.add("固定版本 " + ref.get("sourceResourceKey") + " " + ref.get("path")
                    + "：" + Objects.toString(ref.get("message"), "请在单项目包预检中绑定目标版本"));
        }
        if (!((List<?>) preview.get("missingFunctionLibraries")).isEmpty()) issues.add("缺少目标函数库");
        for (var seed : member.records()) {
            if (!bundle.resources().stream().anyMatch(resource -> resource.key().equals(seed.libraryKey()) && resource.key().startsWith("LIST_LIBRARY:") && "PROJECT".equals(resource.configuration().get("scope"))) || seed.itemContent() == null || seed.itemContent().isBlank()
                    || seed.itemType() == null || seed.itemType().isBlank())
                throw new IllegalArgumentException("名单样例须绑定子包内的项目级名单并提供类型和内容");
        }
        profile.validateKeys(TransferSelection.index(bundle.resources()).keySet());
        int examples = updateProject ? 0 : (int)member.records().stream().filter(seed -> libraries.contains(seed.libraryKey()) && !skipped.contains(seed.libraryKey())).count();
        var candidates = ((List<?>)preview.getOrDefault("overwriteCandidates", List.of())).stream()
                .map(TransferOverwriteCandidate.class::cast).toList();
        var lineage = Lineage.from(bundle);
        return new Project(code, rows.size(), settings, examples, profile.configured(), issues, lineage, functionUpdates,
                resourceUpdates, candidates, skippedResources(rows, lineage, selection, false), List.of(), rows.stream().map(item -> {
                    var row = CanonicalJson.readMap(CanonicalJson.write(item));
                    if (profile.configured() && row.get("environmentChecks") instanceof List<?> checks)
                        row.put("environmentChecks", profile.review(String.valueOf(row.get("key")), checks));
                    row.put("member",code); return row;
                }).toList());
    }

    /**
     * 从预览或实际导入明细中提取跳过原因，并关联原始业务编码。
     *
     * @param rows 预检或写入结果行
     * @param lineage 本成员原始依赖关系
     * @param selection 用户确认的覆盖项目及对应令牌
     * @param applied 是否按实际导入回执读取
     * @return 被跳过的资源及原始选择情况
     */
    private static List<SkippedResource> skippedResources(List<?> rows, Lineage lineage, Map<String,String> selection, boolean applied) {
        var codes = new LinkedHashMap<String,String>();
        for (var item : lineage.resources()) codes.put(item.key(), item.resourceCode());
        var skipped = new ArrayList<SkippedResource>();
        for (Object value : rows) {
            var row = (Map<?,?>)value;
            if (applied ? !"SKIPPED".equals(row.get("status")) : !"SKIP".equals(row.get("selectedAction"))) continue;
            String source = (String)row.get(applied ? "sourceKey" : "key");
            String reason = Objects.toString(row.get(applied ? "message" : "skipReason"), "");
            skipped.add(new SkippedResource(source, codes.get(source), reason, selection != null && selection.containsKey(source)));
        }
        return skipped;
    }

    /**
     * 只从当前账号的真实成功导入记录恢复，不按可变项目编码猜测目标。
     *
     * @param setDigest 合集与选项摘要
     * @param memberDigest 成员归档摘要
     * @param target 已绑定的目标项目主键
     * @param selectionDigest 成员覆盖选择的摘要
     * @param expected 已确认的预检摘要，预览时传空
     * @param discover 是否允许发现旧的成功导入记录
     * @return 对应成员先前保存的步骤和更新信息，找不到时为空
     */
    Prior previousSteps(String setDigest, String memberDigest, Long target, String selectionDigest, String expected, boolean discover) {
        var scope = projectAccess.current();
        if (scope == null || scope.userId() == null) return null;
        var query = new QueryWrapper<OfflineTransferLog>();
        query.select("content_json").eq("actor_user_id", scope.userId()).eq("operation_type","IMPORT")
                .eq("status","SUCCESS").eq("package_digest",memberDigest)
                .apply("JSON_UNQUOTE(JSON_EXTRACT(content_json,'$.result.projectSetDigest'))={0}", setDigest);
        if (!discover) {
            String field = "JSON_UNQUOTE(JSON_EXTRACT(content_json,'$.result.projectSetSelectionDigest'))";
            if (selectionDigest == null) query.apply(field + " IS NULL");
            else query.apply(field + "={0}", selectionDigest);
        }
        if (expected != null && selectionDigest != null)
            query.apply("JSON_UNQUOTE(JSON_EXTRACT(content_json,'$.result.projectSetConfirmation'))={0}", expected);
        query.orderByDesc("id").last(expected != null ? "LIMIT 1 FOR UPDATE" : "LIMIT 1");
        var log = logs.getBaseMapper().selectOne(query);
        if (log == null) return null;
        var content = CanonicalJson.readMap(log.getContentJson());
        if (!(content.get("result") instanceof Map<?,?> result) || !(result.get("publicationSteps") instanceof List<?> raw)
                || result.get("targetProjectId") == null) return null;
        long projectId = Long.parseLong(result.get("targetProjectId").toString());
        if (target != null && projectId != target) throw new IllegalStateException("合集导入记录与绑定的目标项目不一致");
        access.requirePermission("PROJECT", projectId, "transfer:view");
        access.requirePermission("PROJECT", projectId, "transfer:import");
        return new Prior(Objects.toString(result.get("projectSetConfirmation"), setDigest),
                Objects.toString(result.get("projectSetSelectionDigest"), null),
                raw.stream().map(value -> JSON.convertValue(value, Step.class)).toList(),
                labels(result.get("functionUpdates")), labels(result.get("resourceUpdates")),
                result.get("skippedResources") instanceof List<?> skipped
                        ? skipped.stream().map(value -> JSON.convertValue(value, SkippedResource.class)).toList() : List.of());
    }

    /**
     * 将预检结果中的提示或编码数组转换为文本列表。
     *
     * @param value 待检查的字段值
     * @return 按原序排列的文本，非列表时为空
     */
    private static List<String> labels(Object value) {
        return value instanceof List<?> list ? list.stream().map(String::valueOf).toList() : List.of();
    }

    /**
     * 根据实际目标、修订和审批主键对齐已审决定，补入交付方式和覆盖授权标记。
     *
     * @param applied 当前成员实际写入结果
     * @param options 目标范围、逐项策略和显式绑定等导入选项
     * @return 可逐步执行的已确认交付明细
     */
    List<Map<String,Object>> reviewedSteps(Map<String,Object> applied,TransferImportOptions options) {
        var requested=new LinkedHashMap<String,String>();
        for(Object value:(List<?>)applied.getOrDefault("resources",List.of())) {
            var row=(Map<?,?>)value;
            String key=String.valueOf(row.get("sourceKey"));
            var choice=options.decision(key);
            if(choice!=null && !"DRAFT".equals(choice.delivery())) requested.put(key,choice.targetCode());
        }
        var result=new ArrayList<Map<String,Object>>();
        for(var step:publicationSteps(applied,requested)) {
            var row=CanonicalJson.readMap(CanonicalJson.write(step));
            var source=((List<?>)applied.get("resources")).stream().map(value->(Map<?,?>)value)
                    .filter(value->Objects.toString(value.get("targetId"),"").equals(step.targetId()))
                    .filter(value->step.type().equals(TransferKey.parse(String.valueOf(value.get("sourceKey"))).type().name()))
                    .filter(value->Objects.toString(value.get("RULE".equals(step.type())?"revisionId":"approvalRequestId"),"").equals(step.actionId()))
                    .findFirst().orElseThrow();
            var decision=options.decision(String.valueOf(source.get("sourceKey")));
            row.put("delivery",decision.delivery()); row.put("member",decision.member()); row.put("key",decision.key());
            row.put("requiresOverwrite", source.get("requiresOverwrite"));
            result.add(row);
        }
        return result;
    }

    /**
     * 仅为需要继续发布的实验草稿和本次写入的规则修订建立步骤，冻结摘要与乐观锁版本。
     *
     * @param applied 当前成员的导入回执
     * @param requested 需要继续发布的源资源键与编码
     * @return 已确认身份的待发布步骤
     */
    List<Step> publicationSteps(Map<String,Object> applied, Map<String,String> requested) {
        List<Step> steps = new ArrayList<>();
        for (Object value : (List<?>)applied.get("resources")) {
            var row = (Map<?,?>)value;
            String source = (String)row.get("sourceKey");
            if (!requested.containsKey(source)) continue;
            var key = TransferKey.parse(source);
            if (key.type() == TransferResourceType.EXPERIMENT && "DRAFT".equals(row.get("status"))) {
                long target = ((Number)row.get("targetId")).longValue();
                steps.add(new Step("EXPERIMENT",requested.get(source),Long.toString(target),
                        row.get("approvalRequestId").toString(),(String)row.get("snapshotDigest"),null));
            } else if (key.type() == TransferResourceType.RULE
                    && ("CREATED".equals(row.get("status")) || "OVERWRITTEN".equals(row.get("status")) || "FIXED_CREATED".equals(row.get("status")))) {
                long target = ((Number)row.get("targetId")).longValue();
                var query = new QueryWrapper<RuleRevision>().eq("definition_id",target).eq("state","DRAFT");
                Object revisionId = row.get("revisionId");
                if (revisionId == null && "OVERWRITTEN".equals(row.get("status")))
                    throw new IllegalStateException("更新规则时缺少本次导入的修订 ID");
                if (revisionId != null) query.eq("id", revisionId);
                var draft = revisions.selectOne(query);
                if (draft == null) throw new IllegalStateException("缺少本次导入的规则草稿");
                steps.add(new Step("RULE", requested.get(source),Long.toString(target),draft.getId().toString(),
                        draft.getContentDigest(), draft.getLockVersion()));
            }
        }
        return steps;
    }

    /**
     * 只向本次新建的项目名单写入明确提供的样例，逐项核对权限并通过名单批次审批。
     *
     * @param member 当前成员的来源编码、摘要和样例配置
     * @param result 包含源键与真实名单主键的导入回执
     * @param actor 当前操作人标识
     * @param skipped 本轮跳过的名单资源键
     */
    private void addExamples(Member member, Map<String,Object> result, String actor, java.util.Set<String> skipped) {
        if (member.records().isEmpty()) return;
        var created = new LinkedHashMap<String,Long>();
        for (Object raw : (List<?>)result.get("resources")) {
            var row = (Map<?,?>)raw;
            if ("CREATED".equals(row.get("status")) && row.get("targetId") instanceof Number id)
                created.put((String) row.get("sourceKey"), id.longValue());
        }
        for (var item : member.records()) {
            if (skipped.contains(item.libraryKey()) || !((Map<?,?>)result.get("resourceIdMapping")).containsKey(item.libraryKey())) continue;
            Long target = created.get(item.libraryKey());
            if (target == null) throw new IllegalArgumentException("名单样例只能加入本次新建的项目名单");
            access.require("LIST_LIBRARY", target, "edit");
            for (String permission : List.of("list:upload","list:submit","list:approve","approval:submit","approval:approve"))
                access.requirePermission("LIST_LIBRARY", target, permission);
            var record = new RuleListRecord();
            record.setItemType(item.itemType()); record.setItemContent(item.itemContent());
            record.setReason(item.reason()); record.setStatus(1);
            var request = new RuleListRecordChangeRequest();
            request.setOperation("ADD"); request.setRecord(record);
            var batch = changes.stageSingle(target, request, actor);
            if (!batch.isSubmittable()) throw new IllegalArgumentException("名单样例校验失败：" + item.libraryKey());
            var submit = new GovernanceSubmitRequest();
            submit.setComment("项目合集预置名单样例");
            approvals.submit(batch.getApprovalRequestId(), submit, actor);
            var review = new GovernanceReviewRequest();
            review.setComment(submit.getComment());
            if (!"APPROVED".equals(approvals.approve(batch.getApprovalRequestId(), review, actor).getStatus()))
                throw new IllegalStateException("名单样例审批未生效");
        }
    }

    /**
     * 为成员归档流式核验创建独立的 SHA-256 摘要计算器。
     *
     * @return 尚未输入数据的新摘要实例
     */
    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    /**
     * 已提交的旧方案复用受限 ZIP 读取器，仅恢复原始包清单，不再对当前生产数据执行预检。
     *
     * @param archive 原始迁移文件
     * @param inventory 按成员收集原包条目的清单
     * @throws IOException 历史合集或成员文件读取失败
     */
    static void restoreInventory(java.nio.file.Path archive, TransferPackageInventory inventory) throws IOException {
        try (var files = new MemberFiles(); var zip = new ZipInputStream(new java.io.BufferedInputStream(Files.newInputStream(archive)))) {
            byte[] header = read(zip,"project-set.json",64 * 1024);
            var manifest = JSON.readValue(header,Manifest.class);
            if (!"TIANSHU_PROJECT_SET_V1".equals(manifest.format()) || manifest.projects()==null || manifest.projects().isEmpty() || manifest.projects().size()>16)
                throw new IllegalArgumentException("项目合集清单无效");
            int index=0, remaining=MAX_BYTES-header.length;
            for (var member : manifest.projects()) {
                var entry=checkedEntry(zip,"projects/" + (++index) + ".zip",remaining);
                remaining -= Math.toIntExact(entry.getSize());
                var spool=files.create();
                if (Files.copy(zip,spool,StandardCopyOption.REPLACE_EXISTING)!=entry.getSize()) throw new IOException("历史子包长度不符");
                var decoded = TransferArchivedRuleVersions.expand(new TransferBundleCodec().decodeDeferred(spool));
                if (!member.sha256().equals(decoded.packageDigest())) throw new IOException("历史子包摘要不符");
                inventory.capture(member.code(),decoded.bundle());
            }
            if (zip.getNextEntry()!=null) throw new IOException("历史项目合集包含未登记的子包");
        }
    }

    /**
     * 按清单顺序读取下一个条目并验证路径、压缩方式及声明长度。
     *
     * @param zip 处于当前读取位置的ZIP输入流
     * @param path 预期的相对归档路径
     * @param limit 当前条目允许的最大字节数
     * @return 通过检查的归档条目
     * @throws IOException 无法读取 ZIP 条目
     */
    private static ZipEntry checkedEntry(ZipInputStream zip, String path, int limit) throws IOException {
        ZipEntry entry = zip.getNextEntry();
        if (entry == null || !Objects.equals(entry.getName(), path) || entry.getMethod() != ZipEntry.STORED
                || entry.getSize() <= 0 || entry.getSize() > limit)
            throw new IllegalArgumentException("项目合集文件缺失或长度无效：" + path);
        return entry;
    }

    /**
     * 按已核准的声明长度读取整个条目并拒绝截断或多余字节。
     *
     * @param zip 处于当前读取位置的ZIP输入流
     * @param path 预期的相对归档路径
     * @param limit 当前条目允许的最大字节数
     * @return 条目的原始字节
     * @throws IOException 无法读取归档内容
     */
    private static byte[] read(ZipInputStream zip, String path, int limit) throws IOException {
        ZipEntry entry = checkedEntry(zip, path, limit);
        byte[] bytes = new byte[(int) entry.getSize()];
        if (zip.readNBytes(bytes, 0, bytes.length) != bytes.length || zip.read() != -1) throw new IllegalArgumentException("子包长度不符：" + path);
        return bytes;
    }
}
