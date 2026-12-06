package com.hengshucredit.rule.server.search;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class EngineDiagnosticLogsTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    @Test public void originalAppenderRetainsArgumentsButOnlyLiteralTemplateReachesTheJournal() throws Exception {
        var context = new LoggerContext();
        var original = new ListAppender<ILoggingEvent>();
        original.setContext(context);
        original.start();
        var logger = context.getLogger(getClass());
        logger.setLevel(Level.DEBUG);
        logger.addAppender(original);
        Path directory = folder.getRoot().toPath();
        var capture = new EngineDiagnosticLogs(context, directory, "test-server");
        String secret = UUID.randomUUID().toString();
        capture.attach();
        try {
            logger.warn("测试运维事件 {}", secret);
            logger.error("动态文本" + secret, new IllegalStateException(secret));
            logger.debug("测试调试事件");
        } finally { capture.close(); }
        assertEquals("测试运维事件 " + secret, original.list.get(0).getFormattedMessage());
        assertTrue(original.list.get(1).getFormattedMessage().contains(secret));
        List<Map<String, Object>> docs = new ArrayList<>();
        var recovered = new EngineLogJournal(directory);
        while (recovered.deliver(batch -> batch.stream().map(e -> docs.add(e.document().source())).toList()).confirmed() > 0) { }
        assertEquals(3, docs.size());
        assertTrue(docs.stream().anyMatch(d -> "DEBUG".equals(d.get("level")) && "测试调试事件".equals(d.get("message_template"))));
        assertTrue(docs.stream().anyMatch(d -> "测试运维事件 {}".equals(d.get("message_template"))));
        assertTrue(docs.stream().anyMatch(d -> !d.containsKey("message_template")
                && "java.lang.IllegalStateException".equals(d.get("exception_type"))));
        assertFalse(docs.toString().contains(secret));
    }

    @Test public void retriesOnlyUnconfirmedEventsAcrossRestartUsingOriginalIdentity() throws Exception {
        Path directory = folder.getRoot().toPath();
        var journal = new EngineLogJournal(directory);
        var first = entry();
        var second = entry();
        assertTrue(journal.append(List.of(first, second)));
        assertThrows(IllegalStateException.class, () -> journal.deliver(batch -> { throw new IllegalStateException("offline"); }));
        assertEquals(new EngineLogJournal.Delivery(2, 1), journal.deliver(batch -> List.of(true, false)));
        var reopened = new EngineLogJournal(directory);
        assertEquals(new EngineLogJournal.Delivery(1, 1), reopened.deliver(batch -> {
            assertEquals(List.of(second.id().toString()), batch.stream().map(OperationalEvent::eventId).toList());
            assertEquals("rule-trace", batch.get(0).document().source().get("trace_id"));
            return List.of(true);
        }));
        assertEquals(0, reopened.deliver(batch -> { throw new AssertionError("unexpected duplicate"); }).attempted());
    }

    @Test public void oldComposeUsesTheMountedLogVolumeAfterChangingContainerId() {
        var env = new org.springframework.mock.env.MockEnvironment();
        Path volume = folder.getRoot().toPath();
        for (String host : List.of("old-node", "new-node")) {
            env.setProperty("rule-engine.execution-persistence.journal-dir",
                    volume.resolve("execution-persistence-journal").resolve(host).toString());
            assertEquals(volume.resolve("engine-operations"), EngineLogBootstrap.journalDirectory(env));
        }
        env.setProperty("rule-engine.search.engine-log-directory", volume.resolve("custom").toString());
        assertEquals(volume.resolve("custom"), EngineLogBootstrap.journalDirectory(env));
    }

    private static EngineLogJournal.Entry entry() {
        return new EngineLogJournal.Entry(UUID.randomUUID(), 1700000000000L, "node", "INFO",
                EngineDiagnosticLogsTest.class.getName(), "ready", null, "rule-trace");
    }
}
