package com.hengshucredit.rule.server.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hengshucredit.rule.model.entity.RuleListLibrary;
import com.hengshucredit.rule.model.entity.RuleListRecord;
import com.hengshucredit.rule.model.entity.RuleListRecordLog;
import com.hengshucredit.rule.model.entity.RuleProject;
import com.hengshucredit.rule.core.util.MissingValueSemantics;
import com.hengshucredit.rule.server.mapper.RuleListLibraryMapper;
import com.hengshucredit.rule.server.mapper.RuleListRecordLogMapper;
import com.hengshucredit.rule.server.mapper.RuleListRecordMapper;
import com.hengshucredit.rule.server.mapper.RuleProjectMapper;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.CreationHelper;
import org.apache.poi.ss.usermodel.DataValidation;
import org.apache.poi.ss.usermodel.DataValidationConstraint;
import org.apache.poi.ss.usermodel.DataValidationHelper;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.util.CellRangeAddressList;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import jakarta.annotation.Resource;
import java.io.InputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.Comparator;
import java.util.stream.Collectors;

/** 维护名单库及其记录、审计历史和 Excel 交换格式。运行时匹配同时检查所属范围、启用状态及记录有效期。 */
@Service
public class RuleListService extends ServiceImpl<RuleListLibraryMapper, RuleListLibrary> {

    public static final String SCOPE_GLOBAL = "GLOBAL";
    public static final String SCOPE_PROJECT = "PROJECT";

    private static final String[] EXCEL_HEADERS = {
            "名单内容", "内容类型", "生效时间", "失效时间", "插入原因", "插入备注", "执行操作", "插入时间",
            "记录ID（修改/删除可选）"
    };
    private static final Map<String, String> ITEM_TYPE_LABELS = new LinkedHashMap<>();
    private static final String MATCH_IN_LIST = "IN_LIST";
    private static final String MATCH_NOT_IN_LIST = "NOT_IN_LIST";
    private static final String MATCH_CONTAINED_IN_LIST = "CONTAINED_IN_LIST";
    private static final String MATCH_NOT_CONTAINED_IN_LIST = "NOT_CONTAINED_IN_LIST";
    private static final DateTimeFormatter DATE_TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    static {
        ITEM_TYPE_LABELS.put("MOBILE", "手机号");
        ITEM_TYPE_LABELS.put("ID_CARD", "身份证");
        ITEM_TYPE_LABELS.put("ADDRESS", "地址");
        ITEM_TYPE_LABELS.put("IP", "IP");
        ITEM_TYPE_LABELS.put("DEVICE", "设备号");
        ITEM_TYPE_LABELS.put("NAME", "姓名");
        ITEM_TYPE_LABELS.put("GPS", "GPS");
        ITEM_TYPE_LABELS.put("EMAIL", "邮箱");
        ITEM_TYPE_LABELS.put("BANK_CARD", "银行卡");
        ITEM_TYPE_LABELS.put("OTHER", "其他");
    }

    @Resource
    private RuleListRecordMapper recordMapper;

    @Resource
    private RuleListRecordLogMapper logMapper;

    @Resource
    private RuleProjectMapper projectMapper;

    @Resource
    private ProjectFilterService projectFilterService;

    /**
     * 先按项目筛选解析可见库，再补充项目名称与当前有效记录数。
     *
     * @param pageNum 从1开始的页码
     * @param pageSize 每页记录数，最大100条
     * @param projectId 可选项目主键筛选
     * @param projectCode 用于检索的项目编码
     * @param projectName 用于检索的项目名称
     * @param scope 全局或项目范围
     * @param listType 名单库类别
     * @param status 待筛选的启用状态
     * @param keyword 可选的检索关键词
     * @return 按创建时间倒序排列的名单库分页结果
     */
    public IPage<RuleListLibrary> pageLibraries(int pageNum, int pageSize, Long projectId,
                                                String projectCode, String projectName, String scope,
                                                String listType, Integer status, String keyword) {
        ProjectFilterService.ProjectMatches projectMatches = projectFilterService.resolve(projectCode, projectName);
        if (projectMatches.isActive() && projectMatches.isEmpty()) {
            return new Page<>(pageNum, pageSize);
        }
        LambdaQueryWrapper<RuleListLibrary> wrapper = new LambdaQueryWrapper<>();
        wrapper.ne(RuleListLibrary::getStatus, -1);
        if (hasText(scope)) {
            wrapper.eq(RuleListLibrary::getScope, scope);
        }
        if (projectId != null && projectId > 0) {
            if (!hasText(scope)) {
                wrapper.and(w -> w.eq(RuleListLibrary::getScope, SCOPE_GLOBAL)
                        .or()
                        .eq(RuleListLibrary::getScope, SCOPE_PROJECT)
                        .eq(RuleListLibrary::getProjectId, projectId));
            } else if (SCOPE_PROJECT.equals(scope)) {
                wrapper.eq(RuleListLibrary::getProjectId, projectId);
            }
        }
        if (projectMatches.isActive()) {
            wrapper.eq(RuleListLibrary::getScope, SCOPE_PROJECT)
                    .in(RuleListLibrary::getProjectId, projectMatches.getProjectIds());
        }
        if (hasText(listType)) {
            wrapper.eq(RuleListLibrary::getListType, normalizeListType(listType));
        }
        if (status != null) {
            wrapper.eq(RuleListLibrary::getStatus, status);
        }
        if (hasText(keyword)) {
            wrapper.and(w -> w.like(RuleListLibrary::getListCode, keyword)
                    .or()
                    .like(RuleListLibrary::getListName, keyword));
        }
        wrapper.orderByDesc(RuleListLibrary::getCreateTime);
        IPage<RuleListLibrary> page = page(new Page<>(pageNum, pageSize), wrapper);
        fillLibraryExtras(page.getRecords());
        return page;
    }

