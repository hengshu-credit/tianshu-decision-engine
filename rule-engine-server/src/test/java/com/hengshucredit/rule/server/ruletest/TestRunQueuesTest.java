package com.hengshucredit.rule.server.ruletest;

import com.hengshucredit.rule.model.dto.RuleTestExecutionSource;
import com.hengshucredit.rule.server.consolelogin.RuleEngineConsoleLoginProperties;
import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.security.ConsolePermissionService;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.service.ModelExecutionTimeoutExecutor;
import com.hengshucredit.rule.server.service.ModelFileStore;
import com.hengshucredit.rule.server.service.RuleExecuteService;
import com.hengshucredit.rule.server.service.RuleTestTargetResolver;
import com.hengshucredit.rule.server.service.SourceResolutionExecutor;
import org.junit.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class TestRunQueuesTest {
    private final ConsoleProjectAccess projects = new ConsoleProjectAccess();

    private static TestRunRequest request(String mode, boolean batch) {
        return new TestRunRequest("RULE",1L,2L,null,null,mode,batch,List.of(),null);
    }

    @Test public void oldConsoleUsesOfflineQueueAndKeepsLocalModelScopeWhenNested() {
        var targetUnavailable = new IllegalArgumentException("测试规则已下线");
        var rules = new RuleExecuteService() {
            @Override public RuleTestTargetResolver.Target resolveTestTarget(Long id, RuleTestExecutionSource source,
                    String model, String type, Long project) {
                assertTrue(TestRunQueues.isolated());
                assertTrue(ModelFileStore.isLocalOnly());
                throw targetUnavailable;
            }
        };
        try (var queues = new TestRunQueues(projects, 1,0, 1,1, 1,1)) {
            ReflectionTestUtils.setField(rules,"testRunQueues",queues);
            Runnable check = () -> assertSame(targetUnavailable,assertThrows(IllegalArgumentException.class,
                    () -> rules.consoleOffline(1L,null,2L,null)));
            check.run();
            try (var ticket = queues.reserve(request("OFFLINE",false))) {
                ticket.call(() -> { check.run(); return null; });
            }
            assertFalse(ModelFileStore.isLocalOnly());
        }
    }

    @Test public void batchSourcesStayOnWorkerWithoutConsumingProductionCapacity() throws Exception {
        try (var sources = new SourceResolutionExecutor(2);
             var queues = new TestRunQueues(projects);
             var ticket = queues.reserve(request("PRODUCTION",true))) {
            var done = CompletableFuture.runAsync(() -> {
                assertTrue(TestRunQueues.isolated());
                assertEquals(1,sources.getParallelism());
                assertSame(Thread.currentThread(),sources.submit(Thread::currentThread).join());
            },ticket::execute);
            done.get(2,TimeUnit.SECONDS);
            assertFalse(TestRunQueues.isolated());
            assertEquals(0L,sources.snapshot().get("submitted"));
            assertEquals(2,sources.getParallelism());
            assertNotSame(Thread.currentThread(),sources.submit(Thread::currentThread).join());
        }
    }

    @Test public void batchModelDoesNotBlockProductionOrOtherTests() throws Exception {
        var models = new ModelExecutionTimeoutExecutor(1,1);
        var started = new CompletableFuture<Thread>();
        var release = new CountDownLatch(1);
        try (var queues = new TestRunQueues(projects);
             var batch = queues.reserve(request("PRODUCTION",true));
             var single = queues.reserve(request("OFFLINE",false))) {
            var result = CompletableFuture.supplyAsync(() -> models.execute(() -> {
                started.complete(Thread.currentThread());
                return release.await(5,TimeUnit.SECONDS);
            },6000),batch::execute);
            var batchModel = started.get(2,TimeUnit.SECONDS);
            assertEquals(0,models.snapshot().get("active"));
            assertTrue(batchModel.getPriority() < Thread.NORM_PRIORITY);
            var production = models.execute(Thread::currentThread,2000);
            var offline = single.call(() -> models.execute(Thread::currentThread,2000));
            assertNotSame(production,batchModel);
            assertNotSame(offline,batchModel);
            assertNotSame(offline,production);
            release.countDown();
            assertTrue(result.get(2,TimeUnit.SECONDS));
        } finally {
            release.countDown();
            models.close();
        }
    }

    @Test public void offlineSingleRechecksAccountAndLeavesNoIdentityOnWorker() {
        var properties = new RuleEngineConsoleLoginProperties();
        properties.setEnabled(true);
        ReflectionTestUtils.setField(projects,"properties",properties);
        var allowed = new AtomicBoolean(true);
        ReflectionTestUtils.setField(projects,"permissions",new ConsolePermissionService() {
            @Override public ConsoleProjectAccess.Scope scope(Long userId) {
                return new ConsoleProjectAccess.Scope(userId,allowed.get() ? Set.of(2L) : Set.of(),Set.of());
            }
        });
        var request = new MockHttpServletRequest("POST","/api/rule/test-runs/execute");
        request.getSession().setAttribute(properties.getSessionUserIdAttribute(),7L);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        var single = request("OFFLINE",false);
        try (var queues = new TestRunQueues(projects)) {
            projects.requireProject(2L);
            allowed.set(false);
            try (var ticket = queues.reserve(single)) {
                assertThrows(ConsoleAccessDeniedException.class, () -> ticket.call(() -> {
                    assertEquals(Long.valueOf(7),projects.current().userId());
                    projects.requireProject(2L);
                    return true;
                }));
            }
            RequestContextHolder.resetRequestAttributes();
            try (var ticket = queues.reserve(single)) {
                assertNull(ticket.call(projects::current));
            }
        } finally { RequestContextHolder.resetRequestAttributes(); }
    }

    @Test public void completedSingleImmediatelyReturnsItsOnlySlot() {
        var single = request("OFFLINE",false);
        try (var queues = new TestRunQueues(projects, 1,0, 1,1, 1,1)) {
            for (int i = 0; i < 1000; i++) {
                try (var ticket = queues.reserve(single)) {
                    assertTrue(ticket.call(TestRunQueues::isolated));
                }
            }
        }
    }

    @Test public void closingInterruptsActiveJobAndDiscardsPendingBatchOnce() throws Exception {
        var started = new CountDownLatch(1);
        var stopped = new CountDownLatch(1);
        var batch = request("OFFLINE",true);
        var discarded = new AtomicInteger();
        var invoked = new AtomicBoolean();
        var queues = new TestRunQueues(projects);
        try (queues;
             var running = queues.reserve(batch);
             var pending = queues.reserve(batch)) {
            running.execute(() -> {
                started.countDown();
                try { new CountDownLatch(1).await(5,TimeUnit.SECONDS); }
                catch (InterruptedException e) { stopped.countDown(); }
            });
            assertTrue(started.await(2,TimeUnit.SECONDS));
            pending.execute(() -> invoked.set(true), discarded::incrementAndGet);
        }
        assertTrue(stopped.await(2,TimeUnit.SECONDS));
        assertThrows(IllegalArgumentException.class, () -> queues.reserve(batch));
        queues.close();
        assertEquals(1,discarded.get());
        assertFalse(invoked.get());
    }

    @Test public void busyProductionBatchCannotBorrowAnotherQueueOrRunOnCaller() throws Exception {
        var batch = request("PRODUCTION", true);
        var started = new CompletableFuture<Thread>();
        var next = new CompletableFuture<Thread>();
        var release = new CountDownLatch(1);
        try (var queues = new TestRunQueues(projects, 1,1, 1,1, 1,1)) {
            try (var ticket = queues.reserve(batch)) {
                ticket.execute(() -> {
                    started.complete(Thread.currentThread());
                    try { release.await(5,TimeUnit.SECONDS); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                });
            }
            var running = started.get(2,TimeUnit.SECONDS);
            assertNotSame(Thread.currentThread(),running);
            assertTrue(running.getPriority() < Thread.NORM_PRIORITY);
            var reserved = queues.reserve(batch);
            try {
                assertThrows(IllegalArgumentException.class, () -> queues.reserve(batch));
            } finally { reserved.close(); }
            assertThrows(IllegalStateException.class, () -> reserved.execute(() -> fail("预留已释放")));
            try (var queued = queues.reserve(batch)) {
                queued.execute(() -> next.complete(Thread.currentThread()));
            }
            assertThrows(IllegalArgumentException.class, () -> queues.reserve(batch));
            try (var online = queues.reserve(request("PRODUCTION",false));
                 var offline = queues.reserve(request("OFFLINE",false));
                 var offlineBatch = queues.reserve(request("OFFLINE",true))) {
                assertSame(Thread.currentThread(),online.call(Thread::currentThread));
                var singleWorker = offline.call(Thread::currentThread);
                var other = new CompletableFuture<Thread>();
                offlineBatch.execute(() -> other.complete(Thread.currentThread()));
                var batchWorker = other.get(2,TimeUnit.SECONDS);
                assertNotSame(Thread.currentThread(),singleWorker);
                assertNotSame(Thread.currentThread(),batchWorker);
                assertNotSame(batchWorker,singleWorker);
                assertNotSame(running,batchWorker);
                assertNotSame(running,singleWorker);
            }
            assertFalse(next.isDone());
            release.countDown();
            assertSame(running,next.get(2,TimeUnit.SECONDS));
        } finally { release.countDown(); }
    }
}
