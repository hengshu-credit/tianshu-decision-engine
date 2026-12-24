package com.hengshucredit.rule.server.service;

import static com.hengshucredit.rule.server.security.PublishedDependencyRead.readPublished;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.hengshucredit.rule.model.entity.*;
import com.hengshucredit.rule.server.mapper.RuleDefinitionVersionMapper;
import com.hengshucredit.rule.server.mapper.RulePublishedMapper;
import com.hengshucredit.rule.server.mapper.RuleVersionBindingMapper;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.LocalDateTime;
import java.util.*;

/** 在业务版本号、稳定绑定主键和历史快照之间转换。覆盖发布保留业务版本号并递增绑定代次，审计以实际执行的修订和制品为准。 */
@Service
public class RuleVersionBindingService {
    @Resource private RuleVersionBindingMapper bindingMapper;
    @Resource private RuleDefinitionVersionMapper versionMapper;
    @Resource private RulePublishedMapper publishedMapper;
    @Resource private com.hengshucredit.rule.server.artifact.PublishedRuleFieldSnapshotResolver fieldSnapshotResolver;

    /**
     * 持有规则定义行锁时调用。按业务版本补齐旧数据缺失的绑定，选择最新历史快照，
     * 保留已有绑定和全部不可变历史记录。
     *
     * @param definitionId 已持有行锁的规则主键
     */
    public void ensureLegacyBindings(Long definitionId) {
        Set<Integer> known = new HashSet<>();
        readPublished(() -> bindings(definitionId)).forEach(value -> known.add(value.getVersionNo()));
        Map<Integer, RuleDefinitionVersion> latest = new TreeMap<>();
        for (RuleDefinitionVersion snapshot : readPublished(() -> history(definitionId))) {
            int business = businessVersion(snapshot);
            RuleDefinitionVersion prior = latest.get(business);
            if (prior == null || snapshot.getVersion() > prior.getVersion()) latest.put(business, snapshot);
        }
        for (Map.Entry<Integer, RuleDefinitionVersion> entry : latest.entrySet()) {
            if (known.contains(entry.getKey())) continue;
            RuleVersionBinding value = new RuleVersionBinding();
            value.setDefinitionId(definitionId); value.setVersionNo(entry.getKey());
            value.setGeneration(1L); value.setSnapshotId(entry.getValue().getId());
            value.setStatus(1); value.setUpdateTime(LocalDateTime.now()); insertBinding(value);
        }
    }

    /**
     * 读取用于展示和调用的版本号。
     *
     * @param snapshot 发布历史记录
     * @return 业务版本号，旧记录没有该字段时使用历史序号
     */
    public static int businessVersion(RuleDefinitionVersion snapshot) {
        return snapshot.getBusinessVersion() == null ? snapshot.getVersion() : snapshot.getBusinessVersion();
    }

    /**
     * 迁移依赖草稿前预留可引用的目标。新增绑定的代次为 0，审批生效后才可执行。
     *
     * @param draft 目标草稿，新增时会回填 targetVersionId 和 targetGeneration
     * @return 预留绑定，覆盖模式则返回现有有效绑定
     */
    public RuleVersionBinding reserve(RuleRevision draft) {
        ensureLegacyBindings(draft.getDefinitionId());
        if ("OVERWRITE".equals(draft.getPublishMode())) return requireBinding(draft.getDefinitionId(), draft.getTargetVersionId());
        var existing = readPublished(() -> bindings(draft.getDefinitionId()));
        RuleVersionBinding target = new RuleVersionBinding();
        target.setDefinitionId(draft.getDefinitionId());
        target.setVersionNo(existing.stream().mapToInt(RuleVersionBinding::getVersionNo).max().orElse(0) + 1);
        target.setGeneration(0L);
        target.setStatus(0);
        target.setUpdateTime(LocalDateTime.now());
        insertBinding(target);
        draft.setTargetVersionId(target.getId());
        draft.setTargetGeneration(0L);
        return target;
    }

