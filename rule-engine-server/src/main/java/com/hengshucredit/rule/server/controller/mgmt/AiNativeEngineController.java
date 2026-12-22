package com.hengshucredit.rule.server.controller.mgmt;

import com.fasterxml.jackson.databind.JsonNode;
import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.server.ai.AiEngineMcp;
import com.hengshucredit.rule.server.ai.AiNativeMarket;
import com.hengshucredit.rule.server.ai.AiNativeActions;
import org.springframework.web.context.request.async.DeferredResult;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** 官方 Harness 查询天枢内容和准备配置变更的同进程桥接。 */
@RestController
@RequestMapping("/api/ai/native-engine")
@RequiredArgsConstructor
public class AiNativeEngineController {
    private final AiNativeMarket nativeMarket;
    private final AiEngineMcp engine;
    private final AiNativeActions actions;

    public record ToolRequest(String tool, JsonNode arguments) {}

    @PostMapping("/catalog")
    public ApiResponse<List<Map<String, Object>>> catalog(
            @RequestHeader("X-Tianshu-Ai-Bridge-Token") String token) {
        return ApiResponse.ok(engine.bridgeCatalog(nativeMarket.bridgeUser(token)));
    }

    /** 非纯读取工具先用同一份 MCP 目录预检，再交给已登录的控制台执行。 */
    @PostMapping("/execute")
    public DeferredResult<ApiResponse<JsonNode>> execute(
            @RequestHeader("X-Tianshu-Ai-Bridge-Token") String token,
            @RequestBody ToolRequest request) {
        long user = nativeMarket.bridgeUser(token);
        JsonNode preflight = engine.bridge(request.tool(), request.arguments(), user);
        if (preflight.hasNonNull("blocked")) throw new IllegalArgumentException(preflight.get("blocked").asText());
        if (!preflight.path("operation").asText().equals(request.tool()) || preflight.path("executed").asBoolean(true))
            throw new IllegalArgumentException("工具不支持控制台执行");
        return actions.dispatch(user, request.tool(), preflight.path("mode").asText(), preflight.path("arguments"));
    }

    @PostMapping("/query")
    public ApiResponse<JsonNode> query(
            @RequestHeader("X-Tianshu-Ai-Bridge-Token") String token,
            @RequestBody ToolRequest request) {
        if (request == null || request.tool() == null || request.tool().isBlank())
            throw new IllegalArgumentException("缺少天枢工具名称");
        return ApiResponse.ok(engine.bridge(request.tool(), request.arguments(), nativeMarket.bridgeUser(token)));
    }
}
