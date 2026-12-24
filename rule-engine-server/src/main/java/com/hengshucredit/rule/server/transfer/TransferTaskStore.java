package com.hengshucredit.rule.server.transfer;

import com.hengshucredit.rule.server.artifact.CanonicalJson;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 上传、进度轮询和下载可以由不同 server 节点处理。文件分块在临时任务过期时级联清理。 */
@Repository
public class TransferTaskStore {
    public static final int PART_SIZE = 1024 * 1024;
    /** 上传、审批存档、单包与合集共用同一个总量上限。 */
    public static final long MAX_SIZE = com.hengshucredit.rule.server.artifact.DecisionArtifactPackageCodec.MAX_TRANSFER_BYTES;
    private final JdbcTemplate db;

    /**
     * 为临时上传、分块读写和进度队列绑定数据库访问能力。
     *
     * @param db 迁移任务的数据库访问入口
     */
    public TransferTaskStore(JdbcTemplate db) { this.db = db; }

    /**
     * 经会话核实的临时任务，持有文件长度、操作和用于识别重传的摘要。
     *
     * @param id 任务唯一标识
     * @param operation 上传、导出、预检等操作类别
     * @param status 任务当前阶段
     * @param size 关联文件的字节数
     * @param result 持久化的公开处理结果
     * @param requestDigest 创建时计算的请求摘要，未启用核对时为空
     */
    public record Task(String id, String operation, String status, long size, Map<String, Object> result, String requestDigest) {}
    /**
     * 在同一存储字段中保留已确认的请求身份和处理结果，任务结束后仍可校验重传。
     *
     * @param requestDigest 请求和操作选择的内容摘要
     * @param payload 执行结果，运行阶段为空
     */
    private record Confirmed(String requestDigest, Object payload) {}
    /**
     * 可按游标读取的单条任务操作事件。
     *
     * @param id 用于下一次查询的事件主键
     * @param time 数据库事件时间换算的纪元毫秒数
     * @param progress 当时的进度百分比
     * @param message 阶段或操作提示
     */
    public record Action(String id, long time, int progress, String message) {}

    /**
     * 使用任务主键和会话摘要同时定位记录，拆分用于重传的摘要和业务结果。
     *
     * @param id 迁移任务标识
     * @param session 任务所属的控制台会话摘要
     * @return 当前会话所属的任务信息
     */
    public Task owned(UUID id, String session) {
        if (id == null) throw new IllegalArgumentException("缺少迁移任务标识");
        var tasks = db.query("SELECT operation_type,status,file_size,result_json FROM offline_transfer_task WHERE task_id=? AND session_digest=?",
                (rs, row) -> {
                    String json = rs.getString(4);
                    var result = json == null ? null : CanonicalJson.readMap(json);
                    String fingerprint = result != null && result.get("requestDigest") instanceof String digest ? digest : null;
                    if (fingerprint != null) {
                        var payload = result.get("payload");
                        result = null;
                        if (payload instanceof Map<?,?> values) {
                            result = new java.util.LinkedHashMap<>();
                            for (var item : values.entrySet()) result.put((String)item.getKey(), item.getValue());
                        }
                    }
                    return new Task(id.toString(), rs.getString(1), rs.getString(2), rs.getLong(3), result, fingerprint);
                }, id.toString(), session);
        if (tasks.isEmpty()) throw new IllegalArgumentException("迁移任务或临时文件已失效，请重新预检");
        return tasks.get(0);
    }

    /**
     * 创建未指定请求摘要的临时任务。
     *
     * @param id 迁移任务标识
     * @param session 任务所属的控制台会话摘要
     * @param operation 迁移操作类型
     * @param status 迁移任务状态
     * @param size 文件总字节数
     */
    public void create(UUID id, String session, String operation, String status, long size) {
        create(id, session, operation, status, size, null);
    }

    /**
     * 插入任务初始状态，可保留执行意图摘要以核对后续重传。
     *
     * @param id 迁移任务标识
     * @param session 任务所属的控制台会话摘要
     * @param operation 迁移操作类型
     * @param status 迁移任务状态
     * @param size 文件总字节数
     * @param requestDigest 明确确认过的请求内容摘要
     */
    void create(UUID id, String session, String operation, String status, long size, String requestDigest) {
        db.update("INSERT INTO offline_transfer_task(task_id,session_digest,operation_type,status,file_size,result_json) VALUES(?,?,?,?,?,?)",
                id.toString(), session, operation, status, size, requestDigest == null ? null : CanonicalJson.write(new Confirmed(requestDigest, null)));
    }

