package com.hengshucredit.rule.server.transfer;

import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;

/** 临时任务与审批原包共用分块协议。限制单次 JDBC 缓冲，慢速下载不长期占用结果集。 */
enum TransferParts {
    TASK("offline_transfer_part", "task_id"),
    PLAN("offline_import_plan_part", "plan_id");

    private static final int WINDOW = 4;
    private final String select;
    private final String insert;

    TransferParts(String table, String owner) {
        select = "SELECT part_index,content FROM " + table + " WHERE " + owner
                + "=? AND part_index>=? AND part_index<? ORDER BY part_index";
        insert = "INSERT INTO " + table + "(" + owner + ",part_index,content) VALUES(?,?,?)";
    }

    private record Part(int index, byte[] bytes) {}

    void read(JdbcTemplate db, Object id, int size, OutputStream out) throws IOException {
        int count = count(size);
        for (int start = 0; start < count; start += WINDOW) {
            int end = Math.min(count, start + WINDOW);
            var parts = db.query(select, (rs, row) -> new Part(rs.getInt(1), rs.getBytes(2)), id, start, end);
            if (parts.size() != end - start) throw new IllegalArgumentException("配置包分块不完整，请重新上传");
            int expected = start;
            for (var part : parts) {
                if (part.index() != expected || part.bytes() == null
                        || part.bytes().length != TransferTaskStore.partSize(size, expected))
                    throw new IllegalStateException("配置包分块顺序或长度异常");
                out.write(part.bytes());
                expected++;
            }
        }
    }

    void save(JdbcTemplate db, Object id, int size, InputStream in) throws IOException {
        int count = count(size);
        var batch = new ArrayList<Object[]>(WINDOW);
        for (int index = 0; index < count; index++) {
            int length = TransferTaskStore.partSize(size, index);
            byte[] bytes = new byte[length];
            if (in.readNBytes(bytes, 0, length) != length) throw new IOException("配置包分块不完整");
            batch.add(new Object[]{id, index, bytes});
            if (batch.size() == WINDOW || index + 1 == count) {
                db.batchUpdate(insert, batch);
                batch.clear();
            }
        }
        if (in.read() != -1) throw new IOException("配置包长度已变化");
    }

    private static int count(int size) {
        if (size <= 0) throw new IllegalArgumentException("配置包不能为空");
        return (size - 1) / TransferTaskStore.PART_SIZE + 1;
    }
}
