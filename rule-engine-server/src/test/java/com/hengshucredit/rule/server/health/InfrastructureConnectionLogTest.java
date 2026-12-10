package com.hengshucredit.rule.server.health;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.grpc.Status;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Test;
import org.slf4j.LoggerFactory;
import static org.junit.Assert.*;

public class InfrastructureConnectionLogTest {
    @Test public void logsOutageOnceAndRecoveryWithoutRpcDetails() {
        var logger = (Logger) LoggerFactory.getLogger(InfrastructureComponentConnectionReporter.class);
        var events = new ListAppender<ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        var reachable = new AtomicBoolean(true);
        var check = new InfrastructureComponentConnectionReporter.ConnectionCheck("python", "runtime-2:50051", () -> {
            if (!reachable.get()) throw Status.PERMISSION_DENIED.withDescription("private-response").asRuntimeException();
        });
        try {
            check.run();
            reachable.set(false);
            check.run();
            check.run();
            reachable.set(true);
            check.run();
            check.run();
        } finally {
            logger.detachAppender(events);
            events.stop();
        }
        assertEquals(List.of(Level.INFO, Level.WARN, Level.INFO), events.list.stream().map(ILoggingEvent::getLevel).toList());
        String failure = events.list.get(1).getFormattedMessage();
        assertTrue(failure.contains("component=python target=runtime-2:50051 reason=gRPC PERMISSION_DENIED"));
        assertFalse(failure.contains("private-response"));
        assertNull(events.list.get(1).getThrowableProxy());
    }
}
