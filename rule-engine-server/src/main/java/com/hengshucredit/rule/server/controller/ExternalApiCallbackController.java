package com.hengshucredit.rule.server.controller;

import com.hengshucredit.rule.server.service.ExternalApiCallbackStore;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.model.PlatformCode;

/** 接收供应商异步回调。调用标识来自提交阶段，鉴权和结果保存由回调存储服务处理。 */
@RestController
public class ExternalApiCallbackController {
    private final ExternalApiCallbackStore callbacks;

    /**
     * 为外数回调入口绑定校验和存储服务。
     *
     * @param callbacks 按调用标识验证请求并保存异步结果的服务
     */
    public ExternalApiCallbackController(ExternalApiCallbackStore callbacks) { this.callbacks = callbacks; }

    /**
     * 读取受限长度的回调报文，将原始字节和请求头交给回调服务验证。
     *
     * @param invocationId 原异步调用标识
     * @param headers 供应商提交的完整请求头
     * @param request 提供原始回调正文的请求
     * @return 受理成功返回 200，签名或身份失败返回 401，参数不合法返回 400
     * @throws IOException 读取回调请求失败
     */
    @PostMapping("/api/external-callback/{invocationId}")
    public ResponseEntity<ApiResponse<Void>> callback(@PathVariable String invocationId,
                                                       @RequestHeader HttpHeaders headers,
                                                       HttpServletRequest request) throws IOException {
        try {
            callbacks.accept(invocationId, headers, request.getInputStream().readNBytes(1048577));
            return ResponseEntity.ok(ApiResponse.ok(null));
        } catch (SecurityException e) {
            return ResponseEntity.status(401).body(ApiResponse.fail(PlatformCode.TOKEN_INVALID, e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.fail(PlatformCode.PARAMETER_INVALID, e.getMessage()));
        }
    }
}
