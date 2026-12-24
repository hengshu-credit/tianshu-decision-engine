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

    /**
     * 为预定义的表和归属列准备分块查询与批量插入语句。
     *
     * @param table 受控的分块表名
     * @param owner 关联任务或方案的外键列名
     */
    TransferParts(String table, String owner) {
        select = "SELECT part_index,content FROM " + table + " WHERE " + owner
                + "=? AND part_index>=? AND part_index<? ORDER BY part_index";
        insert = "INSERT INTO " + table + "(" + owner + ",part_index,content) VALUES(?,?,?)";
    }

    /**
     * 一段按顺序持久化的归档内容，合并前核对序号和实际长度。
     *
     * @param index 从零开始的分块序号
     * @param bytes 该分块的原始内容
     */
    private record Part(int index, byte[] bytes) {}

    /**
     * 按窗口顺序读取归档分块，逐块检查索引连续性和预期长度。
     *
     * @param db 数据库读写入口
     * @param id 任务或方案主键
     * @param size 原文件总字节数
     * @param out 接收完整文件内容的流
     * @throws IOException 写入目标流失败
     */
    void read(JdbcTemplate db, Object id, long size, OutputStream out) throws IOException {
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

    /**
     * 依据预期大小分块并分批写入数据库，文件提前结束或有额外内容时中止。
     *
     * @param db 数据库读写入口
     * @param id 任务或方案主键
     * @param size 预期文件总字节数
     * @param in 原始文件输入流
     * @throws IOException 文件读取失败或实际大小不符
     */
    void save(JdbcTemplate db, Object id, long size, InputStream in) throws IOException {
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

    /**
     * 按标准块大小向上取整计算分块数量。
     *
     * @param size 文件总字节数
     * @return 正数分块总数
     */
    private static int count(long size) {
        if (size <= 0 || size > TransferTaskStore.MAX_SIZE) throw new IllegalArgumentException("配置包为空或超过 16 GiB");
        return Math.toIntExact((size - 1) / TransferTaskStore.PART_SIZE + 1);
    }
}
