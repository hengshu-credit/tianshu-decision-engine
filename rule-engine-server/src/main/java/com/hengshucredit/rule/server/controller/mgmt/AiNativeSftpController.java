package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.server.ai.AiNativeMarket;
import com.hengshucredit.rule.server.sftp.AiNativeSftpWorkspace;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/** 官方 Harness iframe 的目录选择器桥接。令牌只在当前原生进程内存中有效。 */
@RestController
@RequestMapping("/api/ai/native-sftp")
@RequiredArgsConstructor
public class AiNativeSftpController {
    private final AiNativeMarket nativeMarket;
    private final AiNativeSftpWorkspace workspace;

    public record DirectoryRequest(String path) {}
    public record CreateRequest(String path, String name) {}
    public record WriteRequest(String path, byte[] bytes, String expected) {}
    public record ChangeRequest(String action, String path, String destination, String expected) {}

    @PostMapping("/list")
    public ApiResponse<AiNativeSftpWorkspace.Listing> list(
            @RequestHeader("X-Tianshu-Ai-Bridge-Token") String token,
            @RequestBody(required = false) DirectoryRequest request) {
        long userId = nativeMarket.bridgeUser(token);
        return ApiResponse.ok(workspace.list(userId, request == null ? "" : request.path()));
    }

    @PostMapping("/create")
    public ApiResponse<java.util.Map<String, String>> create(
            @RequestHeader("X-Tianshu-Ai-Bridge-Token") String token,
            @RequestBody CreateRequest request) {
        long userId = nativeMarket.bridgeUser(token);
        String path = workspace.create(userId, request == null ? "" : request.path(), request == null ? "" : request.name());
        return ApiResponse.ok(java.util.Map.of("path", path));
    }

    @PostMapping("/write")
    public ApiResponse<Void> write(
            @RequestHeader("X-Tianshu-Ai-Bridge-Token") String token,
            @RequestBody WriteRequest request) {
        long userId = nativeMarket.bridgeUser(token);
        workspace.write(userId, request.path(), request.bytes(), request.expected());
        return ApiResponse.ok(null);
    }

    @PostMapping("/change")
    public ApiResponse<Void> change(
            @RequestHeader("X-Tianshu-Ai-Bridge-Token") String token,
            @RequestBody ChangeRequest request) {
        long userId = nativeMarket.bridgeUser(token);
        workspace.change(userId, request.action(), request.path(), request.destination(), request.expected());
        return ApiResponse.ok(null);
    }

    @PostMapping("/bytes")
    public ApiResponse<AiNativeSftpWorkspace.BinaryContent> bytes(
            @RequestHeader("X-Tianshu-Ai-Bridge-Token") String token, @RequestBody DirectoryRequest request) {
        return ApiResponse.ok(workspace.bytes(nativeMarket.bridgeUser(token), request.path()));
    }

    @PostMapping("/read")
    public ApiResponse<AiNativeSftpWorkspace.FileContent> read(
            @RequestHeader("X-Tianshu-Ai-Bridge-Token") String token,
            @RequestBody DirectoryRequest request) {
        long userId = nativeMarket.bridgeUser(token);
        return ApiResponse.ok(workspace.read(userId, request == null ? "" : request.path()));
    }
}