    /**
     * 登记处于开放状态的上传文件，名称只保留清理后的末级文件名。
     *
     * @param id 迁移任务标识
     * @param session 任务所属的控制台会话摘要
     * @param size 文件总字节数
     * @param name 客户端上传的原始名称
     */
    public void createUpload(UUID id,String session,long size,String name) {
        var fileName = TransferPackageInventory.fileName(name);
        db.update("INSERT INTO offline_transfer_task(task_id,session_digest,operation_type,status,file_size,result_json) VALUES(?,?,'UPLOAD','OPEN',?,?)",
                id.toString(),session,size,fileName==null ? null : CanonicalJson.write(Map.of("packageName",fileName)));
    }

    /**
     * 先检查会话归属，再确认所选记录是文件上传任务。
     *
     * @param id 迁移任务标识
     * @param session 任务所属的控制台会话摘要
     * @return 可用于接收或合并分块的上传任务
     */
    public Task upload(UUID id, String session) {
        Task task = owned(id, session);
        if (!"UPLOAD".equals(task.operation())) throw new IllegalArgumentException("请选择上传的配置包");
        return task;
    }

    /**
     * 计算指定块应接收的准确长度，最后一块仅取剩余字节。
     *
     * @param size 文件总字节数
     * @param index 从零开始的文件块序号
     * @return 当前块预期的字节数
     */
    public static int partSize(long size, int index) {
        if (index < 0 || (long) index * PART_SIZE >= size) throw new IllegalArgumentException("文件分块序号越界");
        return (int) Math.min(PART_SIZE, size - (long) index * PART_SIZE);
    }

    /**
     * 核对会话和精确长度后接收文件块，同序号仅接受内容完全相同的重传。
     *
     * @param id 迁移任务标识
     * @param session 任务所属的控制台会话摘要
     * @param index 从零开始的文件块序号
     * @param input 单个分块输入流
     * @throws IOException 无法读取分块
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void receive(UUID id, String session, int index, InputStream input) throws IOException {
        int length = partSize(upload(id, session).size(), index);
        byte[] bytes = input.readNBytes(length + 1);
        if (bytes.length != length) throw new IllegalArgumentException("上传分块长度不匹配，请重新选择文件");
        db.update("UPDATE offline_transfer_task SET update_time=NOW(3) WHERE task_id=?", id.toString());
        // 重发相同分块幂等。已经预检的文件不能被后来的请求替换。
        try { insertPart(id.toString(), index, bytes); }
        catch (DuplicateKeyException duplicate) {
            if (!Arrays.equals(bytes, part(id.toString(), index))) throw new IllegalArgumentException("已上传分块与重传内容不一致");
        }
    }

    /**
     * 按任务主键与块序号插入原始内容，重复键交给上传入口核实。
     *
     * @param id 迁移任务标识
     * @param index 从零开始的文件块序号
     * @param bytes 该文件块的完整字节
     */
    private void insertPart(String id, int index, byte[] bytes) {
        db.update("INSERT INTO offline_transfer_part(task_id,part_index,content) VALUES(?,?,?)", id, index, bytes);
    }

    /**
     * 读取单个已保存分块供重传比对，缺块时拒绝继续。
     *
     * @param id 迁移任务标识
     * @param index 从零开始的文件块序号
     * @return 指定序号的原始字节
     */
    private byte[] part(String id, int index) {
        var parts = db.query("SELECT content FROM offline_transfer_part WHERE task_id=? AND part_index=?",
                (rs, row) -> rs.getBytes(1), id, index);
        if (parts.isEmpty()) throw new IllegalArgumentException("配置包分块不完整，请重新上传");
        return parts.get(0);
    }

    /**
     * 按序将任务关联的所有文件块写到指定输出流。
     *
     * @param file 通过会话核验的上传任务
     * @param destination 接收文件内容的流
     * @throws IOException 写入文件流失败
     */
    public void writeFile(Task file, OutputStream destination) throws IOException {
        TransferParts.TASK.read(db, file.id(), file.size(), destination);
    }

    /**
     * 文件成功拆分入库后的结果，用于登记导出任务及审计记录。
     *
     * @param size 归档字节数
     * @param digest 整个导出包的 SHA-256 摘要
     */
    record SavedFile(long size, String digest) { }

