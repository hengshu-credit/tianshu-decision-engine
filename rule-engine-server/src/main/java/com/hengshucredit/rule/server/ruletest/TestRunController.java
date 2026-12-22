package com.hengshucredit.rule.server.ruletest;

import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.model.dto.RuleTestSchema;
import com.hengshucredit.rule.model.entity.RuleExperiment;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.security.RequirePermission;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.Map;

/** 规则测试工作区专用入口。所有可执行请求均由服务端复核模式、资源权限及一次性授权。 */
@RestController
@RequestMapping("/api/rule/test-runs")
@RequirePermission("rule:view")
@RequiredArgsConstructor
public class TestRunController {
    private final TestRunService runs;
    private final TestRunAccess access;
    private final TestRunDataService data;

    public record Execute(TestRunRequest request, String approvalId, boolean confirmed,
                          String expectationJson, String expectedResponseJson, Long scenarioId) {}
    public record Review(String action, String comment) {}
    public record Resume(@com.fasterxml.jackson.annotation.JsonAlias("trace_id") String traceId,
                         Integer attemptNo, boolean confirmed) {}
    public record History(TestRunRequest request, int limit, String startTime, String endTime) {}
    public record RowChange(String action, Map<String,Object> input) {}

    public record ExperimentPreview(RuleExperiment experiment, String modelDigest, Map<String,Object> params) {}

    @PostMapping("/experiment-preview/schema")
    public ApiResponse<RuleTestSchema> previewSchema(@RequestBody RuleExperiment experiment) {
        return ApiResponse.ok(runs.previewSchema(experiment));
    }

    @PostMapping("/experiment-preview/execute")
    public ApiResponse<Map<String,Object>> preview(@RequestBody ExperimentPreview command) {
        return ApiResponse.ok(runs.previewExperiment(command));
    }

    @PostMapping("/schema")
    public ApiResponse<RuleTestSchema> schema(@RequestBody TestRunRequest request) {
        return ApiResponse.ok(data.schema(access.resolve(request)));
    }

    @PostMapping("/history")
    public ApiResponse<Map<String,Object>> history(@RequestBody History filter) {
        var request = access.resolve(filter.request());
        if (!request.offline()) throw new IllegalArgumentException("历史订单只允许用于离线测试");
        return ApiResponse.ok(Map.of("rows",data.history(request, filter.limit(),
                time(filter.startTime()),time(filter.endTime()))));
    }

    private LocalDateTime time(String value) {
        if (value == null || value.isBlank()) return null;
        try { return LocalDateTime.parse(value.replace(' ','T')); }
        catch (java.time.format.DateTimeParseException invalid) { throw new IllegalArgumentException("请选择有效的历史时间"); }
    }

    @PostMapping("/template")
    public ResponseEntity<byte[]> template(@RequestBody TestRunRequest input) {
        TestRunRequest request = access.resolve(input);
        RuleTestSchema schema = data.schema(request);
        if (request.rows() != null && !request.rows().isEmpty()) data.validate(request,schema);
        return xlsx(data.workbook(request,java.util.List.of(),schema),"template");
    }

    @PostMapping(value="/parse", consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<Map<String,Object>> parse(@RequestParam String request,
            @RequestParam MultipartFile file) throws IOException {
        var target = access.resolve(TestRunCodec.read(request, TestRunRequest.class));
        if (file.isEmpty() || file.getSize() > 10L * 1024 * 1024) throw new IllegalArgumentException("请上传不超过 10 MiB 的 Excel 文件");
        byte[] content = file.getBytes();
        return ApiResponse.ok(Map.of("rows",data.parse(target,content),"fileDigest",Sha256Digests.bytes(content)));
    }

    @PostMapping("/submit")
    public ApiResponse<Map<String,Object>> submit(@RequestBody TestRunRequest request,
            @RequestParam(defaultValue="false") boolean confirmed) {
        return ApiResponse.ok(runs.submit(request,confirmed));
    }

    @PostMapping("/execute")
    public ApiResponse<Map<String,Object>> execute(@RequestBody Execute command) {
        return ApiResponse.ok(runs.execute(command));
    }

    @GetMapping("/list")
    public ApiResponse<Map<String,Object>> list(@RequestParam(defaultValue="false") boolean review,
            @RequestParam(defaultValue="1") int pageNum, @RequestParam(defaultValue="20") int pageSize,
            @RequestParam(required=false) Long projectId, @RequestParam(required=false) String traceId) {
        return ApiResponse.ok(runs.list(review,pageNum,pageSize,projectId,traceId));
    }

    /** 恢复只接受原单身份与本次确认，不接受新的执行参数或文件。 */
    @PostMapping("/{id}/resume")
    public ApiResponse<Map<String,Object>> resume(@PathVariable String id, @RequestBody Resume command) {
        return ApiResponse.ok(runs.resume(id,command));
    }

    @GetMapping("/{id}")
    public ApiResponse<Map<String,Object>> detail(@PathVariable String id) {
        return ApiResponse.ok(runs.detail(id));
    }

    @GetMapping("/{id}/rows/{rowNo}/trace")
    public ApiResponse<Map<String,Object>> trace(@PathVariable String id, @PathVariable int rowNo) {
        return ApiResponse.ok(runs.trace(id,rowNo));
    }

    @PostMapping("/{id}/rows/{rowNo}")
    public ApiResponse<Map<String,Object>> changeRow(@PathVariable String id, @PathVariable int rowNo,
                                                     @RequestBody RowChange change) {
        return ApiResponse.ok(runs.changeRow(id,rowNo,change));
    }

    @PostMapping("/{id}/review")
    public ApiResponse<Map<String,Object>> review(@PathVariable String id,@RequestBody Review command) {
        return ApiResponse.ok(runs.review(id,command));
    }

    @PostMapping("/{id}/cancel")
    public ApiResponse<Map<String,Object>> cancel(@PathVariable String id) {
        return ApiResponse.ok(runs.cancel(id));
    }

    @GetMapping("/{id}/download")
    public ResponseEntity<byte[]> download(@PathVariable String id) {
        return xlsx(runs.download(id),"result");
    }

    private ResponseEntity<byte[]> xlsx(byte[] bytes,String name) {
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename("rule-test-" + name + ".xlsx").build().toString())
                .header(HttpHeaders.CACHE_CONTROL,"no-store")
                .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .body(bytes);
    }
}
