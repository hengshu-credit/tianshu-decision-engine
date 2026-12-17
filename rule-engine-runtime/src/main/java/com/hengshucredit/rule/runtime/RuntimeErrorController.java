package com.hengshucredit.rule.runtime;

import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.model.PlatformCode;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.web.servlet.error.ErrorController;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 容器错误转发入口，将路由失败等控制器之外的异常状态统一转换为平台 JSON 错误。
 */
@RestController
public class RuntimeErrorController implements ErrorController {
    /**
     * 接管容器转发的错误请求，状态缺失或误报成功时按系统错误处理。
     *
     * @param request 携带容器错误状态属性的请求
     * @return 使用平台标准码和对应 HTTP 状态的 JSON 错误响应
     */
    @RequestMapping("${server.error.path:/error}")
    public ResponseEntity<ApiResponse<Void>> error(HttpServletRequest request) {
        Object value = request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE);
        PlatformCode code = PlatformCode.fromHttpStatus(value instanceof Number status ? status.intValue() : 500);
        if (code == PlatformCode.SUCCESS) code = PlatformCode.SYSTEM_ERROR;
        return ResponseEntity.status(code.httpStatus()).contentType(org.springframework.http.MediaType.APPLICATION_JSON).body(ApiResponse.fail(code, null));
    }
}