    /**
     * 在指定名单库内按内容、状态及有效性筛选。
     *
     * @param listId 名单库主键
     * @param pageNum 从1开始的页码
     * @param pageSize 每页记录数，最大100条
     * @param itemType 名单内容类型
     * @param status 待筛选的启用状态
     * @param keyword 可选的检索关键词
     * @param effectiveOnly 是否只取当前有效的记录
     * @return 满足筛选条件的名单记录页
     */
    public IPage<RuleListRecord> pageRecords(Long listId, int pageNum, int pageSize, String itemType,
                                             Integer status, String keyword, Boolean effectiveOnly) {
        LambdaQueryWrapper<RuleListRecord> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(RuleListRecord::getListId, listId);
        if (hasText(itemType) && !"ANY".equalsIgnoreCase(itemType)) {
            wrapper.eq(RuleListRecord::getItemType, normalizeItemType(itemType));
        }
        if (status != null) {
            wrapper.eq(RuleListRecord::getStatus, status);
        }
        if (hasText(keyword)) {
            wrapper.and(w -> w.like(RuleListRecord::getItemContent, keyword)
                    .or()
                    .like(RuleListRecord::getReason, keyword)
                    .or()
                    .like(RuleListRecord::getRemark, keyword));
        }
        if (Boolean.TRUE.equals(effectiveOnly)) {
            appendEffectiveCondition(wrapper, LocalDateTime.now());
        }
        wrapper.orderByDesc(RuleListRecord::getCreateTime);
        return recordMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
    }

    /**
     * 按记录身份及内容查阅名单变更，不附加操作与时间限制。
     *
     * @param listId 名单库主键
     * @param pageNum 从1开始的页码
     * @param pageSize 每页记录数，最大100条
     * @param recordId 名单记录主键
     * @param itemType 名单内容类型
     * @param itemContent 名单记录原始内容
     * @return 名单日志的分页结果
     */
    public IPage<RuleListRecordLog> pageLogs(Long listId, int pageNum, int pageSize, Long recordId,
                                             String itemType, String itemContent) {
        return pageLogs(listId, pageNum, pageSize, recordId, itemType, itemContent, null, null, null, null);
    }

    /**
     * 按操作、关键词及时间范围筛选变更日志，并结合前一条记录补充变化说明。
     *
     * @param listId 名单库主键
     * @param pageNum 从1开始的页码
     * @param pageSize 每页记录数，最大100条
     * @param recordId 名单记录主键
     * @param itemType 名单内容类型
     * @param itemContent 名单记录原始内容
     * @param operation 名单变更动作
     * @param keyword 可选的检索关键词
     * @param startTime 起始时间，含边界
     * @param endTime 结束时间，含边界
     * @return 带逐项变更说明的日志页
     */
    public IPage<RuleListRecordLog> pageLogs(Long listId, int pageNum, int pageSize, Long recordId,
                                             String itemType, String itemContent, String operation,
                                             String keyword, LocalDateTime startTime, LocalDateTime endTime) {
        if (startTime != null && endTime != null && startTime.isAfter(endTime)) {
            throw new IllegalArgumentException("开始时间不能晚于结束时间");
        }
        LambdaQueryWrapper<RuleListRecordLog> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(RuleListRecordLog::getListId, listId);
        if (recordId != null) {
            wrapper.eq(RuleListRecordLog::getRecordId, recordId);
        }
        if (hasText(itemType) && !"ANY".equalsIgnoreCase(itemType)) {
            wrapper.eq(RuleListRecordLog::getItemType, normalizeItemType(itemType));
        }
        if (hasText(itemContent)) {
            wrapper.eq(RuleListRecordLog::getItemContent, itemContent);
        }
        if (hasText(operation)) {
            wrapper.eq(RuleListRecordLog::getOperation, normalizeOperation(operation));
        }
        if (hasText(keyword)) {
            wrapper.and(w -> w.like(RuleListRecordLog::getItemContent, keyword)
                    .or().like(RuleListRecordLog::getReason, keyword)
                    .or().like(RuleListRecordLog::getRemark, keyword));
        }
        wrapper.ge(startTime != null, RuleListRecordLog::getCreateTime, startTime);
        wrapper.le(endTime != null, RuleListRecordLog::getCreateTime, endTime);
        wrapper.orderByDesc(RuleListRecordLog::getCreateTime);
        IPage<RuleListRecordLog> page = logMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
        fillLogChangeContent(page.getRecords());
        return page;
    }

    /**
     * 检查编码、作用范围及默认状态后新建名单库。
     *
     * @param library 目标名单库
     * @return 持久化后的名单库
     */
    @Transactional
    public RuleListLibrary saveLibrary(RuleListLibrary library) {
        normalizeLibrary(library);
        save(library);
        return library;
    }

    /**
     * 复用新建时的规范检查，按主键更新已有名单库。
     *
     * @param library 目标名单库
     */
    @Transactional
    public void updateLibrary(RuleListLibrary library) {
        normalizeLibrary(library);
        updateById(library);
    }

    /**
     * 指定所属名单库，按记录携带的动作新增或更新同内容项。
     *
     * @param listId 名单库主键
     * @param record 待处理的名单记录
     * @return 最终写入的名单记录
     */
    @Transactional
    public RuleListRecord saveRecord(Long listId, RuleListRecord record) {
        record.setListId(listId);
        return upsertRecord(record, normalizeOperation(record.getLastOperation()), null);
    }

    /**
     * 核验记录属于目标库，排除同类型同内容冲突后更新并写审计。
     *
     * @param listId 名单库主键
     * @param record 待处理的名单记录
     * @return 变更后的记录
     */
    @Transactional
    public RuleListRecord updateRecord(Long listId, RuleListRecord record) {
        if (record == null || record.getId() == null) {
            throw new IllegalArgumentException("名单记录ID不能为空");
        }
        RuleListRecord existing = recordMapper.selectById(record.getId());
        if (existing == null || !listId.equals(existing.getListId())) {
            throw new IllegalArgumentException("名单记录不存在");
        }
        record.setListId(listId);
        normalizeRecord(record);
        RuleListRecord duplicate = recordMapper.selectOne(new LambdaQueryWrapper<RuleListRecord>()
                .eq(RuleListRecord::getListId, record.getListId())
                .eq(RuleListRecord::getItemType, record.getItemType())
                .eq(RuleListRecord::getItemContent, record.getItemContent())
                .ne(RuleListRecord::getId, record.getId())
                .last("LIMIT 1"));
        if (duplicate != null) {
            throw new IllegalArgumentException("名单内容已存在");
        }
        existing.setItemType(record.getItemType());
        existing.setItemContent(record.getItemContent());
        existing.setEffectiveTime(record.getEffectiveTime());
        existing.setExpireTime(record.getExpireTime());
        existing.setReason(record.getReason());
        existing.setRemark(record.getRemark());
        existing.setStatus(record.getStatus() == null ? existing.getStatus() : record.getStatus());
        existing.setLastOperation("UPDATE");
        recordMapper.updateById(existing);
        writeLog(existing, "UPDATE", null);
        return existing;
    }

