package com.hengshucredit.rule.server.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.security.RequirePermission;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.async.DeferredResult;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongFunction;
import java.util.function.LongSupplier;

/**
 * 进程只能发起工具请求。由已经登录的控制台领取一次，使用原生业务 API 和本人会话执行，
 * 不向模型传递登录凭证。已领取的请求断线后不重放，避免重复写入。
 */
@RestController
@RequestMapping("/api/rule/ai/native-actions")
@RequirePermission(AiController.USE)
public class AiNativeActions {
    private final LongSupplier currentOwner;
    private final LongFunction<String> currentChannel;

    @Autowired
    public AiNativeActions(AiFiles files, AiNativeMarket market) {
        this(files::owner, market::channel);
    }

    AiNativeActions(LongSupplier currentOwner, LongFunction<String> currentChannel) {
        this.currentOwner = currentOwner;
        this.currentChannel = currentChannel;
    }

    private final Map<String, Pending> pending = new HashMap<>();
    private final Map<String, ArrayDeque<DeferredResult<ApiResponse<String>>>> listeners = new HashMap<>();

    public record Action(String id, String tool, String mode, JsonNode arguments, long expiresAt) {}
    public record Receipt(String channel, String id, boolean success, JsonNode data, String error) {}
    public record Claim(String channel, String id) {}

    private static final class Pending {
        final String channel;
        final Action action;
        final DeferredResult<ApiResponse<JsonNode>> response;
        String session;

        Pending(String channel, String tool, String mode, JsonNode arguments) {
            this.channel = channel;
            // 选择原件、扫描和上传共用同一总时限，浏览器按 expiresAt 中止在途请求。
            long timeout = "prepare_import".equals(tool) || "prepare_model_upload".equals(tool) ? 1_800_000L : 120_000L;
            this.response = new DeferredResult<>(timeout);
            this.action = new Action(UUID.randomUUID().toString(), tool, mode, arguments, System.currentTimeMillis() + timeout);
        }
    }

    public synchronized DeferredResult<ApiResponse<JsonNode>> dispatch(long owner, String tool, String mode, JsonNode arguments) {
        String channel = currentChannel.apply(owner);
        Pending job = new Pending(channel, tool, mode, arguments);
        pending.put(job.action.id(), job);
        job.response.onCompletion(() -> remove(job));
        job.response.onTimeout(() -> timeout(job));
        var waiting = listeners.remove(channel);
        if (waiting != null) waiting.forEach(response -> response.setResult(ApiResponse.ok(job.action.id())));
        return job.response;
    }

    private synchronized void remove(Pending job) {
        pending.remove(job.action.id(), job);
    }

    private synchronized void timeout(Pending job) {
        remove(job);
        job.response.setErrorResult(new IllegalArgumentException(job.session == null
                ? "请打开天枢助手后再操作" : "未收到引擎回执，请核实状态，不要重复提交"));
    }

    private String check(String channel, HttpServletRequest request) {
        var session = request.getSession(false);
        if (session == null || !currentChannel.apply(currentOwner.getAsLong()).equals(channel))
            throw new ConsoleAccessDeniedException("助手会话已变化，请重新打开助手");
        return session.getId();
    }

    @GetMapping("/next")
    public DeferredResult<ApiResponse<String>> next(@RequestParam String channel, HttpServletRequest request) {
        check(channel, request);
        var response = new DeferredResult<ApiResponse<String>>(20_000L, ApiResponse.<String>ok(null));
        synchronized (this) {
            for (var job : pending.values()) {
                if (job.channel.equals(channel) && job.session == null && !job.response.isSetOrExpired()
                        && job.action.expiresAt() > System.currentTimeMillis()) {
                    response.setResult(ApiResponse.ok(job.action.id()));
                    return response;
                }
            }
            listeners.computeIfAbsent(channel, ignored -> new ArrayDeque<>()).addLast(response);
            response.onCompletion(() -> unregister(channel, response));
        }
        return response;
    }

    private synchronized void unregister(String channel, DeferredResult<ApiResponse<String>> listener) {
        var waiting = listeners.get(channel);
        if (waiting == null) return;
        waiting.remove(listener);
        if (waiting.isEmpty()) listeners.remove(channel);
    }

    // 断开的长轮询可能仍在等待，收到通知的多个窗口中只有第一个有效会话能取得参数。
    @PostMapping("/claim")
    public ApiResponse<Action> claim(@RequestBody Claim claim, HttpServletRequest request) {
        String session = check(claim.channel(), request);
        synchronized (this) {
            var job = pending.get(claim.id());
            if (job == null || !job.channel.equals(claim.channel()) || job.session != null
                    || job.response.isSetOrExpired() || job.action.expiresAt() <= System.currentTimeMillis())
                return ApiResponse.ok(null);
            job.session = session;
            return ApiResponse.ok(job.action);
        }
    }

    @PostMapping("/complete")
    public ApiResponse<Void> complete(@RequestBody Receipt receipt, HttpServletRequest request) {
        String session = check(receipt.channel(), request);
        Pending job;
        synchronized (this) {
            job = pending.get(receipt.id());
            if (job == null || !session.equals(job.session) || !job.channel.equals(receipt.channel()))
                throw new ConsoleAccessDeniedException("操作已过期或不属于当前会话");
            remove(job);
        }
        if (receipt.success() && receipt.data() != null)
            job.response.setResult(ApiResponse.ok(EngineEvidence.clean(receipt.data())));
        else job.response.setErrorResult(new IllegalArgumentException(EngineEvidence.text(receipt.error())));
        return ApiResponse.ok();
    }
}
