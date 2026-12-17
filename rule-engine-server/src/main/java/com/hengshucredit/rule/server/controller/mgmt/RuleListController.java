package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.model.ApiResponse;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.hengshucredit.rule.model.dto.RuleListChangeBatchResult;
import com.hengshucredit.rule.model.dto.RuleListRecordChangeRequest;
import com.hengshucredit.rule.model.entity.RuleListLibrary;
import com.hengshucredit.rule.model.entity.RuleListRecord;
import com.hengshucredit.rule.model.entity.RuleListRecordLog;
import com.hengshucredit.rule.server.security.RequirePermission;
import com.hengshucredit.rule.server.service.ConsoleOperatorResolver;
import com.hengshucredit.rule.server.service.RuleListChangeBatchService;
import com.hengshucredit.rule.server.service.RuleListService;
import org.apache.poi.ss.usermodel.Workbook;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import jakarta.annotation.Resource;
import java.io.ByteArrayOutputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;

/** 查询名单库、记录和变更历史。单条编辑与文件导入均先暂存批次，审批生效前不覆盖当前名单。 */
@RestController
@RequestMapping("/api/rule/list")
public class RuleListController {

    @Resource
    private RuleListService listService;

    @Resource
    private RuleListChangeBatchService changeBatchService;

    @Resource
    private ConsoleOperatorResolver operatorResolver;

