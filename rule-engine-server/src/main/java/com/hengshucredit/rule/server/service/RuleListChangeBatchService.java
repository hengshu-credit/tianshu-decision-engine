package com.hengshucredit.rule.server.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.dto.GovernanceDraftRequest;
import com.hengshucredit.rule.model.dto.RuleListChangeBatchResult;
import com.hengshucredit.rule.model.dto.RuleListRecordChangeRequest;
import com.hengshucredit.rule.model.entity.GovernanceApprovalRequest;
import com.hengshucredit.rule.model.entity.RuleListChangeBatch;
import com.hengshucredit.rule.model.entity.RuleListChangeItem;
import com.hengshucredit.rule.model.entity.RuleListLibrary;
import com.hengshucredit.rule.model.entity.RuleListRecord;
import com.hengshucredit.rule.model.entity.RuleListRecordLog;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.governance.GovernanceApprovalService;
import com.hengshucredit.rule.server.governance.GovernanceIssue;
import com.hengshucredit.rule.server.governance.GovernanceResourceTypes;
import com.hengshucredit.rule.server.governance.ResourceSnapshot;
import com.hengshucredit.rule.server.mapper.RuleListChangeBatchMapper;
import com.hengshucredit.rule.server.mapper.RuleListChangeItemMapper;
import com.hengshucredit.rule.server.mapper.RuleListLibraryMapper;
import com.hengshucredit.rule.server.mapper.RuleListRecordLogMapper;
import com.hengshucredit.rule.server.mapper.RuleListRecordMapper;
import jakarta.annotation.Resource;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.context.annotation.Lazy;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.InputStream;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** 将单条编辑和 Excel 导入统一暂存为审批批次。提交前检查重复项与基线，审批生效时重新核验并写入正式名单。 */
@Service
public class RuleListChangeBatchService {

    private static final String STAGED = "STAGED";
    private static final String VALIDATION_FAILED = "VALIDATION_FAILED";
    private static final String VALID = "VALID";
    private static final String DUPLICATE = "DUPLICATE";
    private static final String INVALID = "INVALID";
    private static final Set<String> OPERATIONS = Set.of(
            "ADD", "UPDATE", "DELETE");
    private static final Set<String> ITEM_TYPES = Set.of(
            "MOBILE", "ID_CARD", "ADDRESS", "IP", "DEVICE",
            "NAME", "GPS", "EMAIL", "BANK_CARD", "OTHER");
    private static final DateTimeFormatter DATE_TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter DATE_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final int SAMPLE_LIMIT = 5;
    private static final int MAX_IMPORT_ROWS = 100_000;

    @Resource
    private com.hengshucredit.rule.server.security.ConsoleProjectAccess consoleAccess;

    @Resource
    private RuleListChangeBatchMapper batchMapper;
    @Resource
    private RuleListChangeItemMapper itemMapper;
    @Resource
    private RuleListLibraryMapper libraryMapper;
    @Resource
    private RuleListRecordMapper recordMapper;
    @Resource
    private RuleListRecordLogMapper logMapper;
    @Resource
    @Lazy
    private GovernanceApprovalService approvalService;

    /**
     * 把单条新增、修改或删除转成候选行，沿用批量校验与审批流程。
     *
     * @param listId 名单库主键
     * @param request 本次操作的请求内容
     * @param actor 记录本次变更的操作者
     * @return 暂存状态、可提交标志及审批单信息
     */
    @Transactional
    public RuleListChangeBatchResult stageSingle(
            Long listId, RuleListRecordChangeRequest request,
            String actor) {
        if (request == null || request.getRecord() == null) {
            throw new IllegalArgumentException("名单变更内容不能为空");
        }
        String operation = hasText(request.getOperation())
                ? request.getOperation()
                : request.getRecord().getLastOperation();
        return stage(listId, "SINGLE", List.of(new Candidate(
                1, operation, copyRecord(request.getRecord()), null)),
                actor);
    }

