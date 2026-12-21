package com.hengshucredit.rule.server.common;

import com.hengshucredit.rule.core.trace.ServiceTrace;
import com.hengshucredit.rule.model.ApiResponse;

import lombok.extern.slf4j.Slf4j;
import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.model.PlatformErrors;
import com.hengshucredit.rule.model.PlatformException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.LinkedHashMap;
import java.util.Map;
import com.hengshucredit.rule.server.governance.GovernanceApprovalService;

/** 将控制器异常映射为平台统一 JSON 响应，保留治理诊断与字段校验问题，按错误类别设置 HTTP 状态。 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    /**
     * 在控制台权限检查拒绝访问时返回禁止操作提示。
     *
     * @param e 访问守卫抛出的权限异常
     * @return HTTP 403 及权限错误
     */
    @ExceptionHandler(com.hengshucredit.rule.server.security.ConsoleAccessDeniedException.class)
    public ResponseEntity<ApiResponse<Void>> handleConsoleAccessDenied(
            com.hengshucredit.rule.server.security.ConsoleAccessDeniedException e) {
        return ResponseEntity.status(403).contentType(org.springframework.http.MediaType.APPLICATION_JSON).body(ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.PERMISSION_DENIED, e.getMessage()));
    }

    /**
     * 处理 Spring 未找到请求资源的错误。
     *
     * @param ignored 资源查找异常，响应不回显内部路径
     * @return HTTP 404 和通用资源不存在提示
     */
    @ExceptionHandler({NoResourceFoundException.class, org.springframework.web.servlet.NoHandlerFoundException.class})
    public ResponseEntity<ApiResponse<Void>> handleNoResourceFound(
            Exception ignored) {
        return ResponseEntity.status(404).contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .body(ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.RESOURCE_NOT_FOUND, "资源不存在"));
    }

    /**
     * 将规则治理异常中的业务码和问题列表附到响应，区分治理冲突与预检失败。
     *
     * @param e 规则生命周期或保存校验异常
     * @return 保留指定 HTTP 状态和完整 issues 的失败响应
     */
    @ExceptionHandler(RuleGovernanceException.class)
    public ResponseEntity<ApiResponse<Map<String, Object>>> handleRuleGovernance(
            RuleGovernanceException e) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("errorCode", e.getCode());
        data.put("issues", e.getIssues());
        PlatformCode code = e.getHttpStatus() == 409 ? PlatformCode.GOVERNANCE_CONFLICT
                : e.getHttpStatus() == 422 ? PlatformCode.PREFLIGHT_FAILED
                : PlatformCode.fromHttpStatus(e.getHttpStatus());
        ApiResponse<Map<String, Object>> body = ApiResponse.fail(code, e.getMessage());
        body.setData(data);
        return ResponseEntity.status(e.getHttpStatus()).contentType(org.springframework.http.MediaType.APPLICATION_JSON).body(body);
    }

    /**
     * 记录未完成事务的并发写入冲突并提示刷新状态。
     *
     * @param error 锁争用或并发写入异常
     * @return 提醒重新读取资源的冲突响应
     */
    @ExceptionHandler(org.springframework.dao.PessimisticLockingFailureException.class)
    public ResponseEntity<ApiResponse<Void>> handleConcurrentWrite(org.springframework.dao.PessimisticLockingFailureException error) {
        log.warn("并发写入冲突，事务未完成", error);
        return json(ApiResponse.fail(PlatformCode.RESOURCE_CONFLICT, "其他操作正在更新相关数据，请刷新状态后重试"));
    }

    /**
     * 兜底处理未单独映射的异常，框架错误按 HTTP 状态分类，其他异常按类型归类。
     *
     * @param e 当前请求未被专用处理器接管的异常
     * @return 平台错误码及诊断信息
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleException(Exception e) {
        if (e instanceof org.springframework.web.ErrorResponse response) {
            return json(ApiResponse.fail(PlatformCode.fromHttpStatus(response.getStatusCode().value()), e.getMessage()));
        }
        ServiceTrace.error(e);
        log.error("Unhandled exception", e);
        return json(ApiResponse.fail(PlatformErrors.classify(e), PlatformErrors.detail(e)));
    }

    /**
     * 将治理状态冲突包装为可由页面识别的独立业务错误。
     *
     * @param e 治理状态异常
     * @return 包含 errorCode 的治理冲突响应
     */
    @ExceptionHandler(
            GovernanceApprovalService.GovernanceStateException.class)
    public ResponseEntity<ApiResponse<Map<String, Object>>> handleGovernanceState(
            GovernanceApprovalService.GovernanceStateException e) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("errorCode", e.getCode());
        ApiResponse<Map<String, Object>> result =
                ApiResponse.fail(PlatformCode.GOVERNANCE_CONFLICT, e.getMessage());
        result.setData(data);
        return json(result);
    }

    /**
     * 将调用参数不符合约束的异常转换为参数校验失败。
     *
     * @param e 业务参数检查异常
     * @return 附具体原因的参数错误
     */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiResponse<Void>> handleIllegalArgument(IllegalArgumentException e) {
        return json(ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.PARAMETER_INVALID, e.getMessage()));
    }

    /**
     * 保留跨模块传播的平台错误分类和独立详情。
     *
     * @param e 携带平台状态的异常
     * @return 按异常内部状态生成的 HTTP 响应
     */
    @ExceptionHandler(PlatformException.class)
    public ResponseEntity<ApiResponse<Void>> handlePlatform(PlatformException e) {
        return json(ApiResponse.fail(e.platformStatus(), e.getDetail()));
    }

    /**
     * 捕获请求正文无法正常解析的情况。
     *
     * @param e 请求绑定或消息读取异常
     * @return 请求格式无效响应
     */
    @ExceptionHandler({org.springframework.http.converter.HttpMessageNotReadableException.class,
            org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class})
    public ResponseEntity<ApiResponse<Void>> handleRequest(Exception e) {
        return json(ApiResponse.fail(PlatformCode.MALFORMED_REQUEST, e.getMessage()));
    }

    /**
     * 标识请求缺少必要字段或参数。
     *
     * @param e 记录缺失参数位置的异常
     * @return 必填字段缺失的统一响应
     */
    @ExceptionHandler({org.springframework.web.bind.MissingServletRequestParameterException.class,
            org.springframework.web.bind.MissingRequestHeaderException.class,
            org.springframework.web.multipart.support.MissingServletRequestPartException.class})
    public ResponseEntity<ApiResponse<Void>> handleMissingField(Exception e) {
        return json(ApiResponse.fail(PlatformCode.REQUIRED_FIELD_MISSING, e.getMessage()));
    }

    /**
     * 统一转换请求绑定和校验阶段的参数错误。
     *
     * @param e 参数类型或校验约束异常
     * @return 平台参数无效响应
     */
    @ExceptionHandler(org.springframework.web.bind.MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Void>> handleValidation(Exception e) {
        return json(ApiResponse.fail(PlatformCode.PARAMETER_INVALID, e.getMessage()));
    }

    /**
     * 处理资源路径存在但调用方法不受支持的情况。
     *
     * @param e 请求方法不受支持的异常
     * @return HTTP 405 方法错误
     */
    @ExceptionHandler(org.springframework.web.HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiResponse<Void>> handleMethod(Exception e) {
        return json(ApiResponse.fail(PlatformCode.METHOD_NOT_ALLOWED, e.getMessage()));
    }

    /**
     * 将不受支持的请求媒体类型映射到协议错误。
     *
     * @param e 请求体类型异常
     * @return HTTP 415 及媒体类型提示
     */
    @ExceptionHandler(org.springframework.web.HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ApiResponse<Void>> handleMediaType(Exception e) {
        return json(ApiResponse.fail(PlatformCode.MEDIA_TYPE_UNSUPPORTED, e.getMessage()));
    }

    /**
     * 对超限上传返回固定提示，避免暴露底层上传异常内容。
     *
     * @param e 上传大小限制异常，正文不使用原异常消息
     * @return HTTP 413 及请求过大状态
     */
    @ExceptionHandler(org.springframework.web.multipart.MaxUploadSizeExceededException.class)
    public ResponseEntity<ApiResponse<Void>> handleUpload(Exception e) {
        return json(ApiResponse.fail(PlatformCode.REQUEST_TOO_LARGE, null));
    }

    /**
     * 为字段校验失败保留逐项错误，供调用方定位问题字段。
     *
     * @param e 输入字段违反约束的异常
     * @return 含违规清单的参数错误响应
     */
    @ExceptionHandler(com.hengshucredit.rule.server.service.FieldValidationException.class)
    public ResponseEntity<?> handleFieldValidation(com.hengshucredit.rule.server.service.FieldValidationException e) {
        ApiResponse<Object> body = ApiResponse.fail(PlatformCode.PARAMETER_INVALID, e.getMessage());
        body.setData(e.getViolations());
        return json(body);
    }
    /**
     * 从统一响应的内部平台状态确定 HTTP 状态，并显式选择 JSON 内容类型。
     *
     * @param <T> 业务或诊断数据的类型
     * @param body 已完成分类的平台响应
     * @return 供 Spring 直接写出的响应实体
     */
    private <T> ResponseEntity<ApiResponse<T>> json(ApiResponse<T> body) {
        return ResponseEntity.status(body.status().httpStatus()).contentType(org.springframework.http.MediaType.APPLICATION_JSON).body(body);
    }
}
