package com.hengshucredit.rule.server.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hengshucredit.rule.model.ApiResponse;
import org.junit.Test;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.Map;

import static org.junit.Assert.*;

public class AiStreamTest {
    @Test public void visibleTextIsFlushedBeforeTheFinalReceipt() throws Exception {
        var response = new MockHttpServletResponse();
        var json = new ObjectMapper();
        AiController.frame(response, Map.of("delta", "第一行\n第二行", "reset", true));
        assertTrue(response.isCommitted());
        assertEquals("no", response.getHeader("X-Accel-Buffering"));
        assertTrue(response.getContentType().startsWith("application/x-ndjson"));
        assertEquals("第一行\n第二行", json.readTree(response.getContentAsString()).path("delta").asText());
        AiController.frame(response, Map.of("result", ApiResponse.ok(
                new AiRuntime.Reply("最终正文", "stop", "configured", null, null, 100))));
        var frames = response.getContentAsString().lines().toList();
        assertEquals(2, frames.size());
        assertEquals("最终正文", json.readTree(frames.get(1)).at("/result/data/answer").asText());
    }

    @Test public void traceFramesCanBeSentBeforeTheFinalReceipt() throws Exception {
        var response = new MockHttpServletResponse();
        var json = new ObjectMapper();
        AiController.frame(response, Map.of("trace", Map.of(
                "id", "root-1", "label", "开始 Harness 轮次", "status", "running")));
        AiController.frame(response, Map.of("result", ApiResponse.ok(
                new AiRuntime.Reply("最终正文", "stop", "configured", null, null, 100))));
        var frames = response.getContentAsString().lines().toList();
        assertEquals(2, frames.size());
        assertEquals("开始 Harness 轮次", json.readTree(frames.get(0)).at("/trace/label").asText());
        assertEquals("最终正文", json.readTree(frames.get(1)).at("/result/data/answer").asText());
    }
}