    /**
     * 在已锁定规则定义的发布事务内插入快照，再按原代次更新绑定。覆盖冲突须整体回滚。
     *
     * @param revision 已审批的修订，指定新增、覆盖或使用预留绑定
     * @param snapshot 待插入的新快照，调用方提供发布内容，本方法补齐历史序号和关联 ID
     * @return 指向新快照的绑定。业务版本号可保持原值，代次递增
     */
    @Transactional
    public RuleVersionBinding activate(RuleRevision revision, RuleDefinitionVersion snapshot) {
        ensureLegacyBindings(revision.getDefinitionId());
        List<RuleVersionBinding> existing = readPublished(() -> bindings(revision.getDefinitionId()));
        boolean overwrite = "OVERWRITE".equals(revision.getPublishMode());
        if (revision.getPublishMode() != null && !overwrite && !"NEW".equals(revision.getPublishMode()) && !"NEW_FIXED".equals(revision.getPublishMode()))
            throw new IllegalArgumentException("未知发布方式");
        RuleVersionBinding binding;
        long previousGeneration = 0;
        if (overwrite) {
            binding = existing.stream().filter(item -> Objects.equals(item.getId(), revision.getTargetVersionId()))
                    .findFirst().orElseThrow(() -> new IllegalStateException("覆盖目标不属于当前规则"));
            previousGeneration = binding.getGeneration();
            if (!Objects.equals(revision.getTargetGeneration(), previousGeneration))
                throw new IllegalStateException("覆盖目标已变化，请重新提交发布审批");
        } else if (revision.getTargetVersionId() != null) {
            binding = existing.stream().filter(item -> Objects.equals(item.getId(), revision.getTargetVersionId()))
                    .filter(item -> item.getSnapshotId() == null && Long.valueOf(0).equals(item.getGeneration())
                            && Integer.valueOf(0).equals(item.getStatus()) && Long.valueOf(0).equals(revision.getTargetGeneration()))
                    .findFirst().orElseThrow(() -> new IllegalStateException("迁移草稿预留的业务版本已变化，请重新预检"));
        } else {
            binding = new RuleVersionBinding();
            binding.setDefinitionId(revision.getDefinitionId());
            binding.setVersionNo(existing.stream().mapToInt(RuleVersionBinding::getVersionNo).max().orElse(0) + 1);
            binding.setGeneration(0L); binding.setStatus(1); insertBinding(binding);
        }
        snapshot.setDefinitionId(revision.getDefinitionId());
        snapshot.setVersion(readPublished(() -> history(revision.getDefinitionId())).stream().mapToInt(RuleDefinitionVersion::getVersion).max().orElse(0) + 1);
        snapshot.setBusinessVersion(binding.getVersionNo());
        snapshot.setVersionBindingId(binding.getId()); snapshot.setBindingGeneration(previousGeneration + 1);
        snapshot.setRevisionId(revision.getId()); snapshot.setArtifactId(revision.getArtifactId());
        insertSnapshot(snapshot);
        binding.setSnapshotId(snapshot.getId()); binding.setGeneration(previousGeneration + 1);
        binding.setRuntimeArtifactId(null);
        binding.setRuntimeArtifactDigest(null);
        binding.setRuntimeCompiledScript(null);
        binding.setStatus(1); binding.setUpdateTime(LocalDateTime.now()); updateBinding(binding, previousGeneration);
        return binding;
    }

    /**
     * 查找已分配的最大业务版本号，包括预留和下线的绑定。
     *
     * @param definitionId 所属规则主键
     * @return 最大版本号，尚未分配时为 0
     */
    public int latestBusinessVersion(Long definitionId) {
        return bindings(definitionId).stream().mapToInt(RuleVersionBinding::getVersionNo).max().orElse(0);
    }

