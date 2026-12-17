package com.hengshucredit.rule.server.transfer;

import com.hengshucredit.rule.server.artifact.CanonicalJson;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

import java.io.*;
import java.nio.file.*;
import java.util.Map;

/**
 * 持久化迁移意图、审批关联、原始包分块和执行进度，支持幂等提交、历史回执及失败后恢复。
 */
@Repository
class TransferImportPlanStore {
    private static final String COLUMNS =
            "id,actor_user_id,approval_request_id,package_digest,review_digest,package_size,plan_json,status,result_json";
    private final JdbcTemplate db;

    /**
     * 为方案、文件分块及执行进度提供数据库访问。
     *
     * @param db 连接当前治理库的 JDBC 操作入口
     */
    TransferImportPlanStore(JdbcTemplate db) {
        this.db = db;
    }

    /**
     * 已封存的一次迁移方案，授权范围和处理决定来自提交时的意图，执行结果用于恢复已完成的步骤。
     *
     * @param id 方案主键
     * @param actor 原始申请账户主键
     * @param approval 关联的审批申请主键
     * @param fileDigest 原始包内容摘要
     * @param reviewDigest 审核时冻结的方案摘要
     * @param size 原包总字节数
     * @param intent 封存的目标、导入选项和资源清单
     * @param status 审批后执行状态
     * @param result 实际落库身份、已完成步骤及失败信息
     */
    record Plan(
            long id,
            long actor,
            Long approval,
            String fileDigest,
            String reviewDigest,
            int size,
            Map<String, Object> intent,
            String status,
            Map<String, Object> result) {}