    /**
     * 核对归属后停用名单记录，保留带删除动作的变更日志。
     *
     * @param listId 名单库主键
     * @param recordId 名单记录主键
     */
    @Transactional
    public void deleteRecord(Long listId, Long recordId) {
        RuleListRecord existing = recordMapper.selectById(recordId);
        if (existing == null || !listId.equals(existing.getListId())) {
            throw new IllegalArgumentException("名单记录不存在");
        }
        existing.setStatus(0);
        existing.setLastOperation("DELETE");
        recordMapper.updateById(existing);
        writeLog(existing, "DELETE", null);
    }

    /**
     * 以当前时间按精确包含关系检查输入是否命中。
     *
     * @param listId 名单库主键
     * @param content 参与名单匹配的实际字段值
     * @param itemTypes 允许匹配的内容类型列表
     * @return 是否存在有效的同值记录
     */
    public boolean hit(Long listId, Object content, List<String> itemTypes) {
        return match(listId, content, itemTypes, MATCH_IN_LIST);
    }

    /**
     * 使用当前时刻和给定模式匹配名单。
     *
     * @param listId 名单库主键
     * @param content 参与名单匹配的实际字段值
     * @param itemTypes 允许匹配的内容类型列表
     * @param matchMode 精确或包含匹配及其反向模式
     * @return 应用正向或反向条件后的判断
     */
    public boolean match(Long listId, Object content, List<String> itemTypes, String matchMode) {
        return matchAt(listId, content, itemTypes, matchMode, LocalDateTime.now());
    }

    /**
     * 在指定时刻检查有效记录，缺少输入或名单未启用时直接返回假，授权通过后才按模式计算。
     *
     * @param listId 名单库主键
     * @param content 参与名单匹配的实际字段值
     * @param itemTypes 允许匹配的内容类型列表
     * @param matchMode 精确或包含匹配及其反向模式
     * @param matchTime 判定名单有效性的业务时刻，空时取当前时间
     * @return 精确或包含匹配并按要求取反的结果
     */
    public boolean matchAt(Long listId, Object content, List<String> itemTypes, String matchMode, LocalDateTime matchTime) {
        String itemContent = content == null ? null : String.valueOf(content);
        if (MissingValueSemantics.isMissing(content) || listId == null) {
            return false;
        }
        RuleListLibrary library = getById(listId);
        if (library == null || library.getStatus() == null || library.getStatus() != 1) {
            return false;
        }
        requireMatchScope(library, VariableResolveOptions.currentProjectAuthContext());
        String normalizedMatchMode = normalizeMatchMode(matchMode);
        LambdaQueryWrapper<RuleListRecord> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(RuleListRecord::getListId, listId)
                .eq(RuleListRecord::getStatus, 1);
        if (MATCH_CONTAINED_IN_LIST.equals(normalizedMatchMode) || MATCH_NOT_CONTAINED_IN_LIST.equals(normalizedMatchMode)) {
            wrapper.like(RuleListRecord::getItemContent, itemContent);
        } else {
            wrapper.eq(RuleListRecord::getItemContent, itemContent);
        }
        List<String> normalizedTypes = normalizeItemTypes(itemTypes);
        if (!normalizedTypes.isEmpty()) {
            wrapper.in(RuleListRecord::getItemType, normalizedTypes);
        }
        appendEffectiveCondition(wrapper, matchTime == null ? LocalDateTime.now() : matchTime);
        boolean matched = recordMapper.selectCount(wrapper) > 0;
        return MATCH_NOT_IN_LIST.equals(normalizedMatchMode) || MATCH_NOT_CONTAINED_IN_LIST.equals(normalizedMatchMode)
                ? !matched
                : matched;
    }

    /**
     * 在同一有效时刻批量计算字段与名单组合，避免逐个查询，整批共用匹配模式。
     *
     * @param listIds 待核对的名单库主键集合
     * @param values 参与本次匹配的字段值
     * @param itemTypes 允许匹配的内容类型列表
     * @param matchMode 精确或包含匹配及其反向模式
     * @param matchTime 判定名单有效性的业务时刻，空时取当前时间
     * @return 以名单库主键、空字符和内容拼接为键的判断结果
     */
    public Map<String, Boolean> matchCells(List<Long> listIds, List<Object> values,
                                           List<String> itemTypes, String matchMode,
                                           LocalDateTime matchTime) {
        return matchCells(listIds, values, itemTypes, matchMode, matchTime, Map.of());
    }

