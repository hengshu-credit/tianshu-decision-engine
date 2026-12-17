package com.hengshucredit.rule.server.common;

import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.model.PlatformCode;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.web.servlet.error.ErrorController;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 接管 Servlet 容器错误转发，确保框架外层错误同样使用平台 JSON 契约。 */
@RestController
public class PlatformErrorController implements ErrorController {
    /**
     * 从容器属性恢复错误状态，缺失或意外映射为成功时按系统异常处理。
     *
     * @param request 携带原始容器错误状态的转发请求
     * @return 不包含内部错误页面内容的平台失败响应
     */
    @RequestMapping("${server.error.path:/error}")
    public org.springframework.http.ResponseEntity<ApiResponse<Void>> error(HttpServletRequest request) {
        Object value = request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE);
        PlatformCode code = PlatformCode.fromHttpStatus(value instanceof Number status ? status.intValue() : 500);
        if (code == PlatformCode.SUCCESS) code = PlatformCode.SYSTEM_ERROR;
        return org.springframework.http.ResponseEntity.status(code.httpStatus())
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON).body(ApiResponse.fail(code, null));
    }
}
