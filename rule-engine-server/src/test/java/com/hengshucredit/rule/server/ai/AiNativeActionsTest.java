package com.hengshucredit.rule.server.ai;

import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import org.junit.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.junit.Assert.*;

public class AiNativeActionsTest {
    private final AiNativeActions actions = new AiNativeActions(() -> 7L, owner -> "channel-" + owner);
    private static final String CHANNEL = "channel-7";

    private static MockHttpServletRequest login() {
        var request = new MockHttpServletRequest();
        request.getSession();
        return request;
    }

    @Test public void onlyOnePanelMayClaimAndOnlyItsLoginMayComplete() {
        var first = login();
        var second = login();
        var waiting = actions.next(CHANNEL, first);
        var response = actions.dispatch(7L, "prepare_delete", "draft", EngineGuide.JSON.createObjectNode().put("id", "24"));
        var id = (String) ((ApiResponse<?>) waiting.getResult()).getData();
        assertEquals(id, ((ApiResponse<?>) actions.next(CHANNEL, second).getResult()).getData());
        var claim = new AiNativeActions.Claim(CHANNEL, id);
        var job = actions.claim(claim, second).getData();
        assertEquals("24", job.arguments().path("id").asText());
        assertNull(actions.claim(claim, first).getData());
        var receipt = new AiNativeActions.Receipt(CHANNEL, id, true,
                EngineGuide.JSON.createObjectNode().put("deleted", true).put("password", "private"), null);
        assertThrows(ConsoleAccessDeniedException.class, () -> actions.complete(receipt, first));
        assertFalse(response.hasResult());
        actions.complete(receipt, second);
        var result = (ApiResponse<?>) response.getResult();
        assertTrue(result.isSuccess());
        assertTrue(result.getData().toString().contains("\"deleted\":true"));
        assertFalse(result.getData().toString().contains("private"));
        assertThrows(ConsoleAccessDeniedException.class, () -> actions.complete(receipt, second));
    }

    @Test public void channelDoesNotReplaceLoginAndCannotSelectAnotherAccount() {
        assertThrows(ConsoleAccessDeniedException.class, () -> actions.next(CHANNEL, new MockHttpServletRequest()));
        assertThrows(ConsoleAccessDeniedException.class, () -> actions.next("channel-8", login()));
        var other = actions.dispatch(8L, "inspect_resources", "inspect", EngineGuide.JSON.createObjectNode());
        assertFalse(actions.next(CHANNEL, login()).hasResult());
        assertFalse(other.hasResult());
    }

    @Test public void modelUploadAndImportShareAnExtendedDeadlineWithoutExtendingOrdinaryActions() {
        var session = login();
        for (String tool : new String[]{"prepare_model_upload", "prepare_import", "prepare_delete"}) {
            long start = System.currentTimeMillis();
            var response = actions.dispatch(7L, tool, "draft", EngineGuide.JSON.createObjectNode());
            var id = (String) ((ApiResponse<?>) actions.next(CHANNEL, session).getResult()).getData();
            var job = actions.claim(new AiNativeActions.Claim(CHANNEL, id), session).getData();
            long timeout = tool.equals("prepare_delete") ? 120_000L : 1_800_000L;
            assertEquals(Long.valueOf(timeout), org.springframework.test.util.ReflectionTestUtils.invokeMethod(response, "getTimeoutValue"));
            assertTrue(job.expiresAt() >= start + timeout && job.expiresAt() <= System.currentTimeMillis() + timeout);
            actions.complete(new AiNativeActions.Receipt(CHANNEL, id, true, EngineGuide.JSON.createObjectNode(), null), session);
            assertTrue(response.hasResult());
        }
    }
}