    /** 名单库配置按业务版本选取，名单明细按同一库主键与本次匹配时间查询。 */
    public Map<String, Boolean> matchCells(List<Long> listIds, List<Object> values, List<String> itemTypes,
            String matchMode, LocalDateTime matchTime, Map<Long, RuleListLibrary> versions) {
        List<Long> ids = listIds == null ? List.of() : listIds.stream()
                .filter(Objects::nonNull).distinct().toList();
        List<Object> inputs = values == null ? List.of() : values;
        String normalizedMode = normalizeMatchMode(matchMode);
        Map<String, Boolean> result = new LinkedHashMap<>();
        if (ids.isEmpty() || inputs.isEmpty()) return result;
        if (recordMapper == null || baseMapper == null) {
            for (Long id : ids) {
                for (Object value : inputs) {
                    if (MissingValueSemantics.isMissing(value)) continue;
                    result.put(cellKey(id, value), matchAt(id, value, itemTypes, normalizedMode, matchTime));
                }
            }
            return result;
        }

        List<RuleListLibrary> libraries = listByIds(ids);
        var caller = VariableResolveOptions.currentProjectAuthContext();
        Set<Long> activeIds = new HashSet<>();
        for (RuleListLibrary library : libraries) {
            if (library != null && Integer.valueOf(1).equals(library.getStatus())) {
                requireMatchScope(library, caller);
                var selected = versions.getOrDefault(library.getId(), library);
                requireMatchScope(selected, caller);
                if (Integer.valueOf(1).equals(selected.getStatus())) activeIds.add(selected.getId());
            }
        }
        if (activeIds.isEmpty()) return result;

        List<String> normalizedTypes = normalizeItemTypes(itemTypes);
        LambdaQueryWrapper<RuleListRecord> wrapper = new LambdaQueryWrapper<RuleListRecord>()
                .eq(RuleListRecord::getStatus, 1)
                .in(RuleListRecord::getListId, activeIds);
        if (!normalizedTypes.isEmpty()) wrapper.in(RuleListRecord::getItemType, normalizedTypes);
        appendEffectiveCondition(wrapper, matchTime == null ? LocalDateTime.now() : matchTime);
        List<Map.Entry<Long, String>> cells = new ArrayList<>();
        for (Long id : activeIds) {
            for (Object value : inputs) {
                if (MissingValueSemantics.isMissing(value)) continue;
                cells.add(Map.entry(id, String.valueOf(value)));
            }
        }
        if (cells.isEmpty()) return result;
        wrapper.and(group -> {
            boolean first = true;
            for (Map.Entry<Long, String> cell : cells) {
                if (!first) group.or();
                first = false;
                if (MATCH_CONTAINED_IN_LIST.equals(normalizedMode)
                        || MATCH_NOT_CONTAINED_IN_LIST.equals(normalizedMode)) {
                    group.and(pair -> pair.eq(RuleListRecord::getListId, cell.getKey())
                            .like(RuleListRecord::getItemContent, cell.getValue()));
                } else {
                    group.and(pair -> pair.eq(RuleListRecord::getListId, cell.getKey())
                            .eq(RuleListRecord::getItemContent, cell.getValue()));
                }
            }
        });
        List<RuleListRecord> matchedRecords = recordMapper.selectList(wrapper);
        boolean negative = MATCH_NOT_IN_LIST.equals(normalizedMode)
                || MATCH_NOT_CONTAINED_IN_LIST.equals(normalizedMode);
        for (Map.Entry<Long, String> cell : cells) {
            boolean hit = matchedRecords.stream().anyMatch(record ->
                    Objects.equals(record.getListId(), cell.getKey())
                            && (MATCH_CONTAINED_IN_LIST.equals(normalizedMode)
                            || MATCH_NOT_CONTAINED_IN_LIST.equals(normalizedMode)
                            ? record.getItemContent() != null && record.getItemContent().contains(cell.getValue())
                            : Objects.equals(record.getItemContent(), cell.getValue())));
            result.put(cellKey(cell.getKey(), cell.getValue()), negative ? !hit : hit);
        }
        return result;
    }

    /**
     * 为批量匹配一次读取所有目标名单库的状态与归属。
     *
     * @param ids 去重后的名单库主键集合
     * @return 找到的名单库记录
     */
    private List<RuleListLibrary> listByIds(List<Long> ids) {
        return list(new LambdaQueryWrapper<RuleListLibrary>().in(RuleListLibrary::getId, ids));
    }

    /**
     * 为单个名单与输入值构造批量结果索引，使用空字符分隔两部分。
     *
     * @param listId 名单库主键
     * @param value 当前输入值
     * @return 同一批次可稳定查找的匹配键
     */
    private String cellKey(Long listId, Object value) {
        return String.valueOf(listId) + '\u0000' + String.valueOf(value);
    }

    /**
     * 机构访问命中前检查名单库是否属于本次凭据允许的范围。
     *
     * @param library 目标名单库
     * @param caller 当前请求的项目或机构鉴权上下文
     */
    private static void requireMatchScope(RuleListLibrary library, com.hengshucredit.rule.server.auth.ProjectAuthContext caller) {
        if (caller != null && caller.isInstitutionAccess() && !caller.allowsDependency(library.getScope(), library.getProjectId()))
            throw new IllegalArgumentException("名单库超出本次执行范围");
    }

    /**
     * 生成含表头、示例行和内容类型下拉选项的导入模板。
     *
     * @return 由下载调用方负责关闭的工作簿
     */
    public Workbook createTemplateWorkbook() {
        Workbook workbook = new XSSFWorkbook();
        Sheet sheet = workbook.createSheet("名单内容");
        writeHeader(workbook, sheet);
        addItemTypeValidation(sheet);
        Row sample = sheet.createRow(1);
        sample.createCell(0).setCellValue("13800138000");
        sample.createCell(1).setCellValue("手机号");
        sample.createCell(2).setCellValue("2026-01-01 00:00:00");
        sample.createCell(3).setCellValue("2026-12-31 23:59:59");
        sample.createCell(4).setCellValue("测试样例");
        sample.createCell(5).setCellValue("导入时可删除样例行");
        sample.createCell(6).setCellValue("ADD");
        sample.createCell(7).setCellValue("");
        autosize(sheet);
        return workbook;
    }

    /**
     * 分页读取持久化记录并以 SXSSF 有限行窗口写入，避免整份名单和响应同时驻留内存，导出不改变审批状态。
     *
     * @param listId 名单库主键
     * @param output 接收Excel内容的响应输出流
     * @throws IOException 读写名单表格失败
     */
    public void writeRecordsExport(Long listId, OutputStream output) throws IOException {
        if (listId == null) throw new IllegalArgumentException("名单ID不能为空");
        final int batchSize = 2000;
        SXSSFWorkbook workbook = new SXSSFWorkbook(100);
        workbook.setCompressTempFiles(true);
        try {
            Sheet sheet = workbook.createSheet("名单内容");
            writeHeader(workbook, sheet);
            addItemTypeValidation(sheet);
            setExportWidths(sheet);
            CellStyle dateStyle = dateCellStyle(workbook);
            int pageNumber = 1;
            int rowIndex = 1;
            while (true) {
                IPage<RuleListRecord> page = recordMapper.selectPage(
                        new Page<>(pageNumber, batchSize, false),
                        new LambdaQueryWrapper<RuleListRecord>()
                                .eq(RuleListRecord::getListId, listId)
                                .orderByDesc(RuleListRecord::getCreateTime)
                                .orderByDesc(RuleListRecord::getId));
                for (RuleListRecord record : page.getRecords()) {
                    Row row = sheet.createRow(rowIndex++);
                    row.createCell(0).setCellValue(nullToEmpty(record.getItemContent()));
                    row.createCell(1).setCellValue(itemTypeLabel(record.getItemType()));
                    writeDateCell(row.createCell(2), record.getEffectiveTime(), dateStyle);
                    writeDateCell(row.createCell(3), record.getExpireTime(), dateStyle);
                    row.createCell(4).setCellValue(nullToEmpty(record.getReason()));
                    row.createCell(5).setCellValue(nullToEmpty(record.getRemark()));
                    row.createCell(6).setCellValue(nullToEmpty(record.getLastOperation()));
                    writeDateCell(row.createCell(7), record.getCreateTime(), dateStyle);
                    row.createCell(8).setCellValue(record.getId() == null ? "" : String.valueOf(record.getId()));
                }
                if (page.getRecords().size() < batchSize) break;
                pageNumber++;
            }
            workbook.write(output);
            output.flush();
        } finally {
            workbook.dispose();
            workbook.close();
        }
    }