    /**
     * 按方案主键读取冻结意图及执行结果。
     *
     * @param id 迁移方案主键
     * @param lock 是否为后续写入锁定目标记录
     * @return 存在的方案记录，缺失时抛出异常
     */
    Plan find(long id, boolean lock) {
        return db
                .query(
                        "SELECT "
                                + COLUMNS
                                + " FROM offline_import_plan WHERE id=?"
                                + (lock ? " FOR UPDATE" : ""),
                        (rs, i) ->
                                new Plan(
                                        rs.getLong(1),
                                        rs.getLong(2),
                                        rs.getObject(3, Long.class),
                                        rs.getString(4),
                                        rs.getString(5),
                                        rs.getInt(6),
                                        CanonicalJson.readMap(rs.getString(7)),
                                        rs.getString(8),
                                        rs.getString(9) == null
                                                ? Map.of()
                                                : CanonicalJson.readMap(rs.getString(9))),
                        id)
                .stream()
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("迁移方案不存在"));
    }

    /**
     * 按申请人和允许目标筛选已提交方案，按主键倒序分页。
     *
     * @param userId 申请账户主键
     * @param permittedTargets 由权限服务生成的目标范围 SQL 条件
     * @param number 请求页码
     * @param size 请求每页数量
     * @return 单页至多一百条的申请摘要
     */
    com.baomidou.mybatisplus.extension.plugins.pagination.Page<Map<String,Object>> applicantHistory(
            long userId, String permittedTargets, int number, int size) {
        var page = new com.baomidou.mybatisplus.extension.plugins.pagination.Page<Map<String,Object>>(
                Math.max(1, number), Math.min(100, Math.max(1, size)));
        String source = " FROM offline_import_plan p WHERE p.actor_user_id=? AND p.approval_request_id IS NOT NULL AND (" + permittedTargets + ")";
        long total = java.util.Objects.requireNonNull(db.queryForObject("SELECT COUNT(*)" + source, Long.class, userId));
        page.setTotal(total);
        if (page.offset() < total) {
            page.setRecords(db.queryForList("""
                    SELECT CAST(p.id AS CHAR) AS planId, CAST(p.approval_request_id AS CHAR) AS approvalRequestId,
                           p.status AS planStatus, p.package_digest AS packageDigest, p.package_size AS packageSize,
                           COALESCE(NULLIF(JSON_UNQUOTE(JSON_EXTRACT(p.plan_json,'$.packageName')),'null'),
                                    '历史导入包（未记录名称）') AS packageName, p.create_time AS createTime
                    """ + source + " ORDER BY p.id DESC LIMIT ? OFFSET ?", userId, page.getSize(), page.offset()));
        }
        return page;
    }

    /**
     * 查询同一提交意图是否已有方案记录。
     *
     * @param submission 申请人和包及意图摘要生成的幂等键
     * @return 原方案主键，未提交时为 null
     */
    Long previous(String submission) {
        return db
                .queryForList(
                        "SELECT id FROM offline_import_plan WHERE submission_key=?",
                        Long.class,
                        submission)
                .stream()
                .findFirst()
                .orElse(null);
    }

    /**
     * 按提交键幂等创建方案，登记权限范围、初始化进度并分块存储原始文件。
     *
     * @param submission 提交幂等键
     * @param actor 申请人账户主键
     * @param fileDigest 原始包摘要
     * @param reviewDigest 复核后的方案摘要
     * @param intent 冻结的资源选择、目标与交付设置
     * @param archive 原始迁移文件
     * @return 已保存的迁移方案主键
     * @throws IOException 读取或拆分原文件失败
     */
    long create(
            String submission,
            long actor,
            String fileDigest,
            String reviewDigest,
            Map<String, Object> intent,
            Path archive)
            throws IOException {
        var keys = new GeneratedKeyHolder();
        int size = Math.toIntExact(Files.size(archive));
        if (size <= 0 || size > TransferTaskStore.MAX_SIZE)
            throw new IllegalArgumentException("迁移制品大小超出范围");
        db.update(
                c -> {
                    var stmt =
                            c.prepareStatement(
                                    "INSERT INTO"
                                        + " offline_import_plan(submission_key,actor_user_id,package_digest,review_digest,package_size,plan_json,status)"
                                        + " VALUES(?,?,?,?,?,?,'PENDING') ON DUPLICATE KEY UPDATE"
                                        + " id=LAST_INSERT_ID(id)",
                                    new String[]{"id"});
                    stmt.setString(1, submission);
                    stmt.setLong(2, actor);
                    stmt.setString(3, fileDigest);
                    stmt.setString(4, reviewDigest);
                    stmt.setInt(5, size);
                    stmt.setString(6, CanonicalJson.write(intent));
                    return stmt;
                },
                keys);
        if (keys.getKey() == null) throw new IllegalStateException("迁移方案创建失败");
        long id = keys.getKey().longValue();
        if (find(id, true).approval() != null) return id;
        db.update(
                "INSERT INTO offline_import_plan_progress(plan_id,percent,message) VALUES(?,0,?)",
                id,
                "等待迁移审批");
        for (Object project : (java.util.List<?>) intent.get("targetProjects"))
            db.update(
                    "INSERT INTO offline_import_plan_scope(plan_id,target_project_id) VALUES(?,?)",
                    id,
                    Long.valueOf(project.toString()));
        try (var input = Files.newInputStream(archive)) {
            TransferParts.PLAN.save(db, id, size, input);
        }
        return id;
    }

    /**
     * 在审核摘要未变化时为旧方案补存原始清单。
     *
     * @param plan 已保存的迁移审批方案
     * @param inventory 由原包和已选项恢复的清单
     */
    void saveInventory(Plan plan, java.util.List<Map<String,Object>> inventory) {
        var intent = new java.util.LinkedHashMap<>(plan.intent());
        intent.put("packageEntries",inventory);
        db.update("UPDATE offline_import_plan SET plan_json=? WHERE id=? AND review_digest=?",
                CanonicalJson.write(intent), plan.id(), plan.reviewDigest());
    }

    /**
     * 迁移方案关联的审批结论，供回执详情呈现审核进度。
     *
     * @param status 统一审批的申请状态
     * @param comment 审批人记录的意见
     */
    record Review(String status,String comment) {}

    /**
     * 通过申请主键和方案主键联查迁移审批结果。
     *
     * @param plan 已保存的迁移审批方案
     * @return 关联申请的状态与审核意见
     */
    Review review(Plan plan) {
        return db.queryForObject("SELECT a.status,a.review_comment FROM governance_approval_request a JOIN offline_import_plan p "
                + "ON p.approval_request_id=a.id WHERE p.id=? AND a.id=? AND a.resource_type='TRANSFER_PLAN'",
                (rs,i) -> new Review(rs.getString(1),rs.getString(2)),plan.id(),plan.approval());
    }

    /**
     * 将尚未关联审批的方案绑定到新建申请，重复绑定时报错。
     *
     * @param id 迁移方案主键
     * @param approval 审批申请主键
     */
    void attach(long id, long approval) {
        if (db.update(
                        "UPDATE offline_import_plan SET approval_request_id=? WHERE id=? AND"
                            + " approval_request_id IS NULL",
                        approval,
                        id)
                != 1) throw new IllegalStateException("迁移方案已经提交审批");
    }

    /**
     * 为旧方案补建进度行，已有记录保持原值。
     *
     * @param id 迁移方案主键
     */
    void ensureProgress(long id) {
        db.update(
                "INSERT INTO offline_import_plan_progress(plan_id,percent,message) SELECT id,0,?"
                    + " FROM offline_import_plan WHERE id=? ON DUPLICATE KEY UPDATE"
                    + " plan_id=offline_import_plan_progress.plan_id",
                "等待执行",
                id);
    }

    /**
     * 更新方案执行进度，百分比限制在零至一百，提示内容最多 512 个字符。
     *
     * @param id 迁移方案主键
     * @param percent 当前完成百分比
     * @param message 当前处理阶段说明
     */
    @org.springframework.transaction.annotation.Transactional(
            propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
    public void progress(long id, int percent, String message) {
        db.update(
                "UPDATE offline_import_plan_progress SET percent=?,message=? WHERE plan_id=?",
                Math.min(100, Math.max(0, percent)),
                message.length() > 512 ? message.substring(0, 512) : message,
                id);
    }

    /**
     * 读取最近一次执行进度。
     *
     * @param id 迁移方案主键
     * @return 百分比、提示和刷新时间，无记录时为空
     */
    Map<String, Object> progress(long id) {
        return db
                .queryForList(
                        "SELECT percent,message,update_time AS updateTime FROM"
                            + " offline_import_plan_progress WHERE plan_id=?",
                        id)
                .stream()
                .findFirst()
                .orElse(Map.of());
    }

    /**
     * 持久化当前执行状态和可用于恢复的处理结果。
     *
     * @param id 迁移方案主键
     * @param state 新的执行状态
     * @param result 逐项处理及已完成步骤
     */
    void status(long id, String state, Map<String, Object> result) {
        db.update(
                "UPDATE offline_import_plan SET status=?,result_json=? WHERE id=?",
                state,
                CanonicalJson.write(result),
                id);
    }

    /**
     * 依序将审批文件分块恢复到磁盘，并复核实际文件长度。
     *
     * @param plan 已保存的迁移审批方案
     * @param archive 接收原始 ZIP 的本地目标路径
     * @throws IOException 本地文件写入失败
     */
    void writeFile(Plan plan, Path archive) throws IOException {
        try (var out = Files.newOutputStream(archive)) {
            TransferParts.PLAN.read(db, plan.id(), plan.size(), out);
        }
        if (Files.size(archive) != plan.size()) throw new IllegalStateException("迁移制品长度已变化");
    }
}
