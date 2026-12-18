package com.hengshucredit.rule.server.audit;

import com.hengshucredit.rule.model.ApiResponse;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.hengshucredit.rule.model.entity.ConsoleOperationLog;
import com.hengshucredit.rule.server.security.ConsoleAccessGuard;
import com.hengshucredit.rule.server.security.RequirePermission;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.*;
import java.time.LocalDateTime;
import java.util.Set;

/** 提供控制台操作日志查询和页面活动上报。查看日志需要 account:audit，活动上报按页面模块和资源校验权限。 */
@RestController
@RequestMapping("/api/rule/console")
@RequiredArgsConstructor
public class ConsoleOperationLogController {
    private final ConsoleOperationLogService logs;
    private final ConsoleAccessGuard access;

    /**
     * 按操作者、动作和进入时间筛选可见操作记录。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @param username 操作账户名称片段
     * @param module 控制台模块编码
     * @param action 业务动作编码
     * @param outcome 成功、失败或权限拒绝等结果
     * @param keyword 在对象、请求路径、页面和摘要中搜索的文字
     * @param startTime 首次进入时间下限，含该时刻
     * @param endTime 首次进入时间上限，含该时刻
     * @return 按进入时间倒序排列的日志摘要页
     */
    @GetMapping("/operation-logs")
    @RequirePermission("account:audit")
    public ApiResponse<IPage<ConsoleOperationLog>> page(
            @RequestParam(defaultValue = "1") int pageNum, @RequestParam(defaultValue = "20") int pageSize,
            @RequestParam(required = false) String username, @RequestParam(required = false) String module,
            @RequestParam(required = false) String action, @RequestParam(required = false) String outcome,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime startTime,
            @RequestParam(required = false) @DateTimeFormat(pattern = "yyyy-MM-dd HH:mm:ss") LocalDateTime endTime) {
        return ApiResponse.ok(logs.page(pageNum, pageSize, username, module, action, outcome, keyword, startTime, endTime));
    }

    /**
     * 按日志主键查看一次操作或连续相同操作合并后的区间。
     *
     * @param id 操作日志主键
     * @return 该记录的审计详情，日志不存在时报告错误
     */
    @GetMapping("/operation-logs/{id}")
    @RequirePermission("account:audit")
    public ApiResponse<ConsoleOperationLog> detail(@PathVariable Long id) { return ApiResponse.ok(logs.detail(id)); }

    /**
     * 校验页面和资源访问权限，将页面访问或字段交互登记在当前审计状态，交给过滤器写入。
     *
     * @param activity 前端上报的页面或字段操作
     * @param request 携带当前审计状态的请求
     * @return 受理成功的空响应
     */
    @PostMapping("/activity")
    @RequirePermission("")
    public ApiResponse<Void> activity(@RequestBody Activity activity, HttpServletRequest request) {
        if (activity == null || !Set.of("PAGE_VIEW", "FIELD_VIEW", "FIELD_SELECT").contains(activity.action())) throw new IllegalArgumentException("不支持的操作事件");
        String page = ConsoleOperationAuditFilter.pagePath(activity.pagePath());
        if (page == null) throw new IllegalArgumentException("页面路径无效");
        ConsoleOperationPage location = ConsoleOperationPage.resolve(page);
        if (location == null) throw new IllegalArgumentException("不支持的页面");
        String module = location.module();
        if ("account".equals(module)) {
            if (!access.can("account:view") && !access.can("role:view") && !access.can("role:manage") && !access.can("account:audit")) access.require("account:view");
        } else if ("ai".equals(module)) {
            access.require("account:ai-use");
        } else if ("field".equals(module)) {
            access.requireAny("variable:view","builtin-variable:view","constant:view","builtin-constant:view",
                    "object:view","builtin-object:view","validation:view","builtin-validation:view","mock:view","builtin-mock:view");
        } else if ("function".equals(module)) {
            access.requireAny("function:view","builtin-function:view");
        } else if ("sftp".equals(module)) {
            if (page.split("\\?", 2)[0].equals("/sftp/logs")) access.requireAny("sftp:logs","builtin-sftp:logs");
            else access.requireAny("sftp:view", "builtin-sftp:view", "sftp:logs", "builtin-sftp:logs", "system:sftp-accounts", "system:sftp-policy", "system:sftp-unblock");
        } else if ("project".equals(module) && page.split("\\?", 2)[0].equals("/project")) {
            access.requireAny("project:view", "institution-auth:view");
        } else if (!"dashboard".equals(module)) access.require(module + ":view");
        if (!"PAGE_VIEW".equals(activity.action())) access.requireResource(activity.resourceType(), "view");
        var state = ConsoleOperationAudit.state(request);
        if (state != null) {
            state.log.setAction(activity.action()); state.log.setModule(module); state.log.setPagePath(page);
            if ("PAGE_VIEW".equals(activity.action())) {
                // 对象由路由中的 ID 确认，名称由服务端读取；页面标题不冒充资源名称。
                state.page = location;
                if (activity.name() != null && activity.name().startsWith("页签 · ")) state.tab = ConsoleOperationAudit.limit(activity.name().substring(5).strip(), 40);
            } else {
                state.log.setTargetType(ConsoleOperationAudit.limit(activity.resourceType(), 64));
                state.log.setTargetId(ConsoleOperationAudit.limit(activity.resourceId(), 128));
                state.log.setTargetName(ConsoleOperationAudit.limit(activity.name(), 255));
                if (activity.version() != null && activity.version().matches("[A-Za-z0-9_.: -]{1,64}")) state.log.setTargetVersion(activity.version());
            }
        }
        return ApiResponse.ok();
    }

    /**
     * 前端可上报的页面访问和字段操作。资源由页面路由或字段引用确定，不接收操作者身份。
     *
     * @param action PAGE_VIEW、FIELD_VIEW 或 FIELD_SELECT
     * @param pagePath 控制台相对页面路径
     * @param resourceType 字段操作对应的资源类型
     * @param resourceId 字段操作目标主键
     * @param name 字段展示名或页签说明
     * @param version 可选的资源版本标识
     */
    public record Activity(String action, String pagePath, String resourceType, String resourceId, String name, String version) { }
}