    /**
     * 按范围、名单分类和项目筛选名单库。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @param projectId 所属项目主键
     * @param projectCode 项目编码筛选值
     * @param projectName 项目名称筛选值
     * @param scope 资源作用域，GLOBAL 为全局，PROJECT 为项目级
     * @param listType 黑、灰、白或其他业务分类
     * @param status 要筛选的状态
     * @param keyword 名单名称、编码或记录内容的检索词
     * @return 可见的名单库及记录统计页
     */
    @GetMapping("/library")
    public ApiResponse<IPage<RuleListLibrary>> listLibraries(
            @RequestParam(value = "pageNum", defaultValue = "1") int pageNum,
            @RequestParam(value = "pageSize", defaultValue = "10") int pageSize,
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false) String projectCode,
            @RequestParam(required = false) String projectName,
            @RequestParam(required = false) String scope,
            @RequestParam(required = false) String listType,
            @RequestParam(required = false) Integer status,
            @RequestParam(required = false) String keyword) {
        return ApiResponse.ok(listService.pageLibraries(pageNum, pageSize, projectId, projectCode, projectName,
                scope, listType, status, keyword));
    }

    /**
     * 查看一个名单库的基本属性。
     *
     * @param id 名单库主键
     * @return 名单库详情
     */
    @GetMapping("/library/{id:\\d+}")
    public ApiResponse<RuleListLibrary> getLibrary(@PathVariable Long id) {
        return ApiResponse.ok(listService.getById(id));
    }

    /**
     * 分页查看某库中的名单记录，可限定当前生效项。
     *
     * @param listId 目标名单库主键
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @param itemType 名单内容的匹配维度
     * @param status 要筛选的状态
     * @param keyword 名单名称、编码或记录内容的检索词
     * @param effectiveOnly 是否只查询在有效期内的可用记录
     * @return 匹配的名单记录页
     */
    @GetMapping("/{listId:\\d+}/record")
    public ApiResponse<IPage<RuleListRecord>> listRecords(
            @PathVariable Long listId,
            @RequestParam(value = "pageNum", defaultValue = "1") int pageNum,
            @RequestParam(value = "pageSize", defaultValue = "10") int pageSize,
            @RequestParam(required = false) String itemType,
            @RequestParam(required = false) Integer status,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) Boolean effectiveOnly) {
        return ApiResponse.ok(listService.pageRecords(listId, pageNum, pageSize, itemType, status, keyword, effectiveOnly));
    }

    /**
     * 将单次新增、修改或删除意图暂存为可审核批次。需 {@code approval:submit} 权限。
     *
     * @param listId 目标名单库主键
     * @param request 操作类型和目标名单记录
     * @return 校验计数、批次主键及是否允许送审
     */
    @PostMapping("/{listId:\\d+}/change-batch")
    @RequirePermission("approval:submit")
    public ApiResponse<RuleListChangeBatchResult> stageRecordChange(
            @PathVariable Long listId,
            @RequestBody RuleListRecordChangeRequest request) {
        try {
            return ApiResponse.ok(changeBatchService.stageSingle(listId, request, operatorResolver.resolve()));
        } catch (IllegalArgumentException e) {
            return ApiResponse.fail(e);
        }
    }

    /**
     * 查询名单变更历史，按操作与原始记录定位。
     *
     * @param listId 目标名单库主键
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @param recordId 原始名单记录主键
     * @param itemType 名单内容的匹配维度
     * @param itemContent 待查的名单内容
     * @param operation 新增、修改或删除等动作
     * @param keyword 名单名称、编码或记录内容的检索词
     * @param startTime 查询起始时刻
     * @param endTime 查询结束时刻
     * @return 带操作人与变更摘要的记录页
     */
    @GetMapping("/{listId:\\d+}/log")
    public ApiResponse<IPage<RuleListRecordLog>> listLogs(
            @PathVariable Long listId,
            @RequestParam(value = "pageNum", defaultValue = "1") int pageNum,
            @RequestParam(value = "pageSize", defaultValue = "10") int pageSize,
            @RequestParam(required = false) Long recordId,
            @RequestParam(required = false) String itemType,
            @RequestParam(required = false) String itemContent,
            @RequestParam(required = false) String operation,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime startTime,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime endTime) {
        return ApiResponse.ok(listService.pageLogs(listId, pageNum, pageSize, recordId, itemType, itemContent,
                operation, keyword, startTime, endTime));
    }

    /**
     * 下载填写名单记录所需的工作簿模板。
     *
     * @return Excel 导入模板附件
     * @throws Exception 生成名单工作簿失败
     */
    @GetMapping("/template")
    public ResponseEntity<byte[]> template() throws Exception {
        return workbookResponse(listService.createTemplateWorkbook(), "名单导入模板.xlsx");
    }

    /**
     * 以流式响应导出指定名单库的记录。需 {@code list:export} 权限。
     *
     * @param listId 目标名单库主键
     * @return 由服务在写响应时填充的名单工作簿
     */
    @GetMapping("/{listId:\\d+}/export")
    @RequirePermission("list:export")
    public ResponseEntity<StreamingResponseBody> export(@PathVariable Long listId) {
        RuleListLibrary library = listService.getById(listId);
        String prefix = library != null && library.getListCode() != null ? library.getListCode() : "list";
        String encoded = URLEncoder.encode(prefix + "-名单内容.xlsx", StandardCharsets.UTF_8).replace("+", "%20");
        StreamingResponseBody body = output -> listService.writeRecordsExport(listId, output);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + encoded)
                .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .body(body);
    }

    /**
     * 解析上传表格并暂存变更，供逐行核对后送审。需 {@code list:upload} 权限。
     *
     * @param listId 目标名单库主键
     * @param file 待解析的名单工作簿
     * @return 批次摘要、有效性统计和错误信息
     */
    @PostMapping("/{listId:\\d+}/import")
    @com.hengshucredit.rule.server.security.RequirePermission("list:upload")
    public ApiResponse<RuleListChangeBatchResult> importRecords(
            @PathVariable Long listId,
            @RequestPart("file") MultipartFile file) {
        try {
            return ApiResponse.ok(changeBatchService.stageImport(listId, file, operatorResolver.resolve()));
        } catch (Exception e) {
            return ApiResponse.fail(e);
        }
    }

    /**
     * 将工作簿写入内存并关闭资源，为浏览器设置下载文件名。
     *
     * @param workbook 待输出并关闭的工作簿
     * @param fileName 下载时显示的文件名
     * @return 包含工作簿字节的附件响应
     * @throws Exception 生成名单工作簿失败
     */
    private ResponseEntity<byte[]> workbookResponse(Workbook workbook, String fileName) throws Exception {
        try (Workbook wb = workbook; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            wb.write(out);
            String encoded = URLEncoder.encode(fileName, StandardCharsets.UTF_8.name()).replace("+", "%20");
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + encoded)
                    .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                    .body(out.toByteArray());
        }
    }
}