    /**
     * 读取磁盘导出包并分批存储，同时计算完整内容摘要。
     *
     * @param id 迁移任务标识
     * @param archive 原始迁移文件
     * @return 文件实际长度与 SHA-256 摘要
     * @throws IOException 文件读取或分块失败
     */
    SavedFile saveExport(String id, java.nio.file.Path archive) throws IOException {
        long size = java.nio.file.Files.size(archive);
        if (size <= 0 || size > MAX_SIZE) throw new IllegalArgumentException("导出配置包为空或超过 16 GiB");
        java.security.MessageDigest hash;
        try { hash = java.security.MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
        try (var stream = new java.security.DigestInputStream(java.nio.file.Files.newInputStream(archive), hash)) {
            TransferParts.TASK.save(db, id, size, stream);
        }
        return new SavedFile(size, java.util.HexFormat.of().formatHex(hash.digest()));
    }

    /**
     * 将已有内存归档按标准大小拆分并逐块入库。
     *
     * @param id 迁移任务标识
     * @param bytes 迁移包原始字节
     */
    public void saveExport(String id, byte[] bytes) {
        for (int offset = 0; offset < bytes.length; offset += PART_SIZE) {
            insertPart(id, offset / PART_SIZE, Arrays.copyOfRange(bytes, offset, Math.min(bytes.length, offset + PART_SIZE)));
        }
    }

    /**
     * 将单条进度通过统一的批量接口持久化。
     *
     * @param id 迁移任务标识
     * @param percent 当前完成百分比
     * @param message 本次处理的提示信息
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void progress(String id, int percent, String message) {
        progressBatch(id, List.of(new TransferTaskProgress.Entry(percent, message)));
    }

    /**
     * 仅在任务运行中更新心跳并批量插入进度明细，已结束任务禁止追加。
     *
     * @param id 迁移任务标识
     * @param entries 按发生顺序排列的进度事件
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void progressBatch(String id, List<TransferTaskProgress.Entry> entries) {
        if (db.update("UPDATE offline_transfer_task SET update_time=NOW(3) WHERE task_id=? AND status='RUNNING'", id) != 1)
            throw new IllegalStateException("迁移任务已结束");
        db.batchUpdate("INSERT INTO offline_transfer_action(task_id,progress,message) VALUES(?,?,?)",
                entries.stream().map(entry -> new Object[]{id, entry.percent(), entry.message()}).toList());
    }

    /**
     * 按事件主键增量查询，时间由数据库统一换算为毫秒时间戳。
     *
     * @param id 迁移任务标识
     * @param after 上次已读取的事件主键
     * @return 按序返回的至多 256 条新事件
     */
    public List<Action> actions(String id, long after) {
        // 由数据库将事件时间转为时间戳，避免 JDBC 会话时区与浏览器相差数小时。
        return db.query("SELECT id,UNIX_TIMESTAMP(create_time) AS epoch_seconds,progress,message FROM offline_transfer_action WHERE task_id=? AND id>? ORDER BY id LIMIT 256",
                (rs, row) -> new Action(rs.getString(1), rs.getBigDecimal("epoch_seconds").movePointRight(3).longValueExact(), rs.getInt(3), rs.getString(4)), id, after);
    }

    /**
     * 只允许从运行中进入终态，保留请求摘要供跨节点重传核对。
     *
     * @param id 迁移任务标识
     * @param status 迁移任务状态
     * @param size 文件总字节数
     * @param result 最终业务结果或错误说明
     */
    public void finish(String id, String status, long size, Object result) {
        // RUNNING 时 result_json 只含本次明确确认的请求摘要。结束后保留摘要，跨节点重传也能核对选择。
        var running = db.query("SELECT result_json FROM offline_transfer_task WHERE task_id=? AND status='RUNNING'",
                (rs, row) -> rs.getString(1), id);
        if (running.isEmpty()) throw new IllegalStateException("迁移任务已失效");
        String pending = running.get(0);
        Object saved = pending == null ? result : new Confirmed((String)CanonicalJson.readMap(pending).get("requestDigest"), result);
        if (db.update("UPDATE offline_transfer_task SET status=?,file_size=?,result_json=?,update_time=NOW(3) WHERE task_id=? AND status='RUNNING'",
                status, size, CanonicalJson.write(saved), id) != 1) throw new IllegalStateException("迁移任务已失效");
    }

    /**
     * 将两小时未更新的运行任务标记为失败，并分批清理一天前的非运行任务。
     */
    @Scheduled(fixedDelay = 1800000, initialDelay = 60000)
    public void cleanExpired() {
        String interrupted = "后台执行已中断，请核对迁移日志后重新预检";
        db.update("UPDATE offline_transfer_task SET status='FAILED',"
                        + "result_json=CASE WHEN result_json IS NULL THEN ? ELSE JSON_SET(result_json,'$.payload',JSON_OBJECT('message',?)) END,"
                        + "update_time=NOW(3) WHERE status='RUNNING' AND update_time < NOW() - INTERVAL 2 HOUR",
                CanonicalJson.write(Map.of("message", interrupted)), interrupted);
        db.update("DELETE FROM offline_transfer_task WHERE status<>'RUNNING' AND update_time < NOW() - INTERVAL 1 DAY LIMIT 100");
    }
}