    /**
     * 由业务版本号查找绑定，不检查在线状态。
     *
     * @param definitionId 所属规则主键
     * @param versionNo 页面展示的业务版本号
     * @return 对应版本的绑定，执行前还须确认是否生效
     */
    public RuleVersionBinding requireBusinessVersion(Long definitionId, Integer versionNo) {
        return readPublished(() -> bindings(definitionId)).stream().filter(value -> Objects.equals(value.getVersionNo(), versionNo))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("原规则版本号不存在"));
    }

    /**
     * 按绑定主键限定规则归属并检查在线状态。
     *
     * @param definitionId 所属规则主键
     * @param bindingId 已选中的业务版本绑定主键
     * @return 可用的版本绑定
     */
    public RuleVersionBinding requireBinding(Long definitionId, Long bindingId) {
        RuleVersionBinding binding = readPublished(() -> bindings(definitionId)).stream().filter(item -> Objects.equals(bindingId, item.getId()))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("指定规则版本不存在"));
        if (!Integer.valueOf(1).equals(binding.getStatus())) throw new IllegalStateException("指定规则版本已下线");
        return binding;
    }

    /**
     * 设计器按快照主键读取仍由有效业务版本指向的设计。缺少 ID 或已被覆盖时返回 null。
     *
     * @param definitionId 规则定义主键
     * @param snapshotId 发布历史行主键
     * @return 用于展示设计的快照或 null
     */
    public RuleDefinitionVersion designSnapshot(Long definitionId,Long snapshotId) {
        if(definitionId==null || snapshotId==null) return null;
        boolean published=readPublished(() -> bindings(definitionId)).stream().anyMatch(binding ->
                Integer.valueOf(1).equals(binding.getStatus()) && snapshotId.equals(binding.getSnapshotId()));
        if(!published)return null;
        return readPublished(() -> versionMapper.selectList(new LambdaQueryWrapper<RuleDefinitionVersion>()
                .select(RuleDefinitionVersion::getId,RuleDefinitionVersion::getDefinitionId,RuleDefinitionVersion::getVersion,
                        RuleDefinitionVersion::getBusinessVersion,RuleDefinitionVersion::getVersionBindingId,RuleDefinitionVersion::getBindingGeneration,
                        RuleDefinitionVersion::getRevisionId,RuleDefinitionVersion::getArtifactId,RuleDefinitionVersion::getArtifactDigest,
                        RuleDefinitionVersion::getModelJson,RuleDefinitionVersion::getCompiledScript,RuleDefinitionVersion::getCompiledType,
                        RuleDefinitionVersion::getOpenApiConfigJson)
                .eq(RuleDefinitionVersion::getDefinitionId,definitionId).eq(RuleDefinitionVersion::getId,snapshotId)))
                .stream().findFirst().orElse(null);
    }

    /**
     * 解析业务版本当前指向的快照，并检查该快照所属的规则。
     *
     * @param definitionId 所属规则主键
     * @param bindingId 业务版本绑定主键
     * @return 当前绑定代次对应的发布快照
     */
    public RuleDefinitionVersion resolveSnapshot(Long definitionId, Long bindingId) {
        RuleVersionBinding binding = requireBinding(definitionId, bindingId);
        return resolveSnapshot(binding);
    }

    /**
     * 根据已选定的绑定读取它指向的精确快照，并核对规则归属，无法确认时拒绝执行。
     *
     * @param binding 已核验的版本绑定
     * @return 当前代次对应的发布记录
     */
    private RuleDefinitionVersion resolveSnapshot(RuleVersionBinding binding) {
        return executionVersion(binding, originalVersion(binding));
    }

    RuleDefinitionVersion originalVersion(RuleVersionBinding binding) {
        RuleDefinitionVersion snapshot = readPublished(() -> versionMapper.selectById(binding.getSnapshotId()));
        if (snapshot == null || !binding.getDefinitionId().equals(snapshot.getDefinitionId()))
            throw new IllegalStateException("指定版本快照缺失");
        return snapshot;
    }

    /** 业务执行读取联动后的投影。不能改写 MyBatis 事务缓存中的历史对象。 */
    static RuleDefinitionVersion executionVersion(RuleVersionBinding binding, RuleDefinitionVersion original) {
        if (binding.getRuntimeArtifactId() == null) return original;
        if (!Objects.equals(binding.getSnapshotId(), original.getId()) || binding.getRuntimeArtifactDigest() == null
                || binding.getRuntimeCompiledScript() == null || binding.getRuntimeCompiledScript().isBlank())
            throw new IllegalStateException("规则业务版本运行制品不完整");
        var current = new RuleDefinitionVersion();
        org.springframework.beans.BeanUtils.copyProperties(original, current);
        current.setArtifactId(binding.getRuntimeArtifactId());
        current.setArtifactDigest(binding.getRuntimeArtifactDigest());
        current.setCompiledScript(binding.getRuntimeCompiledScript());
        return current;
    }

    /** 仅更新当前代次的运行指向，不追加用户发布记录。 */
    void installRuntime(RuleVersionBinding binding, Long artifactId, String digest, String script) {
        if (artifactId == null || digest == null || script == null || script.isBlank())
            throw new IllegalArgumentException("规则运行制品不完整");
        if (bindingMapper.update(null, new LambdaUpdateWrapper<RuleVersionBinding>()
                .eq(RuleVersionBinding::getId, binding.getId()).eq(RuleVersionBinding::getDefinitionId, binding.getDefinitionId())
                .eq(RuleVersionBinding::getGeneration, binding.getGeneration())
                .eq(RuleVersionBinding::getSnapshotId, binding.getSnapshotId()).eq(RuleVersionBinding::getStatus, 1)
                .set(RuleVersionBinding::getRuntimeArtifactId, artifactId)
                .set(RuleVersionBinding::getRuntimeArtifactDigest, digest)
                .set(RuleVersionBinding::getRuntimeCompiledScript, script)
                .set(RuleVersionBinding::getUpdateTime, LocalDateTime.now())) != 1)
            throw new IllegalStateException("规则业务版本已变化，请刷新后重新发布");
    }

    /**
     * 调用前须完成项目范围和规则有效性授权。使用副本承载选择结果，以免改写共享发布对象。
     *
     * @param latest 已授权的当前发布记录
     * @param bindingId 指定业务版本的绑定主键，传 null 则执行传入的发布记录
     * @return 本次执行的脚本及归属。并发覆盖时按旧记录自身的修订与脚本匹配其代次
     * @throws IllegalStateException 指定绑定已下线或缺少可执行的快照、制品或脚本
     */
    public RulePublished resolvePublished(RulePublished latest, Long bindingId) {
        if (latest == null) throw new IllegalArgumentException("规则未发布或不可访问");
        RulePublished result = com.alibaba.fastjson.JSON.parseObject(com.alibaba.fastjson.JSON.toJSONString(latest), RulePublished.class);
        if (bindingId != null) {
            RuleVersionBinding binding = requireBinding(latest.getDefinitionId(), bindingId);
            RuleDefinitionVersion snapshot = resolveSnapshot(binding);
            if (snapshot.getArtifactId() == null || snapshot.getRevisionId() == null)
                throw new IllegalStateException("该历史版本缺少可验证制品，请通过覆盖发布补全后再指定调用");
            result.setVersion(binding.getVersionNo()); result.setVersionBindingId(binding.getId()); result.setBindingGeneration(binding.getGeneration());
            // 同一业务号和修订的依赖可能重建过。业务调用必须使用已核验的生产制品，原始历史记录仍不变。
            if (usesProductionArtifact(latest, snapshot)) return result;
            result.setRevisionId(snapshot.getRevisionId()); result.setArtifactId(snapshot.getArtifactId()); result.setArtifactDigest(snapshot.getArtifactDigest());
            result.setModelJson(snapshot.getModelJson()); result.setCompiledScript(snapshot.getCompiledScript()); result.setCompiledType(snapshot.getCompiledType());
            result.setOpenApiConfigJson(snapshot.getOpenApiConfigJson());
            if (snapshot.getCompiledScript() == null || snapshot.getCompiledScript().isBlank()) throw new IllegalStateException("指定版本没有可执行脚本");
        } else {
            bindings(latest.getDefinitionId()).stream().filter(binding -> Objects.equals(binding.getVersionNo(), latest.getVersion()))
                    .findFirst().ifPresent(binding -> {
                        result.setVersionBindingId(binding.getId());
                        // The published row may have been read just before an overwrite committed.
                        // Attribute its immutable script to its own generation, never to the new pointer.
                        result.setBindingGeneration(history(latest.getDefinitionId()).stream()
                                .filter(snapshot -> businessVersion(snapshot) == latest.getVersion()
                                        && Objects.equals(snapshot.getRevisionId(), latest.getRevisionId())
                                        && Objects.equals(snapshot.getCompiledScript(), latest.getCompiledScript()))
                                .map(snapshot -> snapshot.getBindingGeneration() == null ? 1L : snapshot.getBindingGeneration())
                                .max(Long::compareTo).orElse(0L));
                    });
        }
        return result;
    }

    static boolean usesProductionArtifact(RulePublished active, RuleDefinitionVersion version) {
        return active != null && version != null && active.getArtifactId() != null
                && active.getRevisionId() != null && Objects.equals(active.getDefinitionId(), version.getDefinitionId())
                && Objects.equals(active.getVersion(), businessVersion(version))
                && Objects.equals(active.getRevisionId(), version.getRevisionId())
                && !Objects.equals(active.getArtifactId(), version.getArtifactId());
    }

    /**
     * 查询版本及其可用的字段详情。
     *
     * @param definitionId 规则定义主键
     * @return 按业务版本降序排列的列表
     */
    public List<Map<String, Object>> publishedVersions(Long definitionId) {
        return publishedVersions(definitionId, true);
    }

    /**
     * 为控制台生成版本下拉列表。行 id 用于打开快照，bindingId 和 generation 用于覆盖送审。
     *
     * @param definitionId 所属规则定义主键
     * @param includeFields 是否额外解析可用制品的字段和诊断
     * @return 按业务版本号降序的有效绑定。latest 标记当前生产修订，不能用列表首行替代
     */
    public List<Map<String, Object>> publishedVersions(Long definitionId, boolean includeFields) {
        List<Map<String, Object>> result = new ArrayList<>();
        Map<Long, RuleDefinitionVersion> snapshots = new HashMap<>();
        for (RuleDefinitionVersion version : readPublished(() -> versionMapper.selectList(new LambdaQueryWrapper<RuleDefinitionVersion>()
                .select(RuleDefinitionVersion::getId, RuleDefinitionVersion::getRevisionId, RuleDefinitionVersion::getArtifactId,
                        RuleDefinitionVersion::getArtifactDigest, RuleDefinitionVersion::getPublishTime)
                .eq(RuleDefinitionVersion::getDefinitionId, definitionId)))) {
            snapshots.put(version.getId(), version);
        }
        var production = publishedMapper.selectOne(new LambdaQueryWrapper<RulePublished>()
                .select(RulePublished::getVersion, RulePublished::getRevisionId)
                .eq(RulePublished::getDefinitionId, definitionId).eq(RulePublished::getStatus, 1));
        for (RuleVersionBinding binding : readPublished(() -> bindings(definitionId))) {
            RuleDefinitionVersion snapshot = snapshots.get(binding.getSnapshotId());
            if (snapshot == null || !Integer.valueOf(1).equals(binding.getStatus())) continue;
            snapshot = executionVersion(binding, snapshot);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", snapshot.getId()); row.put("version", binding.getVersionNo());
            row.put("latest", production != null && Objects.equals(production.getVersion(), binding.getVersionNo())
                    && Objects.equals(production.getRevisionId(), snapshot.getRevisionId()));
            row.put("bindingId", binding.getId()); row.put("generation", binding.getGeneration());
            row.put("revisionId", snapshot.getRevisionId()); row.put("publishTime", snapshot.getPublishTime());
            boolean available = snapshot.getArtifactId() != null && snapshot.getRevisionId() != null;
            row.put("available", available);
            if (includeFields && available && fieldSnapshotResolver != null) {
                RulePublished published = new RulePublished();
                published.setDefinitionId(definitionId); published.setRevisionId(snapshot.getRevisionId());
                published.setArtifactId(snapshot.getArtifactId()); published.setArtifactDigest(snapshot.getArtifactDigest());
                var fields = fieldSnapshotResolver.resolve(published);
                row.put("inputFields", fields.getInputFields());
                row.put("outputFields", fields.getOutputFields());
                if (fields.getDiagnostics().stream().anyMatch(issue -> "ERROR".equals(issue.getSeverity()))) row.put("available", false);
            }
            result.add(row);
        }
        result.sort((a, b) -> Integer.compare((Integer) b.get("version"), (Integer) a.get("version")));
        return result;
    }

    /**
     * 查询规则的全部业务版本绑定，供分配版本和定位具体代次。
     *
     * @param definitionId 规则定义主键
     * @return 包含未启用或已下线记录的绑定列表
     */
    protected List<RuleVersionBinding> bindings(Long definitionId) {
        return bindingMapper.selectList(new LambdaQueryWrapper<RuleVersionBinding>().eq(RuleVersionBinding::getDefinitionId, definitionId));
    }
    /**
     * 按定义主键读取保留的发布历史，供兼容旧绑定及核对实际代次。
     *
     * @param definitionId 规则定义主键
     * @return 该规则的不可变快照列表
     */
    protected List<RuleDefinitionVersion> history(Long definitionId) {
        return versionMapper.selectList(new LambdaQueryWrapper<RuleDefinitionVersion>().eq(RuleDefinitionVersion::getDefinitionId, definitionId));
    }
    /**
     * 新增预留或生效的业务版本绑定，未写入单条记录时中止事务。
     *
     * @param binding 待登记的规则版本绑定
     */
    protected void insertBinding(RuleVersionBinding binding) {
        if (bindingMapper.insert(binding) != 1) throw new IllegalStateException("写入规则版本绑定失败");
    }
    /**
     * 仅在旧代次仍匹配时切换快照，防止并发覆盖其他发布结果。
     *
     * @param binding 指向新快照的绑定
     * @param previousGeneration 发起变更前的绑定代次
     */
    protected void updateBinding(RuleVersionBinding binding, long previousGeneration) {
        if (bindingMapper.update(null, new LambdaUpdateWrapper<RuleVersionBinding>()
                .eq(RuleVersionBinding::getId, binding.getId()).eq(RuleVersionBinding::getGeneration, previousGeneration)
                .set(RuleVersionBinding::getGeneration, binding.getGeneration()).set(RuleVersionBinding::getSnapshotId, binding.getSnapshotId())
                .set(RuleVersionBinding::getRuntimeArtifactId, null).set(RuleVersionBinding::getRuntimeArtifactDigest, null)
                .set(RuleVersionBinding::getRuntimeCompiledScript, null)
                .set(RuleVersionBinding::getStatus, binding.getStatus()).set(RuleVersionBinding::getUpdateTime, binding.getUpdateTime())) != 1)
            throw new IllegalStateException("规则版本已被其他发布修改");
    }
    /**
     * 将新发布内容写为独立的历史快照，供绑定记录保存其主键。
     *
     * @param snapshot 已填入规则身份与版本信息的发布历史
     */
    protected void insertSnapshot(RuleDefinitionVersion snapshot) {
        if (versionMapper.insert(snapshot) != 1) throw new IllegalStateException("写入发布快照失败");
    }
}