    /**
     * 为流式导出的各列指定固定宽度，避免回读已刷出的工作簿行。
     *
     * @param sheet 名单工作表
     */
    private void setExportWidths(Sheet sheet) {
        int[] widths = {28, 14, 22, 22, 24, 28, 12, 22};
        for (int index = 0; index < widths.length; index++) {
            sheet.setColumnWidth(index, widths[index] * 256);
        }
    }

    /**
     * 按模板逐行解析并保存记录，收集不合规行的原始位置与原因。
     *
     * @param listId 名单库主键
     * @param file 导入的Excel文件
     * @return 成功数、错误数及逐行错误
     * @throws Exception 读写名单表格失败
     */
    @Transactional
    public Map<String, Object> importRecords(Long listId, MultipartFile file) throws Exception {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("请上传 Excel 文件");
        }
        int success = 0;
        List<String> errors = new ArrayList<>();
        DataFormatter formatter = new DataFormatter(Locale.CHINA);
        try (InputStream in = file.getInputStream(); Workbook workbook = new XSSFWorkbook(in)) {
            Sheet sheet = workbook.getSheetAt(0);
            int lastRow = sheet.getLastRowNum();
            for (int i = 1; i <= lastRow; i++) {
                Row row = sheet.getRow(i);
                if (row == null || isBlankRow(row, formatter)) {
                    continue;
                }
                try {
                    RuleListRecord record = new RuleListRecord();
                    record.setListId(listId);
                    record.setItemContent(cellText(row, 0, formatter));
                    record.setItemType(cellText(row, 1, formatter));
                    record.setEffectiveTime(cellDateTime(row.getCell(2), formatter));
                    record.setExpireTime(cellDateTime(row.getCell(3), formatter));
                    record.setReason(cellText(row, 4, formatter));
                    record.setRemark(cellText(row, 5, formatter));
                    String operation = cellText(row, 6, formatter);
                    record.setId(cellLong(row.getCell(8), formatter));
                    upsertRecord(record, normalizeOperation(operation), null);
                    success++;
                } catch (Exception e) {
                    errors.add("第 " + (i + 1) + " 行：" + e.getMessage());
                }
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("successCount", success);
        result.put("errorCount", errors.size());
        result.put("errors", errors);
        return result;
    }

    /**
     * 按名单库、内容类型和内容定位目标，写入有效期及启停状态后记录操作。
     *
     * @param record 待处理的名单记录
     * @param operation 名单变更动作
     * @param operator 本次操作人标识
     * @return 新增或更新后的名单记录
     */
    private RuleListRecord upsertRecord(RuleListRecord record, String operation, String operator) {
        normalizeRecord(record);
        if (!"ADD".equals(operation) && !"UPDATE".equals(operation) && !"DELETE".equals(operation)) {
            operation = "ADD";
        }
        RuleListRecord existing = recordMapper.selectOne(new LambdaQueryWrapper<RuleListRecord>()
                .eq(RuleListRecord::getListId, record.getListId())
                .eq(RuleListRecord::getItemType, record.getItemType())
                .eq(RuleListRecord::getItemContent, record.getItemContent()));
        RuleListRecord target = existing != null ? existing : record;
        if (existing != null) {
            target.setEffectiveTime(record.getEffectiveTime());
            target.setExpireTime(record.getExpireTime());
            target.setReason(record.getReason());
            target.setRemark(record.getRemark());
        }
        target.setLastOperation(operation);
        target.setStatus("DELETE".equals(operation) ? 0 : 1);
        if (existing == null) {
            target.setId(null);
            recordMapper.insert(target);
        } else {
            recordMapper.updateById(target);
        }
        writeLog(target, operation, operator);
        return target;
    }

    /**
     * 为本次写入保存记录属性、操作类型和操作者快照。
     *
     * @param record 待处理的名单记录
     * @param operation 名单变更动作
     * @param operator 本次操作人标识
     */
    private void writeLog(RuleListRecord record, String operation, String operator) {
        RuleListRecordLog log = new RuleListRecordLog();
        log.setListId(record.getListId());
        log.setRecordId(record.getId());
        log.setItemType(record.getItemType());
        log.setItemContent(record.getItemContent());
        log.setEffectiveTime(record.getEffectiveTime());
        log.setExpireTime(record.getExpireTime());
        log.setReason(record.getReason());
        log.setRemark(record.getRemark());
        log.setOperation(operation);
        log.setOperator(operator);
        logMapper.insert(log);
    }

    /**
     * 按记录关联相邻日志，填充当前页的字段变动说明。
     *
     * @param logs 需要填入字段变更明细的日志行
     */
    private void fillLogChangeContent(List<RuleListRecordLog> logs) {
        if (logs == null || logs.isEmpty()) {
            return;
        }
        Set<Long> recordIds = logs.stream().map(RuleListRecordLog::getRecordId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
        if (recordIds.isEmpty()) {
            for (RuleListRecordLog log : logs) log.setChangeContent(buildLogChangeContent(log, null));
            return;
        }
        Long listId = logs.get(0).getListId();
        Long maxId = logs.stream().map(RuleListRecordLog::getId)
                .filter(Objects::nonNull).max(Long::compareTo).orElse(0L);
        List<RuleListRecordLog> history = logMapper.selectList(new LambdaQueryWrapper<RuleListRecordLog>()
                .eq(RuleListRecordLog::getListId, listId)
                .in(RuleListRecordLog::getRecordId, recordIds)
                .lt(RuleListRecordLog::getId, maxId)
                .orderByAsc(RuleListRecordLog::getId));
        if (history == null) {
            for (RuleListRecordLog log : logs) {
                RuleListRecordLog previous = logMapper.selectOne(new LambdaQueryWrapper<RuleListRecordLog>()
                        .eq(RuleListRecordLog::getListId, log.getListId())
                        .eq(RuleListRecordLog::getRecordId, log.getRecordId())
                        .lt(RuleListRecordLog::getId, log.getId())
                        .orderByDesc(RuleListRecordLog::getId)
                        .last("LIMIT 1"));
                log.setChangeContent(buildLogChangeContent(log, previous));
            }
            return;
        }
        Map<Long, List<RuleListRecordLog>> historyByRecord = history.stream()
                .collect(Collectors.groupingBy(RuleListRecordLog::getRecordId));
        List<RuleListRecordLog> ordered = logs.stream()
                .sorted(Comparator.comparing(RuleListRecordLog::getId,
                        Comparator.nullsFirst(Long::compareTo))).toList();
        Map<Long, Integer> offsets = new HashMap<>();
        Map<Long, RuleListRecordLog> latest = new HashMap<>();
        for (RuleListRecordLog log : ordered) {
            List<RuleListRecordLog> prior = historyByRecord.getOrDefault(log.getRecordId(), List.of());
            int offset = offsets.getOrDefault(log.getRecordId(), 0);
            while (log.getId() != null && offset < prior.size() && prior.get(offset).getId() < log.getId()) {
                latest.put(log.getRecordId(), prior.get(offset++));
            }
            offsets.put(log.getRecordId(), offset);
            log.setChangeContent(buildLogChangeContent(log, latest.get(log.getRecordId())));
        }
    }

    /**
     * 新增和删除保留记录快照，修改时与前一条日志按字段比较。
     *
     * @param current 待展示的日志
     * @param previous 同一记录的较早日志，可为空
     * @return 可展示的逐项变化文本
     */
    private String buildLogChangeContent(RuleListRecordLog current, RuleListRecordLog previous) {
        if (current == null) {
            return "";
        }
        String operation = current.getOperation();
        if ("ADD".equals(operation)) {
            return "新增：" + snapshotText(current);
        }
        if ("DELETE".equals(operation)) {
            return "删除：" + snapshotText(current);
        }
        if (previous == null) {
            return snapshotText(current);
        }
        List<String> changes = new ArrayList<>();
        appendChange(changes, "内容类型", itemTypeLabel(previous.getItemType()), itemTypeLabel(current.getItemType()));
        appendChange(changes, "名单内容", previous.getItemContent(), current.getItemContent());
        appendChange(changes, "有效期", effectivePeriod(previous), effectivePeriod(current));
        appendChange(changes, "原因", previous.getReason(), current.getReason());
        appendChange(changes, "备注", previous.getRemark(), current.getRemark());
        return changes.isEmpty() ? "无字段变化" : "修改：" + String.join("；", changes);
    }

    /**
     * 为新增或删除操作串联内容类型、名单值、有效期、原因和备注。
     *
     * @param log 名单记录变更日志
     * @return 单条记录快照文本
     */
    private String snapshotText(RuleListRecordLog log) {
        return "内容类型=" + itemTypeLabel(log.getItemType())
                + "；名单内容=" + nullToDisplay(log.getItemContent())
                + "；有效期=" + effectivePeriod(log)
                + "；原因=" + nullToDisplay(log.getReason())
                + "；备注=" + nullToDisplay(log.getRemark());
    }

    /**
     * 仅在值发生变化时追加该属性的修改说明。
     *
     * @param changes 累计变化的列表
     * @param label 字段展示名称
     * @param before 原值
     * @param after 新值
     */
    private void appendChange(List<String> changes, String label, Object before, Object after) {
        if (!Objects.equals(before, after)) {
            changes.add(label + "：" + nullToDisplay(before) + " -> " + nullToDisplay(after));
        }
    }

    /**
     * 将生效与失效时刻格式化为可直接展示的有效区间。
     *
     * @param log 名单记录变更日志
     * @return 包含即时和长期语义的区间文本
     */
    private String effectivePeriod(RuleListRecordLog log) {
        if (log == null) {
            return "立即 至 长期";
        }
        return formatEffectiveStart(log.getEffectiveTime()) + " 至 " + formatEffectiveEnd(log.getExpireTime());
    }

    /**
     * 显示记录开始生效的本地时间。
     *
     * @param value 生效时间
     * @return 格式化时间，缺失时显示立即
     */
    private String formatEffectiveStart(LocalDateTime value) {
        return value == null ? "立即" : DATE_TIME_FORMAT.format(value);
    }

    /**
     * 显示记录停止生效的本地时间。
     *
     * @param value 失效时间
     * @return 格式化时间，缺失时显示长期
     */
    private String formatEffectiveEnd(LocalDateTime value) {
        return value == null ? "长期" : DATE_TIME_FORMAT.format(value);
    }

    /**
     * 避免审计比较时将缺失字段显示为程序中的空引用标记。
     *
     * @param value 变更前后的字段值
     * @return 原字段文本或中文空值提示
     */
    private String nullToDisplay(Object value) {
        return value == null || String.valueOf(value).trim().isEmpty() ? "空" : String.valueOf(value);
    }

    /**
     * 为列表批量回填项目名称和当前有效记录数量。
     *
     * @param libraries 当前页需要补充显示属性的名单库
     */
    private void fillLibraryExtras(List<RuleListLibrary> libraries) {
        if (libraries == null || libraries.isEmpty()) {
            return;
        }
        List<Long> projectIds = libraries.stream()
                .filter(v -> v.getProjectId() != null && v.getProjectId() > 0)
                .map(RuleListLibrary::getProjectId)
                .distinct()
                .collect(Collectors.toList());
        Map<Long, String> projectNames = new HashMap<>();
        if (!projectIds.isEmpty()) {
            projectNames = projectMapper.selectByIds(projectIds).stream()
                    .collect(Collectors.toMap(RuleProject::getId, RuleProject::getProjectName, (a, b) -> a));
        }
        for (RuleListLibrary library : libraries) {
            if (library.getProjectId() != null && library.getProjectId() > 0) {
                library.setProjectName(projectNames.get(library.getProjectId()));
            }
        }
        Map<Long, Long> counts = new HashMap<>();
        List<Long> listIds = libraries.stream().map(RuleListLibrary::getId)
                .filter(Objects::nonNull).toList();
        if (!listIds.isEmpty()) {
            LocalDateTime now = LocalDateTime.now();
            QueryWrapper<RuleListRecord> countWrapper = new QueryWrapper<>();
            countWrapper.select("list_id", "COUNT(*) AS record_count")
                    .in("list_id", listIds)
                    .eq("status", 1)
                    .and(w -> w.isNull("effective_time").or().le("effective_time", now))
                    .and(w -> w.isNull("expire_time").or().ge("expire_time", now))
                    .groupBy("list_id");
            for (Map<String, Object> row : recordMapper.selectMaps(countWrapper)) {
                Object id = row.get("list_id");
                Object count = row.get("record_count");
                if (id != null && count instanceof Number number) counts.put(Long.valueOf(String.valueOf(id)), number.longValue());
            }
        }
        for (RuleListLibrary library : libraries) {
            library.setRecordCount(counts.getOrDefault(library.getId(), 0L));
        }
    }

    /**
     * 将起止时间开放或覆盖指定时刻的条件加入查询。
     *
     * @param wrapper 名单记录查询条件构造器
     * @param now 需要验证有效性的时刻
     */
    private void appendEffectiveCondition(LambdaQueryWrapper<RuleListRecord> wrapper, LocalDateTime now) {
        wrapper.and(w -> w.isNull(RuleListRecord::getEffectiveTime).or().le(RuleListRecord::getEffectiveTime, now));
        wrapper.and(w -> w.isNull(RuleListRecord::getExpireTime).or().ge(RuleListRecord::getExpireTime, now));
    }

    /**
     * 检查编码与名称，统一名单类别、项目归属和初始启用状态。
     *
     * @param library 目标名单库
     */
    private void normalizeLibrary(RuleListLibrary library) {
        if (library == null) {
            throw new IllegalArgumentException("名单库不能为空");
        }
        library.setListCode(required(library.getListCode(), "名单库编码不能为空"));
        library.setListName(required(library.getListName(), "名单库名称不能为空"));
        library.setListType(normalizeListType(library.getListType()));
        if (!hasText(library.getScope())) {
            library.setScope(SCOPE_PROJECT);
        }
        if (SCOPE_GLOBAL.equals(library.getScope())) {
            library.setProjectId(0L);
        }
        if (library.getProjectId() == null) {
            library.setProjectId(0L);
        }
        if (library.getStatus() == null) {
            library.setStatus(1);
        }
    }

    /**
     * 检查名单库主键和内容是否齐备，并校验实际内容类型。
     *
     * @param record 待处理的名单记录
     */
    private void normalizeRecord(RuleListRecord record) {
        if (record == null) {
            throw new IllegalArgumentException("名单记录不能为空");
        }
        if (record.getListId() == null) {
            throw new IllegalArgumentException("名单库ID不能为空");
        }
        if (record.getItemContent() == null || record.getItemContent().isEmpty()) {
            throw new IllegalArgumentException("名单内容不能为空");
        }
        record.setItemType(normalizeItemType(record.getItemType()));
    }

    /**
     * 去重有效内容类型并处理不限类型的选项。
     *
     * @param itemTypes 允许匹配的内容类型列表
     * @return 用于数据库过滤的内容类型列表
     */
    private List<String> normalizeItemTypes(List<String> itemTypes) {
        List<String> result = new ArrayList<>();
        if (itemTypes == null) {
            return result;
        }
        for (String itemType : itemTypes) {
            String normalized = normalizeItemTypeOrNull(itemType);
            if (normalized != null && !"ANY".equals(normalized) && !result.contains(normalized)) {
                result.add(normalized);
            }
        }
        return result;
    }

    /**
     * 规范名单库类别，空值时采用黑名单。
     *
     * @param type 表单提交的名单类别
     * @return 大写的名单库类别标识
     */
    private String normalizeListType(String type) {
        String value = trimToNull(type);
        return value == null ? "BLACK" : value.toUpperCase();
    }

    /**
     * 写入时要求具体的内容类型，禁止使用查询专用的任意类型。
     *
     * @param type 原始类型文本
     * @return 合法的内容类型编码
     */
    private String normalizeItemType(String type) {
        String normalized = normalizeItemTypeOrNull(type);
        if (normalized == null || "ANY".equals(normalized)) {
            throw new IllegalArgumentException("内容类型不能为空");
        }
        return normalized;
    }

    /**
     * 兼容类型标签和历史编码，允许匹配筛选使用任意选项。
     *
     * @param type 显示标签或类型码
     * @return 识别出的类型编码，不支持时为空
     */
    private String normalizeItemTypeOrNull(String type) {
        String value = trimToNull(type);
        if (value == null) {
            return null;
        }
        String upper = value.toUpperCase();
        if (ITEM_TYPE_LABELS.containsKey(upper)) {
            return upper;
        }
        String alias = "任意".equals(value) ? "ANY" : ListRecordAliases.itemType(value);
        if (alias != null) return alias;
        return ITEM_TYPE_LABELS.containsKey(upper) ? upper : null;
    }

    /**
     * 将历史模式别名统一为精确或包含及其反向判断，未知值拒绝执行。
     *
     * @param matchMode 精确或包含匹配及其反向模式
     * @return 运行时使用的标准模式
     */
    private String normalizeMatchMode(String matchMode) {
        String value = trimToNull(matchMode);
        if (value == null) {
            return MATCH_IN_LIST;
        }
        String upper = value.toUpperCase();
        if (MATCH_IN_LIST.equals(upper) || "HIT".equals(upper) || "EXACT".equals(upper) || "IN".equals(upper)) {
            return MATCH_IN_LIST;
        }
        if ("MISS".equals(upper) || "NOT_IN".equals(upper)) {
            return MATCH_NOT_IN_LIST;
        }
        if ("CONTAINS".equals(upper) || "CONTAINED".equals(upper)) {
            return MATCH_CONTAINED_IN_LIST;
        }
        if ("NOT_CONTAINS".equals(upper) || "NOT_CONTAINED".equals(upper)) {
            return MATCH_NOT_CONTAINED_IN_LIST;
        }
        if (MATCH_NOT_IN_LIST.equals(upper) || MATCH_CONTAINED_IN_LIST.equals(upper) || MATCH_NOT_CONTAINED_IN_LIST.equals(upper)) {
            return upper;
        }
        throw new IllegalArgumentException("不支持的名单匹配模式: " + matchMode);
    }

    /**
     * 在日志与 Excel 中展示内容类型说明。
     *
     * @param itemType 名单内容类型
     * @return 类型标签，无有效类型时为空串
     */
    private String itemTypeLabel(String itemType) {
        String normalized = normalizeItemTypeOrNull(itemType);
        return normalized == null ? "" : ITEM_TYPE_LABELS.getOrDefault(normalized, normalized);
    }

    /**
     * 处理表格中的操作别名，未填写时默认新增。
     *
     * @param operation 名单变更动作
     * @return 统一的名单操作码
     */
    private String normalizeOperation(String operation) {
        String value = trimToNull(operation);
        if (value == null) {
            return "ADD";
        }
        String alias = ListRecordAliases.operation(value);
        return alias != null ? alias : value.toUpperCase();
    }

    /**
     * 为导入模板和导出工作簿设置一致的标题列与加粗样式。
     *
     * @param workbook 待生成的名单工作簿
     * @param sheet 名单工作表
     */
    private void writeHeader(Workbook workbook, Sheet sheet) {
        Row row = sheet.createRow(0);
        CellStyle style = workbook.createCellStyle();
        Font font = workbook.createFont();
        font.setBold(true);
        style.setFont(font);
        for (int i = 0; i < EXCEL_HEADERS.length; i++) {
            Cell cell = row.createCell(i);
            cell.setCellValue(EXCEL_HEADERS[i]);
            cell.setCellStyle(style);
        }
    }

    /**
     * 给内容类型列添加可选名称列表和输入错误提示。
     *
     * @param sheet 名单工作表
     */
    private void addItemTypeValidation(Sheet sheet) {
        DataValidationHelper helper = sheet.getDataValidationHelper();
        String[] labels = ITEM_TYPE_LABELS.values().toArray(new String[0]);
        DataValidationConstraint constraint = helper.createExplicitListConstraint(labels);
        CellRangeAddressList range = new CellRangeAddressList(1, 1000, 1, 1);
        DataValidation validation = helper.createValidation(constraint, range);
        validation.setShowErrorBox(true);
        validation.createErrorBox("内容类型错误", "请从下拉列表中选择内容类型");
        sheet.addValidationData(validation);
    }

    /**
     * 为时间列创建可复用的日期格式，精确到秒。
     *
     * @param workbook 待生成的名单工作簿
     * @return 归属当前工作簿的单元格样式
     */
    private CellStyle dateCellStyle(Workbook workbook) {
        CellStyle style = workbook.createCellStyle();
        CreationHelper helper = workbook.getCreationHelper();
        style.setDataFormat(helper.createDataFormat().getFormat("yyyy-mm-dd hh:mm:ss"));
        return style;
    }

    /**
     * 将本地时刻按系统时区写入表格，未设置时写空单元格。
     *
     * @param cell 待解析的Excel单元格
     * @param value 生效或失效时间
     * @param style 当前工作簿的日期样式
     */
    private void writeDateCell(Cell cell, LocalDateTime value, CellStyle style) {
        if (value == null) {
            cell.setCellValue("");
            return;
        }
        cell.setCellValue(java.util.Date.from(value.atZone(ZoneId.systemDefault()).toInstant()));
        cell.setCellStyle(style);
    }

    /**
     * 读取 Excel 原生日期或日期文本，只有日期时使用零点。
     *
     * @param cell 待解析的Excel单元格
     * @param formatter 按表格显示格式提取文本的格式化器
     * @return 对应的本地时间，未填写时为空
     */
    private LocalDateTime cellDateTime(Cell cell, DataFormatter formatter) {
        if (cell == null) {
            return null;
        }
        if (cell.getCellType() == CellType.NUMERIC && DateUtil.isCellDateFormatted(cell)) {
            return LocalDateTime.ofInstant(cell.getDateCellValue().toInstant(), ZoneId.systemDefault());
        }
        String text = trimToNull(formatter.formatCellValue(cell));
        if (text == null) {
            return null;
        }
        try {
            return LocalDateTime.parse(text, DATE_TIME_FORMAT);
        } catch (Exception ignored) {
            return LocalDate.parse(text, DATE_FORMAT).atTime(LocalTime.MIN);
        }
    }

    /**
     * 按显示格式读取指定列并去除空白。
     *
     * @param row 当前Excel数据行
     * @param index 从零开始的列下标
     * @param formatter 按表格显示格式提取文本的格式化器
     * @return 规范化的单元格文本
     */
    private String cellText(Row row, int index, DataFormatter formatter) {
        return trimToNull(formatter.formatCellValue(row.getCell(index)));
    }

    /**
     * 校验记录 ID 单元格可解析为长整数。
     *
     * @param cell 待解析的Excel单元格
     * @param formatter 按表格显示格式提取文本的格式化器
     * @return 记录主键，空白时为空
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
     * 检查模板定义的所有列是否均未填写。
     *
     * @param row 当前Excel数据行
     * @param formatter 按表格显示格式提取文本的格式化器
     * @return 是否可在导入时跳过该行
     */
    private boolean isBlankRow(Row row, DataFormatter formatter) {
        for (int i = 0; i < EXCEL_HEADERS.length; i++) {
            if (hasText(formatter.formatCellValue(row.getCell(i)))) {
                return false;
            }
        }
        return true;
    }

    /**
     * 模板生成后按实际内容调整列宽并限制最大宽度。
     *
     * @param sheet 名单工作表
     */
    private void autosize(Sheet sheet) {
        for (int i = 0; i < EXCEL_HEADERS.length; i++) {
            sheet.autoSizeColumn(i);
            sheet.setColumnWidth(i, Math.min(sheet.getColumnWidth(i) + 1024, 10000));
        }
    }

    /**
     * 规范必填名称或编码，缺失时使用指定提示。
     *
     * @param value 待校验内容
     * @param message 面向调用方的问题说明
     * @return 去除首尾空白后的有效文本
     */
    private String required(String value, String message) {
        String trimmed = trimToNull(value);
        if (trimmed == null) {
            throw new IllegalArgumentException(message);
        }
        return trimmed;
    }

    /**
     * 输出表格前将缺失属性转为空白单元格。
     *
     * @param value 导出字段原值
     * @return 属性文本或空串
     */
    private String nullToEmpty(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /**
     * 追加筛选条件前判断文本是否有效。
     *
     * @param value 候选筛选文本
     * @return 去除首尾空白后是否有内容
     */
    private boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    /**
     * 为可选名单字段统一空白语义。
     *
     * @param value 原始文本
     * @return 去除首尾空白后的文本或空值
     */
    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
