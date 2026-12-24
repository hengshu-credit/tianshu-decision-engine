package com.hengshucredit.rule.server.controller.mgmt;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.sql.TestSchemaTables;
import com.hengshucredit.rule.server.transfer.TransferTaskService;
import com.hengshucredit.rule.server.transfer.TransferTaskStore;
import org.junit.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.OutputStream;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

public class TransferTaskControllerTest {
    @Test public void uploadAcceptsZip64LengthsAndRemainsSessionBound() throws Exception {
        var db = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        try {
            TestSchemaTables.create(db, List.of("offline_transfer_task"));
            var store = new TransferTaskStore(db);
            var controller = new TransferTaskController(store, null);
            var mvc = MockMvcBuilders.standaloneSetup(controller).build();
            var session = new MockHttpSession();
            long size = (4L << 30) + 37;
            var response = mvc.perform(post("/api/rule/transfer/uploads").session(session)
                            .param("size", Long.toString(size)).param("name", "models.zip"))
                    .andExpect(status().isOk()).andReturn().getResponse();
            var data = JSON.parseObject(response.getContentAsString()).getJSONObject("data");
            var id = UUID.fromString(data.getString("uploadId"));
            assertEquals(TransferTaskStore.PART_SIZE, data.getIntValue("partSize"));
            assertEquals(size, store.upload(id, Sha256Digests.text(session.getId())).size());
            assertThrows(IllegalArgumentException.class, () -> store.upload(id, "different-session"));
            assertThrows(IllegalArgumentException.class, () -> controller.upload(0, "empty.zip", session));
            assertThrows(IllegalArgumentException.class,
                    () -> controller.upload(TransferTaskStore.MAX_SIZE + 1, "oversized.zip", session));
        } finally { db.execute("SHUTDOWN"); }
    }

    @Test public void downloadKeepsLongLengthAndOnlyAcceptsVersionFilenames() throws Exception {
        var session = new MockHttpSession();
        var id = UUID.randomUUID();
        long size = (4L << 30) + 37;
        var task = new TransferTaskStore.Task(id.toString(), "EXPORT", "SUCCESS", size, Map.of(), null);
        var handoffs = new AtomicInteger();
        var store = new TransferTaskStore(null) {
            @Override public void writeFile(Task file, OutputStream destination) {
                // 这里只核对流的交接和响应头，避免 MockHttpServletResponse 缓存数 GiB 的正文。
                assertSame(task, file);
                assertNotNull(destination);
                handoffs.incrementAndGet();
            }
        };
        var tasks = new TransferTaskService(store, null, null, null, null, null, null, null) {
            @Override public TransferTaskStore.Task downloadable(UUID requested, String owner) {
                assertEquals(id, requested);
                assertEquals(Sha256Digests.text(session.getId()), owner);
                return task;
            }
        };
        try {
            var mvc = MockMvcBuilders.standaloneSetup(new TransferTaskController(store, tasks)).build();
            for (String name : List.of("MODEL-32-v4.zip", "../other.zip", "MODEL-32-v4.zip\r\nBad: value")) {
                var response = mvc.perform(get("/api/rule/transfer/tasks/{id}/download", id)
                                .session(session).param("versionFile", name))
                        .andExpect(status().isOk()).andReturn().getResponse();
                assertEquals(Long.toString(size), response.getHeader("Content-Length"));
                assertEquals("no-store", response.getHeader("Cache-Control"));
                assertEquals("no", response.getHeader("X-Accel-Buffering"));
                String filename = "MODEL-32-v4.zip".equals(name) ? name : "tianshu-resource-transfer.zip";
                assertEquals("attachment; filename=" + filename, response.getHeader("Content-Disposition"));
            }
            assertEquals(3, handoffs.get());
        } finally { tasks.close(); }
    }
}