    /**
     * 解析上传的名单表格并保留原始行号，交给统一暂存流程。
     *
     * @param listId 名单库主键
     * @param file 导入的Excel文件
     * @param actor 记录本次变更的操作者
     * @return 批次统计及逐行问题
     * @throws Exception 读取待导入的名单工作簿失败
     */
    @Transactional
    public RuleListChangeBatchResult stageImport(
            Long listId, MultipartFile file, String actor) throws Exception {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("请上传 Excel 文件");
        }
        return stage(listId, "IMPORT", parseWorkbook(file), actor);
    }

    /**
     * 从持久化批次、所属库与明细还原审批内容，名单库缺失时拒绝继续。
     *
     * @param batchId 暂存变更批次主键
     * @return 包含批次摘要与脱敏样本的治理快照
     */
    public ResourceSnapshot loadBatchSnapshot(Long batchId) {
        RuleListChangeBatch batch = requireBatch(loadBatch(batchId), batchId);
        RuleListLibrary library = loadLibrary(batch.getListId());
        if (library == null) {
            throw new IllegalArgumentException(
                    "名单变更批次所属名单库不存在");
        }
        List<RuleListChangeItem> items = loadBatchItems(batchId);
        return new ResourceSnapshot(CanonicalJson.write(
                batchSnapshot(batch, library, items)),
                "ACTIVE", null, null);
    }

    /**
     * 送审前检查当前批次的状态、摘要与目标记录是否仍符合要求。
     *
     * @param batchId 暂存变更批次主键
     * @param expectedDigest 审批快照记录的预期批次摘要
     * @return 批次及记录级审批问题列表
     */
    public List<GovernanceIssue> validateBatch(
            Long batchId, String expectedDigest) {
        RuleListChangeBatch batch = loadBatch(batchId);
        if (batch == null) {
            return List.of(issue("LIST_BATCH_NOT_FOUND",
                    "名单变更批次不存在", batchId, "$"));
        }
        return validateBatchState(batch, loadBatchItems(batchId),
                expectedDigest, false);
    }

    /**
     * 加锁复查批次和目标记录，逐条应用有效变更并标记已生效，发生并发冲突时整批回滚。
     *
     * @param batchId 暂存变更批次主键
     * @param expectedDigest 审批快照记录的预期批次摘要
     * @param actor 记录本次变更的操作者
     * @return 已完成应用的批次主键
     */
    @Transactional
    public Long applyBatch(Long batchId, String expectedDigest,
                           String actor) {
        String operator = requireActor(actor);
        RuleListChangeBatch batch = requireBatch(
                loadBatchForUpdate(batchId), batchId);
        List<RuleListChangeItem> items = loadBatchItems(batchId);
        List<GovernanceIssue> issues = validateBatchState(
                batch, items, expectedDigest, true);
        if (!issues.isEmpty()) {
            throw new IllegalStateException(
                    "list batch baseline validation failed: "
                            + issues.get(0).message());
        }
        try {
            for (RuleListChangeItem item : items) {
                if (VALID.equals(item.getValidationStatus())) {
                    applyItem(batch.getListId(), item, operator);
                }
            }
        } catch (DuplicateKeyException collision) {
            throw new IllegalStateException(
                    "名单记录已被并发修改，本批次未生效，请重新发起审批",
                    collision);
        }
        batch.setStatus("APPLIED");
        batch.setAppliedBy(operator);
        batch.setAppliedTime(LocalDateTime.now());
        batch.setTerminalMessage(null);
        updateBatch(batch);
        return batch.getId();
    }

    /**
     * 审批流程结束时锁定批次并记录终态及原因。
     *
     * @param batchId 暂存变更批次主键
     * @param terminalStatus 要写入的终态编码
     * @param message 面向调用方的问题说明
     */
    @Transactional
    public void terminateBatch(Long batchId, String terminalStatus,
                               String message) {
        RuleListChangeBatch batch = requireBatch(
                loadBatchForUpdate(batchId), batchId);
        if (!STAGED.equals(batch.getStatus())) {
            return;
        }
        batch.setStatus(required(terminalStatus,
                "批次终态不能为空").toUpperCase(Locale.ROOT));
        batch.setTerminalMessage(trimToNull(message));
        updateBatch(batch);
    }

    /**
     * 复算摘要和分类计数，核对新增冲突、目标归属及修改前的内容摘要。
     *
     * @param batch 名单变更批次主记录
     * @param items 按原始行号排列的批次明细
     * @param expectedDigest 审批快照记录的预期批次摘要
     * @param lockRecords 是否锁定受影响名单行
     * @return 所有阻止本批次继续生效的问题
     */
    private List<GovernanceIssue> validateBatchState(
            RuleListChangeBatch batch,
            List<RuleListChangeItem> items,
            String expectedDigest,
            boolean lockRecords) {
        List<GovernanceIssue> issues = new ArrayList<>();
        Long batchId = batch.getId();
        if (!STAGED.equals(batch.getStatus())) {
            issues.add(issue("LIST_BATCH_NOT_STAGED",
                    "名单变更批次已结束，不能重复处理", batchId, "$"));
            return issues;
        }
        String actualDigest = digest(items);
        if (!Objects.equals(batch.getContentDigest(), expectedDigest)
                || !Objects.equals(batch.getContentDigest(), actualDigest)) {
            issues.add(issue("LIST_BATCH_CONTENT_CHANGED",
                    "名单变更内容已变化，请重新发起审批", batchId,
                    "$.contentDigest"));
        }
        BatchCounts actualCounts = counts(items);
        if (!sameCounts(batch, actualCounts)) {
            issues.add(issue("LIST_BATCH_COUNTS_CHANGED",
                    "名单变更统计与明细不一致，请重新发起审批", batchId,
                    "$.totalCount"));
        }
        try {
            requireLibrary(batch.getListId());
        } catch (IllegalArgumentException missingLibrary) {
            issues.add(issue("LIST_LIBRARY_NOT_FOUND",
                    missingLibrary.getMessage(), batchId, "$.listId"));
        }
        for (int index = 0; index < items.size(); index++) {
            RuleListChangeItem item = items.get(index);
            if (!VALID.equals(item.getValidationStatus())) continue;
            String path = "$.items[" + index + "]";
            RuleListRecord target = item.getTargetRecordId() == null
                    ? null : loadRecord(item.getTargetRecordId(), lockRecords);
            if ("ADD".equals(item.getOperation())) {
                RuleListRecord existing = findRecord(batch.getListId(),
                        item.getItemType(), item.getItemContent(), lockRecords);
                if (existing != null) {
                    issues.add(issue("LIST_BATCH_TARGET_EXISTS",
                            "待新增的名单内容已存在", batchId, path));
                }
                continue;
            }
            if (target == null
                    || !batch.getListId().equals(target.getListId())) {
                issues.add(issue("LIST_BATCH_TARGET_MISSING",
                        "待变更的名单记录已不存在", batchId, path));
                continue;
            }
            if (!Objects.equals(item.getBaselineDigest(),
                    recordDigest(target))) {
                issues.add(issue("LIST_BATCH_BASELINE_CHANGED",
                        "名单记录基线已变化，请重新发起审批",
                        batchId, path));
                continue;
            }
            if ("UPDATE".equals(item.getOperation())) {
                RuleListRecord duplicate = findRecord(batch.getListId(),
                        item.getItemType(), item.getItemContent(), lockRecords);
                if (duplicate != null
                        && !duplicate.getId().equals(target.getId())) {
                    issues.add(issue("LIST_BATCH_TARGET_EXISTS",
                            "修改后的名单内容已存在", batchId, path));
                }
            }
        }
        return issues;
    }

    /**
     * 将一项已通过复核的明细写入名单，删除时停用原记录并保留操作日志。
     *
     * @param listId 名单库主键
     * @param item 当前处理的变更明细
     * @param actor 记录本次变更的操作者
     */
    private void applyItem(Long listId, RuleListChangeItem item,
                           String actor) {
        RuleListRecord record;
        if ("ADD".equals(item.getOperation())) {
            record = new RuleListRecord();
            record.setListId(listId);
        } else {
            record = loadRecordForUpdate(item.getTargetRecordId());
            if (record == null) {
                throw new IllegalStateException(
                        "list record disappeared during batch apply");
            }
        }
        if ("DELETE".equals(item.getOperation())) {
            record.setStatus(0);
        } else {
            record.setItemType(item.getItemType());
            record.setItemContent(item.getItemContent());
            record.setEffectiveTime(item.getEffectiveTime());
            record.setExpireTime(item.getExpireTime());
            record.setReason(item.getReason());
            record.setRemark(item.getRemark());
            record.setStatus(item.getTargetStatus());
        }
        record.setLastOperation(item.getOperation());
        persistRecord(record);
        RuleListRecordLog log = new RuleListRecordLog();
        log.setListId(record.getListId());
        log.setRecordId(record.getId());
        log.setItemType(record.getItemType());
        log.setItemContent(record.getItemContent());
        log.setEffectiveTime(record.getEffectiveTime());
        log.setExpireTime(record.getExpireTime());
        log.setReason(record.getReason());
        log.setRemark(record.getRemark());
        log.setOperation(item.getOperation());
        log.setOperator(actor);
        persistLog(log);
    }

    /**
     * 校验每种操作所需权限，持久化全部校验结果，仅无非法行且存在有效变更时创建审批草稿。
     *
     * @param listId 名单库主键
     * @param sourceType 单条或批量导入的来源标识
     * @param candidates 从单条请求或工作簿提取的候选行
     * @param actor 记录本次变更的操作者
     * @return 批次号、统计数、错误和可选审批单主键
     */
    private RuleListChangeBatchResult stage(
            Long listId, String sourceType,
            List<Candidate> candidates, String actor) {
        RuleListLibrary library = requireLibrary(listId);
        String operator = requireActor(actor);
        List<RuleListChangeItem> items = validateCandidates(
                listId, candidates);
        if (consoleAccess != null) {
            Long projectId = "GLOBAL".equals(library.getScope()) ? null : library.getProjectId();
            consoleAccess.requirePermission("list:submit", projectId);
            consoleAccess.requirePermission("approval:submit", projectId);
            if ("IMPORT".equals(sourceType)) consoleAccess.requirePermission("list:upload", projectId);
            for (String operation : items.stream().map(RuleListChangeItem::getOperation).filter(Objects::nonNull).distinct().toList()) {
                switch (operation) {
                    case "ADD" -> consoleAccess.requirePermission("list:create", projectId);
                    case "UPDATE" -> consoleAccess.requirePermission("list:edit", projectId);
                    case "DELETE" -> consoleAccess.requirePermission("list:delete", projectId);
                    default -> { /* 非法操作由行校验报告。 */ }
                }
            }
        }
        BatchCounts counts = counts(items);
        String digest = digest(items);
        boolean submittable = counts.invalidCount == 0
                && counts.validCount() > 0;

        RuleListChangeBatch batch = new RuleListChangeBatch();
        batch.setListId(listId);
        batch.setSourceType(sourceType);
        batch.setStatus(submittable ? STAGED : VALIDATION_FAILED);
        batch.setTotalCount(counts.totalCount);
        batch.setAddCount(counts.addCount);
        batch.setUpdateCount(counts.updateCount);
        batch.setDeleteCount(counts.deleteCount);
        batch.setDuplicateCount(counts.duplicateCount);
        batch.setInvalidCount(counts.invalidCount);
        batch.setContentDigest(digest);
        batch.setCreatedBy(operator);
        if (!submittable && items.isEmpty()) {
            batch.setTerminalMessage("文件中没有可处理的名单数据");
        }
        insertBatch(batch);
        for (RuleListChangeItem item : items) {
            item.setBatchId(batch.getId());
            insertItem(item);
        }

        Long approvalRequestId = null;
        if (submittable) {
            GovernanceApprovalRequest approval = createApproval(
                    approvalDraft(batch, library, items), operator);
            approvalRequestId = approval.getId();
            batch.setApprovalRequestId(approvalRequestId);
            updateBatch(batch);
        }
        return result(batch, items, submittable, approvalRequestId);
    }

    /**
     * 按输入行检查字段和目标存在性，记录基线摘要，识别批内重复键及重复操作目标。
     *
     * @param listId 名单库主键
     * @param candidates 从单条请求或工作簿提取的候选行
     * @return 保留行号、校验状态与问题原因的明细
     */
    private List<RuleListChangeItem> validateCandidates(
            Long listId, List<Candidate> candidates) {
        List<RuleListChangeItem> result = new ArrayList<>();
        Set<String> seenKeys = new HashSet<>();
        Set<Long> seenTargets = new HashSet<>();
        for (Candidate candidate : candidates) {
            RuleListChangeItem item = toItem(candidate);
            if (candidate.error != null) {
                invalidate(item, candidate.error);
                result.add(item);
                continue;
            }
            try {
                normalize(item);
                String key = item.getItemType() + "\u0000"
                        + item.getItemContent();
                RuleListRecord target = resolveTarget(listId, item);
                if ("ADD".equals(item.getOperation())) {
                    if (target != null) {
                        duplicate(item, "名单内容已存在");
                    }
                } else if (target == null) {
                    invalidate(item, item.getTargetRecordId() == null ? "名单内容、内容类型：名单记录不存在" : "记录ID：名单记录不存在");
                } else {
                    item.setTargetRecordId(target.getId());
                    item.setBaselineDigest(recordDigest(target));
                    if ("DELETE".equals(item.getOperation())) {
                        copyTargetContent(item, target);
                        key = item.getItemType() + "\u0000"
                                + item.getItemContent();
                    } else {
                        RuleListRecord duplicate = findRecord(listId,
                                item.getItemType(), item.getItemContent());
                        if (duplicate != null
                                && !duplicate.getId().equals(target.getId())) {
                            duplicate(item, "修改后的名单内容已存在");
                        }
                    }
                }
                if (VALID.equals(item.getValidationStatus())) {
                    if (!seenKeys.add(key)
                            || item.getTargetRecordId() != null
                            && !seenTargets.add(item.getTargetRecordId())) {
                        duplicate(item, "同一批次存在重复变更");
                    }
                }
            } catch (IllegalArgumentException invalid) {
                invalidate(item, invalid.getMessage());
            }
            result.add(item);
        }
        return result;
    }

    /**
     * 将单条候选复制为待校验的批次明细，保留原始行号。
     *
     * @param candidate 解析得到的原始记录及操作
     * @return 待进一步规范和查重的明细
     */
    private RuleListChangeItem toItem(Candidate candidate) {
        RuleListRecord record = candidate.record == null
                ? new RuleListRecord() : candidate.record;
        RuleListChangeItem item = new RuleListChangeItem();
        item.setRowNumber(candidate.rowNumber);
        item.setOperation(candidate.operation);
        item.setTargetRecordId(record.getId());
        item.setItemType(record.getItemType());
        item.setItemContent(record.getItemContent());
        item.setEffectiveTime(record.getEffectiveTime());
        item.setExpireTime(record.getExpireTime());
        item.setReason(record.getReason());
        item.setRemark(record.getRemark());
        item.setTargetStatus(record.getStatus());
        item.setValidationStatus(VALID);
        return item;
    }

    /**
     * 规范操作和内容类型，校验必填内容、生效区间与目标状态，原地更新明细。
     *
     * @param item 当前处理的变更明细
     */
    private void normalize(RuleListChangeItem item) {
        String operation = normalizeOperation(item.getOperation());
        if (!OPERATIONS.contains(operation)) {
            throw new IllegalArgumentException("执行操作只能是新增、修改或删除");
        }
        item.setOperation(operation);
        if ("DELETE".equals(operation)
                && item.getTargetRecordId() != null
                && (!hasText(item.getItemType())
                || !hasText(item.getItemContent()))) {
            item.setTargetStatus(0);
            return;
        }
        item.setItemContent(required(item.getItemContent(),
                "名单内容不能为空"));
        item.setItemType(normalizeItemType(item.getItemType()));
        if (item.getEffectiveTime() != null
                && item.getExpireTime() != null
                && item.getExpireTime().isBefore(item.getEffectiveTime())) {
            throw new IllegalArgumentException("失效时间不能早于生效时间");
        }
        if (item.getTargetStatus() == null) item.setTargetStatus(1);
        if (item.getTargetStatus() != 0 && item.getTargetStatus() != 1) {
            throw new IllegalArgumentException("名单状态只能是启用或停用");
        }
    }

    /**
     * 优先按记录主键核对所属库，缺少主键时按库内类型和内容定位。
     *
     * @param listId 名单库主键
     * @param item 当前处理的变更明细
     * @return 匹配的当前记录，未找到时为空
     */
    private RuleListRecord resolveTarget(
            Long listId, RuleListChangeItem item) {
        if (item.getTargetRecordId() != null) {
            RuleListRecord target = loadRecord(item.getTargetRecordId());
            return target != null && listId.equals(target.getListId())
                    ? target : null;
        }
        return findRecord(listId, item.getItemType(),
                item.getItemContent());
    }

    /**
     * 为删除等操作回填实际目标内容，避免使用请求中未经核对的记录信息。
     *
     * @param item 当前处理的变更明细
     * @param target 已验证归属的原记录
     */
    private void copyTargetContent(RuleListChangeItem item,
                                   RuleListRecord target) {
        item.setItemType(target.getItemType());
        item.setItemContent(target.getItemContent());
        item.setEffectiveTime(target.getEffectiveTime());
        item.setExpireTime(target.getExpireTime());
        item.setReason(target.getReason());
        item.setRemark(target.getRemark());
        item.setTargetStatus(0);
    }

    /**
     * 将批次快照和各类变更数量写入治理草稿，供审批人检查。
     *
     * @param batch 名单变更批次主记录
     * @param library 目标名单库
     * @param items 按原始行号排列的批次明细
     * @return 关联实际名单库范围的草稿请求
     */
    private GovernanceDraftRequest approvalDraft(
            RuleListChangeBatch batch, RuleListLibrary library,
            List<RuleListChangeItem> items) {
        Map<String, Object> snapshot = batchSnapshot(
                batch, library, items);
        GovernanceDraftRequest draft = new GovernanceDraftRequest();
        draft.setResourceType(GovernanceResourceTypes.LIST_RECORD_BATCH);
        draft.setProjectId("GLOBAL".equals(library.getScope())
                ? 0L : library.getProjectId());
        draft.setAction("CREATE");
        draft.setSnapshotJson(CanonicalJson.write(snapshot));
        draft.setChangeSummary("名单变更批次：新增 "
                + batch.getAddCount() + "，修改 "
                + batch.getUpdateCount() + "，删除 "
                + batch.getDeleteCount());
        return draft;
    }

    /**
     * 为审批页选取最多五个样本并遮蔽原始名单内容。
     *
     * @param items 按原始行号排列的批次明细
     * @return 可展示的变更样本
     */
    private List<Map<String, Object>> samples(
            List<RuleListChangeItem> items) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (RuleListChangeItem item : items) {
            if (!VALID.equals(item.getValidationStatus())) continue;
            Map<String, Object> sample = new LinkedHashMap<>();
            sample.put("operation", item.getOperation());
            sample.put("itemType", item.getItemType());
            sample.put("itemContent", mask(item.getItemContent()));
            result.add(sample);
            if (result.size() == SAMPLE_LIMIT) break;
        }
        return result;
    }

    /**
     * 汇总批次身份、名单库、校验数量及样本，供审批详情和快照复核使用。
     *
     * @param batch 名单变更批次主记录
     * @param library 目标名单库
     * @param items 按原始行号排列的批次明细
     * @return 可规范序列化的审批摘要
     */
    private Map<String, Object> batchSnapshot(
            RuleListChangeBatch batch, RuleListLibrary library,
            List<RuleListChangeItem> items) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("batchId", batch.getId());
        snapshot.put("listId", library.getId());
        snapshot.put("listCode", library.getListCode());
        snapshot.put("listName", library.getListName());
        snapshot.put("sourceType", batch.getSourceType());
        snapshot.put("totalCount", batch.getTotalCount());
        snapshot.put("addCount", batch.getAddCount());
        snapshot.put("updateCount", batch.getUpdateCount());
        snapshot.put("deleteCount", batch.getDeleteCount());
        snapshot.put("duplicateCount", batch.getDuplicateCount());
        snapshot.put("invalidCount", batch.getInvalidCount());
        snapshot.put("contentDigest", batch.getContentDigest());
        snapshot.put("samples", samples(items));
        return snapshot;
    }

    /**
     * 整理批次状态和逐行问题，保留原工作簿行号便于修正。
     *
     * @param batch 名单变更批次主记录
     * @param items 按原始行号排列的批次明细
     * @param submittable 是否具备创建审批单的条件
     * @param approvalRequestId 已创建的审批单主键，无法提交时为空
     * @return 提交名单变更后页面需要的结果
     */
    private RuleListChangeBatchResult result(
            RuleListChangeBatch batch, List<RuleListChangeItem> items,
            boolean submittable, Long approvalRequestId) {
        RuleListChangeBatchResult result = new RuleListChangeBatchResult();
        result.setBatchId(batch.getId());
        result.setApprovalRequestId(approvalRequestId);
        result.setSubmittable(submittable);
        result.setTotalCount(batch.getTotalCount());
        result.setAddCount(batch.getAddCount());
        result.setUpdateCount(batch.getUpdateCount());
        result.setDeleteCount(batch.getDeleteCount());
        result.setDuplicateCount(batch.getDuplicateCount());
        result.setInvalidCount(batch.getInvalidCount());
        result.setContentDigest(batch.getContentDigest());
        List<String> errors = new ArrayList<>();
        for (RuleListChangeItem item : items) {
            if (!INVALID.equals(item.getValidationStatus())) continue;
            errors.add("第 " + item.getRowNumber() + " 行："
                    + item.getValidationMessage());
        }
        if (items.isEmpty()) errors.add("文件中没有可处理的名单数据");
        result.setErrors(errors);
        return result;
    }

    /**
     * 按校验状态区分无效行与重复行，再统计有效的新增、修改和删除。
     *
     * @param items 按原始行号排列的批次明细
     * @return 批次各类数量
     */
    private BatchCounts counts(List<RuleListChangeItem> items) {
        BatchCounts result = new BatchCounts();
        result.totalCount = items.size();
        for (RuleListChangeItem item : items) {
            if (DUPLICATE.equals(item.getValidationStatus())) {
                result.duplicateCount++;
            } else if (INVALID.equals(item.getValidationStatus())) {
                result.invalidCount++;
            } else if ("ADD".equals(item.getOperation())) {
                result.addCount++;
            } else if ("UPDATE".equals(item.getOperation())) {
                result.updateCount++;
            } else if ("DELETE".equals(item.getOperation())) {
                result.deleteCount++;
            }
        }
        return result;
    }

    /**
     * 按明细顺序对操作与校验依据计算摘要，用于审批前后复核。
     *
     * @param items 按原始行号排列的批次明细
     * @return 批次内容的 SHA-256 摘要
     */
    private String digest(List<RuleListChangeItem> items) {
        List<Map<String, Object>> value = new ArrayList<>();
        for (RuleListChangeItem item : items) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("rowNumber", item.getRowNumber());
            row.put("operation", item.getOperation());
            row.put("targetRecordId", item.getTargetRecordId());
            row.put("itemType", item.getItemType());
            row.put("itemContent", item.getItemContent());
            row.put("effectiveTime", item.getEffectiveTime());
            row.put("expireTime", item.getExpireTime());
            row.put("reason", item.getReason());
            row.put("remark", item.getRemark());
            row.put("targetStatus", item.getTargetStatus());
            row.put("validationStatus", item.getValidationStatus());
            row.put("validationMessage", item.getValidationMessage());
            row.put("baselineDigest", item.getBaselineDigest());
            value.add(row);
        }
        return Sha256Digests.text(CanonicalJson.write(value));
    }

    /**
     * 暂存时固定原记录的关键字段，生效前重算以识别并发修改。
     *
     * @param record 待处理的名单记录
     * @return 记录内容摘要，记录不存在时为空
     */
    public String recordDigest(RuleListRecord record) {
        if (record == null) return null;
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("id", record.getId());
        value.put("listId", record.getListId());
        value.put("itemType", record.getItemType());
        value.put("itemContent", record.getItemContent());
        value.put("effectiveTime", record.getEffectiveTime());
        value.put("expireTime", record.getExpireTime());
        value.put("reason", record.getReason());
        value.put("remark", record.getRemark());
        value.put("status", record.getStatus());
        return Sha256Digests.text(CanonicalJson.write(value));
    }

    /**
     * 按模板列解析最多十万行名单数据，跳过空行并保留单行解析失败原因。
     *
     * @param file 导入的Excel文件
     * @return 可继续校验的候选行列表
     * @throws Exception 读取待导入的名单工作簿失败
     */
    private List<Candidate> parseWorkbook(MultipartFile file)
            throws Exception {
        List<Candidate> result = new ArrayList<>();
        DataFormatter formatter = new DataFormatter(Locale.CHINA);
        try (InputStream input = file.getInputStream();
             Workbook workbook = new XSSFWorkbook(input)) {
            Sheet sheet = workbook.getSheetAt(0);
            if (sheet.getLastRowNum() > MAX_IMPORT_ROWS) {
                throw new IllegalArgumentException("名单导入最多支持 " + MAX_IMPORT_ROWS + " 行");
            }
            for (int index = 1; index <= sheet.getLastRowNum(); index++) {
                Row row = sheet.getRow(index);
                if (row == null || isBlankRow(row, formatter)) continue;
                RuleListRecord record = new RuleListRecord();
                String operation = null;
                String error = null;
                try {
                    record.setItemContent(cellText(row, 0, formatter));
                    record.setItemType(cellText(row, 1, formatter));
                    record.setEffectiveTime(cellDateTime(
                            row.getCell(2), formatter, "生效时间"));
                    record.setExpireTime(cellDateTime(
                            row.getCell(3), formatter, "失效时间"));
                    record.setReason(cellText(row, 4, formatter));
                    record.setRemark(cellText(row, 5, formatter));
                    operation = cellText(row, 6, formatter);
                    record.setId(cellLong(row.getCell(8), formatter));
                    record.setStatus(1);
                } catch (RuntimeException invalid) {
                    error = invalid.getMessage();
                }
                result.add(new Candidate(index + 1, operation,
                        record, error));
            }
        }
        return result;
    }

    /**
     * 按主键读取现有暂存批次。
     *
     * @param batchId 暂存变更批次主键
     * @return 批次主记录，无主键时为空
     */
    protected RuleListChangeBatch loadBatch(Long batchId) {
        return batchId == null ? null : batchMapper.selectById(batchId);
    }

    /**
     * 在生效或关闭审批批次前按主键取得排他行锁。
     *
     * @param batchId 暂存变更批次主键
     * @return 本事务锁定的批次记录
     */
    protected RuleListChangeBatch loadBatchForUpdate(Long batchId) {
        return batchId == null ? null : batchMapper.selectOne(
                new LambdaQueryWrapper<RuleListChangeBatch>()
                        .eq(RuleListChangeBatch::getId, batchId)
                        .last("FOR UPDATE"));
    }

    /**
     * 按行号和明细主键稳定读取，保证复算摘要的次序与暂存一致。
     *
     * @param batchId 暂存变更批次主键
     * @return 批次全部变更明细
     */
    protected List<RuleListChangeItem> loadBatchItems(Long batchId) {
        return itemMapper.selectList(
                new LambdaQueryWrapper<RuleListChangeItem>()
                        .eq(RuleListChangeItem::getBatchId, batchId)
                        .orderByAsc(RuleListChangeItem::getRowNumber)
                        .orderByAsc(RuleListChangeItem::getId));
    }

    /**
     * 查询变更所属名单库，供权限和状态检查。
     *
     * @param listId 名单库主键
     * @return 名单库记录
     */
    protected RuleListLibrary loadLibrary(Long listId) {
        return libraryMapper.selectById(listId);
    }

    /**
     * 预检时按主键读取原记录作为变更基线。
     *
     * @param recordId 名单记录主键
     * @return 当前名单记录，未找到时为空
     */
    protected RuleListRecord loadRecord(Long recordId) {
        return recordMapper.selectById(recordId);
    }

    /**
     * 在生效事务中锁定待修改或删除的记录。
     *
     * @param recordId 名单记录主键
     * @return 已锁定的当前记录
     */
    protected RuleListRecord loadRecordForUpdate(Long recordId) {
        return recordMapper.selectOne(
                new LambdaQueryWrapper<RuleListRecord>()
                        .eq(RuleListRecord::getId, recordId)
                        .last("FOR UPDATE"));
    }

    /**
     * 校验候选是否已经在同一名单库存在。
     *
     * @param listId 名单库主键
     * @param itemType 名单内容类型
     * @param itemContent 名单记录原始内容
     * @return 匹配指定类型及内容的记录
     */
    protected RuleListRecord findRecord(
            Long listId, String itemType, String itemContent) {
        return recordMapper.selectOne(
                new LambdaQueryWrapper<RuleListRecord>()
                        .eq(RuleListRecord::getListId, listId)
                        .eq(RuleListRecord::getItemType, itemType)
                        .eq(RuleListRecord::getItemContent, itemContent)
                        .last("LIMIT 1"));
    }

    /**
     * 应用变更前对同库同类型同内容的目标加锁复核。
     *
     * @param listId 名单库主键
     * @param itemType 名单内容类型
     * @param itemContent 名单记录原始内容
     * @return 锁定的匹配记录，缺失时为空
     */
    protected RuleListRecord findRecordForUpdate(
            Long listId, String itemType, String itemContent) {
        return recordMapper.selectOne(
                new LambdaQueryWrapper<RuleListRecord>()
                        .eq(RuleListRecord::getListId, listId)
                        .eq(RuleListRecord::getItemType, itemType)
                        .eq(RuleListRecord::getItemContent, itemContent)
                        .last("LIMIT 1 FOR UPDATE"));
    }

    /**
     * 依据主键是否存在新增或更新正式记录，影响行数异常时中止批次。
     *
     * @param record 待处理的名单记录
     */
    protected void persistRecord(RuleListRecord record) {
        int affected = record.getId() == null
                ? recordMapper.insert(record)
                : recordMapper.updateById(record);
        if (affected != 1 || record.getId() == null) {
            throw new IllegalStateException(
                    "名单记录生效失败");
        }
    }

    /**
     * 写入本次生效记录的变更日志，失败时让事务回滚。
     *
     * @param log 带原始操作和操作者的名单日志
     */
    protected void persistLog(RuleListRecordLog log) {
        if (logMapper.insert(log) != 1) {
            throw new IllegalStateException(
                    "名单变更日志写入失败");
        }
    }

    /**
     * 暂存批次总数和内容摘要，确认数据库已分配主键。
     *
     * @param batch 名单变更批次主记录
     * @return 带批次主键的原记录
     */
    protected RuleListChangeBatch insertBatch(
            RuleListChangeBatch batch) {
        if (batchMapper.insert(batch) != 1 || batch.getId() == null) {
            throw new IllegalStateException("名单变更批次暂存失败");
        }
        return batch;
    }

    /**
     * 保存带行号和校验状态的批次明细，要求写入成功并生成主键。
     *
     * @param item 当前处理的变更明细
     * @return 带明细主键的记录
     */
    protected RuleListChangeItem insertItem(RuleListChangeItem item) {
        if (itemMapper.insert(item) != 1 || item.getId() == null) {
            throw new IllegalStateException("名单变更明细暂存失败");
        }
        return item;
    }

    /**
     * 持久化审批单关联或批次终态，要求恰好更新一条记录。
     *
     * @param batch 名单变更批次主记录
     */
    protected void updateBatch(RuleListChangeBatch batch) {
        if (batchMapper.updateById(batch) != 1) {
            throw new IllegalStateException("名单变更批次更新失败");
        }
    }

    /**
     * 把已校验批次交给治理服务建立审批草稿。
     *
     * @param request 已绑定名单和批次快照的申请
     * @param actor 记录本次变更的操作者
     * @return 新建的审批主记录
     */
    protected GovernanceApprovalRequest createApproval(
            GovernanceDraftRequest request, String actor) {
        return approvalService.createDraft(request, actor);
    }

    /**
     * 按审批阶段决定是否加锁读取指定记录。
     *
     * @param recordId 名单记录主键
     * @param forUpdate 是否在生效事务内锁定目标记录
     * @return 匹配主键的名单记录
     */
    private RuleListRecord loadRecord(Long recordId,
                                      boolean forUpdate) {
        return forUpdate ? loadRecordForUpdate(recordId)
                : loadRecord(recordId);
    }

    /**
     * 以相同的内容键查找目标，生效时将查询切换为加锁读取。
     *
     * @param listId 名单库主键
     * @param itemType 名单内容类型
     * @param itemContent 名单记录原始内容
     * @param forUpdate 是否在生效事务内锁定目标记录
     * @return 匹配的名单记录
     */
    private RuleListRecord findRecord(
            Long listId, String itemType, String itemContent,
            boolean forUpdate) {
        return forUpdate
                ? findRecordForUpdate(listId, itemType, itemContent)
                : findRecord(listId, itemType, itemContent);
    }

    /**
     * 检查所请求的暂存批次存在，缺失时在异常中给出批次主键。
     *
     * @param batch 名单变更批次主记录
     * @param batchId 暂存变更批次主键
     * @return 原始批次记录
     */
    private RuleListChangeBatch requireBatch(
            RuleListChangeBatch batch, Long batchId) {
        if (batch == null) {
            throw new IllegalArgumentException(
                    "名单变更批次不存在: " + batchId);
        }
        return batch;
    }

    /**
     * 对照主表统计和当前明细重新计算的结果。
     *
     * @param batch 名单变更批次主记录
     * @param counts 重新计算得到的分类数量
     * @return 总行数与各类变更数量是否一致
     */
    private boolean sameCounts(RuleListChangeBatch batch,
                               BatchCounts counts) {
        return Objects.equals(batch.getTotalCount(), counts.totalCount)
                && Objects.equals(batch.getAddCount(), counts.addCount)
                && Objects.equals(batch.getUpdateCount(),
                counts.updateCount)
                && Objects.equals(batch.getDeleteCount(),
                counts.deleteCount)
                && Objects.equals(batch.getDuplicateCount(),
                counts.duplicateCount)
                && Objects.equals(batch.getInvalidCount(),
                counts.invalidCount);
    }

    /**
     * 为审批流程构造指向批次或具体明细的阻断问题。
     *
     * @param code 校验问题编码
     * @param message 面向调用方的问题说明
     * @param batchId 暂存变更批次主键
     * @param path 出错字段或明细的位置
     * @return 携带名单批次身份的审批错误
     */
    private GovernanceIssue issue(String code, String message,
                                  Long batchId, String path) {
        return GovernanceIssue.error(code, message,
                GovernanceResourceTypes.LIST_RECORD_BATCH,
                batchId, path);
    }

    /**
     * 确认操作目标名单库存在且未被删除。
     *
     * @param listId 名单库主键
     * @return 可用于本次变更的名单库
     */
    private RuleListLibrary requireLibrary(Long listId) {
        RuleListLibrary library = listId == null
                ? null : loadLibrary(listId);
        if (library == null || Integer.valueOf(-1)
                .equals(library.getStatus())) {
            throw new IllegalArgumentException("名单库不存在");
        }
        return library;
    }

    /**
     * 记录暂存和生效审计前检查操作人不为空。
     *
     * @param actor 记录本次变更的操作者
     * @return 原始操作人标识
     */
    private String requireActor(String actor) {
        if (!hasText(actor)) throw new IllegalArgumentException("操作人不能为空");
        return actor;
    }

    /**
     * 将内容格式或目标校验失败的明细标为无效，并保存对应原因。
     *
     * @param item 当前处理的变更明细
     * @param message 面向调用方的问题说明
     */
    private void invalidate(RuleListChangeItem item, String message) {
        item.setValidationStatus(INVALID);
        item.setValidationMessage(message);
    }

    /**
     * 标记重复项并记录重复原因，后续统计与无效记录分开处理。
     *
     * @param item 当前处理的变更明细
     * @param message 面向调用方的问题说明
     */
    private void duplicate(RuleListChangeItem item, String message) {
        item.setValidationStatus(DUPLICATE);
        item.setValidationMessage(message);
    }

    /**
     * 将导入模板的操作别名转换为内部操作码，空值时拒绝处理。
     *
     * @param operation 名单变更动作
     * @return 规范化的操作标识
     */
    private String normalizeOperation(String operation) {
        String value = required(operation, "执行操作不能为空");
        String alias = ListRecordAliases.operation(value);
        return alias != null ? alias : value.toUpperCase(Locale.ROOT);
    }

    /**
     * 解析名单内容类型及其别名，拒绝未支持的类型。
     *
     * @param itemType 名单内容类型
     * @return 可写入记录的标准类型
     */
    private String normalizeItemType(String itemType) {
        String value = required(itemType, "内容类型不能为空");
        String alias = ListRecordAliases.itemType(value);
        String normalized = alias != null ? alias : value.toUpperCase(Locale.ROOT);
        if (!ITEM_TYPES.contains(normalized)) {
            throw new IllegalArgumentException("不支持的内容类型: " + value);
        }
        return normalized;
    }

    /**
     * 为审批预览遮蔽内容中段，短文本采用更严格的遮蔽。
     *
     * @param content 名单原始内容
     * @return 不暴露完整名单内容的显示文本
     */
    private String mask(String content) {
        if (content == null || content.isEmpty()) return "***";
        if (content.length() > 7) {
            return content.substring(0, 3) + "****"
                    + content.substring(content.length() - 4);
        }
        if (content.length() == 1) return "*";
        return content.substring(0, 1) + "***"
                + content.substring(content.length() - 1);
    }

    /**
     * 复制请求的名单记录再规范化，避免修改调用方对象。
     *
     * @param source 用于读取的来源记录
     * @return 可单独修改的记录副本
     */
    private RuleListRecord copyRecord(RuleListRecord source) {
        RuleListRecord target = new RuleListRecord();
        target.setId(source.getId());
        target.setListId(source.getListId());
        target.setItemType(source.getItemType());
        target.setItemContent(source.getItemContent());
        target.setEffectiveTime(source.getEffectiveTime());
        target.setExpireTime(source.getExpireTime());
        target.setReason(source.getReason());
        target.setRemark(source.getRemark());
        target.setLastOperation(source.getLastOperation());
        target.setStatus(source.getStatus());
        return target;
    }

    /**
     * 识别 Excel 日期值和文本日期，只有日期时取当天零点。
     *
     * @param cell 待解析的Excel单元格
     * @param formatter 按表格显示格式提取文本的格式化器
     * @param column 报错时标明的列名称
     * @return 解析后的生效或失效时间，空白单元格返回空值
     */
    private LocalDateTime cellDateTime(
            Cell cell, DataFormatter formatter, String column) {
        if (cell == null) return null;
        if (cell.getCellType() == CellType.NUMERIC
                && DateUtil.isCellDateFormatted(cell)) {
            return LocalDateTime.ofInstant(
                    cell.getDateCellValue().toInstant(),
                    ZoneId.systemDefault());
        }
        String text = trimToNull(formatter.formatCellValue(cell));
        if (text == null) return null;
        try {
            return LocalDateTime.parse(text, DATE_TIME_FORMAT);
        } catch (RuntimeException notDateTime) {
            try {
                return LocalDate.parse(text, DATE_FORMAT)
                        .atTime(LocalTime.MIN);
            } catch (RuntimeException invalid) {
                throw new IllegalArgumentException(
                        column + "格式应为 yyyy-MM-dd 或 yyyy-MM-dd HH:mm:ss", invalid);
            }
        }
    }

    /**
     * 依照表格显示格式读取指定列并去除首尾空白。
     *
     * @param row 当前Excel数据行
     * @param index 从零开始的列下标
     * @param formatter 按表格显示格式提取文本的格式化器
     * @return 单元格文本，空白时为空
     */
    private String cellText(Row row, int index,
                            DataFormatter formatter) {
        return trimToNull(formatter.formatCellValue(row.getCell(index)));
    }

    /**
     * 从导入记录 ID 列读取整数，格式错误时报告具体问题。
     *
     * @param cell 待解析的Excel单元格
     * @param formatter 按表格显示格式提取文本的格式化器
     * @return 目标记录主键，未填写时为空
     */
    private Long cellLong(Cell cell, DataFormatter formatter) {
        String value = cell == null ? null : trimToNull(formatter.formatCellValue(cell));
        if (value == null) return null;
        try {
            return Long.valueOf(value);
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("记录ID必须是整数");
        }
    }

    /**
     * 判断前七个业务列是否都没有内容，供解析工作簿时跳过空行。
     *
     * @param row 当前Excel数据行
     * @param formatter 按表格显示格式提取文本的格式化器
     * @return 该行是否可跳过
     */
    private boolean isBlankRow(Row row, DataFormatter formatter) {
        for (int index = 0; index < 7; index++) {
            if (hasText(formatter.formatCellValue(row.getCell(index)))) {
                return false;
            }
        }
        return true;
    }

    /**
     * 检查必填列去除空白后仍有内容，否则使用指定业务提示拒绝。
     *
     * @param value 原始字段内容
     * @param message 面向调用方的问题说明
     * @return 去除首尾空白的值
     */
    private String required(String value, String message) {
        String normalized = trimToNull(value);
        if (normalized == null) throw new IllegalArgumentException(message);
        return normalized;
    }

    /**
     * 统一可选列的空白输入，便于判断是否采用原记录字段。
     *
     * @param value 原始单元格文本
     * @return 裁去首尾空白的文本或空值
     */
    private String trimToNull(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * 选择操作和字段后备值前判断文本是否可用。
     *
     * @param value 待判断文本
     * @return 是否包含非空白内容
     */
    private boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    /**
     * 携带输入行及其解析状态，保证失败明细仍能定位原始位置。
     *
     * @param rowNumber 输入来源的原始行号
     * @param operation 名单变更动作
     * @param record 待处理的名单记录
     * @param error 解析失败原因，成功时为空
     */
    private record Candidate(Integer rowNumber, String operation,
                             RuleListRecord record, String error) {
    }

    /** 区分有效操作、重复和无效明细，供判断是否允许提交该批次。 */
    private static class BatchCounts {
        private int totalCount;
        private int addCount;
        private int updateCount;
        private int deleteCount;
        private int duplicateCount;
        private int invalidCount;

        /**
         * 汇总实际可生效的操作数量。
         *
         * @return 新增、修改、删除三项之和
         */
        private int validCount() {
            return addCount + updateCount + deleteCount;
        }
    }
}
