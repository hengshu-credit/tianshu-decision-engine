package com.hengshucredit.rule.server.ledger;

import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.model.PlatformException;
import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.security.ConsoleDataWriteInterceptor;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.service.ConsoleOperatorResolver;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.util.Map;
import java.util.Objects;

/** 按稳定账户主键、内容范围与项目权限判断台账可见性和写入权，私有草稿还须检查目标范围。 */
@Service
public class LedgerAccess {
    private final ConsoleProjectAccess access;
    private final ConsoleDataWriteInterceptor writes;
    private final ConsoleOperatorResolver operator;
    private final JdbcTemplate jdbc;
    /**
     * 接入当前会话、行级写入策略和操作者查询。
     *
     * @param access 控制台项目权限服务
     * @param writes 行级写权限校验器
     * @param operator 操作者名称解析器
     * @param jdbc 查询和写入业务库的JDBC模板
     */
    public LedgerAccess(ConsoleProjectAccess access, ConsoleDataWriteInterceptor writes, ConsoleOperatorResolver operator, JdbcTemplate jdbc) {
        this.access = access; this.writes = writes; this.operator = operator; this.jdbc = jdbc;
    }
    /**
     * 在读取个人资源或保存所有者前确认登录身份。
     *
     * @return 当前控制台账户的正整数主键
     */
    public long userId() {
        var scope = access.current();
        if (scope == null || scope.userId() == null || scope.userId() <= 0) throw new ConsoleAccessDeniedException("台账记录需要登录控制台账户");
        return scope.userId();
    }
    /**
     * 记录发布或编辑操作前核实身份并解析显示名称。
     *
     * @return 当前操作者名称
     */
    public String actor() { userId(); return operator.resolve(); }
    /** 进入台账只读功能前检查登录状态及查看权限。 */
    public void requireRead() { userId(); if (!access.current().can("ledger:view")) throw new ConsoleAccessDeniedException("无台账查看权限"); }
    /**
     * 为类型维护界面判断是否同时拥有全局编辑和管理权限。
     *
     * @return 是否可维护全局类型字典
     */
    public boolean canManageTypes() { return access.current() != null && access.current().globalEditable() && access.current().can("ledger:manage", null); }
    /** 新增、修改或删除事件类型前强制检查全局管理资格。 */
    public void requireTypeManagement() { userId(); if (!canManageTypes()) throw new ConsoleAccessDeniedException("维护事件类型需要全局台账管理权限"); }
    /** 在保存内容前要求已登录且有台账编辑权限。 */
    public void requireWrite() { userId(); if (!access.current().can("ledger:edit")) throw new ConsoleAccessDeniedException("无台账编辑权限"); }
    /**
     * 校验拟发布的全局或项目范围及对应写入权，项目目标须实际存在。
     *
     * @param scope 目标范围GLOBAL或PROJECT
     * @param projectId 目标项目主键，全局内容不得指定正数项目
     */
    public void requireTarget(String scope, Long projectId) {
        userId();
        if (!"GLOBAL".equals(scope) && !"PROJECT".equals(scope)) throw new IllegalArgumentException("请选择全局或具体项目");
        if ("GLOBAL".equals(scope)) {
            if (projectId != null && projectId > 0) throw new IllegalArgumentException("全局内容不能指定项目");
            access.requireGlobalEditable(); access.requirePermission("ledger:edit", null);
        } else {
            if (projectId == null || projectId <= 0) throw new IllegalArgumentException("请选择所属项目");
            access.requirePermission("ledger:edit", projectId);
            if (jdbc.queryForObject("SELECT COUNT(*) FROM rule_project WHERE id = ?", Long.class, projectId) != 1) throw new IllegalArgumentException("项目不存在");
        }
    }
    /**
     * 按所有者、管理授权和草稿范围判断当前记录是否可编辑。
     *
     * @param row 含归属和草稿状态的台账记录
     * @return 当前用户是否具备维护此记录的权限
     */
    public boolean canEdit(Map<String, Object> row) {
        long user = userId();
        var scope = access.current();
        boolean owner = number(row.get("owner_user_id")) == user;
        if ("PRIVATE".equals(row.get("scope"))) return owner && scope.can("ledger:edit") && draftScope(row, "ledger:edit");
        Long project = "GLOBAL".equals(row.get("scope")) ? null : number(row.get("project_id"));
        return scope.can("ledger:edit", project) && (owner || scope.can("ledger:manage", project))
                && (number(row.get("has_draft")) == 0 || number(row.get("draft_user_id")) != user || draftScope(row, "ledger:edit"));
    }
    /**
     * 写入前同时验证内容维护资格及目标行的数据权限。
     *
     * @param table 待操作的台账业务表
     * @param row 含归属和草稿状态的台账记录
     */
    public void requireEdit(String table, Map<String, Object> row) {
        if (!canEdit(row)) throw new ConsoleAccessDeniedException("只允许维护本人或获管理授权的台账内容");
        writes.requireRow(table, row.get("id"));
    }
    /**
     * 禁止读取或覆盖其他人的草稿，已有草稿也须保留对目标范围的查看权。
     *
     * @param row 含归属和草稿状态的台账记录
     */
    public void requireDraft(Map<String, Object> row) {
        if (number(row.get("has_draft")) != 0 && number(row.get("draft_user_id")) != userId()) {
            throw new ConsoleAccessDeniedException("该文章存在其他作者的私有草稿，不能读取或覆盖");
        }
        if (number(row.get("has_draft")) != 0 && !canReadDraft(row)) throw new ConsoleAccessDeniedException("当前账户已无权查看草稿的目标范围");
    }
    /**
     * 展示私有草稿前检查本人身份和当前授权。
     *
     * @param row 含归属和草稿状态的台账记录
     * @return 账户是否仍可读取该草稿
     */
    public boolean canReadDraft(Map<String, Object> row) { return number(row.get("draft_user_id")) == userId() && draftScope(row, "ledger:view"); }
    /**
     * 按草稿拟发布范围核验指定操作的权限。
     *
     * @param row 含归属和草稿状态的台账记录
     * @param permission 待核验的台账权限码
     * @return 该范围是否允许本次操作
     */
    private boolean draftScope(Map<String, Object> row, String permission) {
        Object scope = row.get("draft_scope");
        if (scope == null || "PRIVATE".equals(scope)) return true;
        return access.current().can(permission, "PROJECT".equals(scope) ? number(row.get("draft_project_id")) : null);
    }
    /**
     * 写入前比较读取时与数据库的锁版本，版本缺失或变化时报告冲突。
     *
     * @param row 包含lock_version的数据库记录
     * @param expected 编辑时取得的旧版本号
     */
    public static void version(Map<String, Object> row, Long expected) {
        if (expected == null || !Objects.equals(number(row.get("lock_version")), expected)) {
            throw new PlatformException(PlatformCode.RESOURCE_CONFLICT, "内容已变更，请重新加载后再保存");
        }
    }
    /**
     * 提取台账查询中的数值型标识或状态。
     *
     * @param value 数据库原始字段
     * @return 长整型数值，缺失或非数字时为零
     */
    public static long number(Object value) { return value instanceof Number n ? n.longValue() : 0L; }
}
