package com.hengshucredit.rule.server.security;

import com.hengshucredit.rule.core.trace.ServiceTrace;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.entity.ConsoleUserProject;
import com.hengshucredit.rule.server.consolelogin.RuleEngineConsoleLoginProperties;
import com.hengshucredit.rule.server.mapper.ConsoleUserProjectMapper;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import java.util.Set;
import java.util.stream.Collectors;

/** 从控制台请求或受控异步任务取得项目范围，区分全局操作与实际项目操作，SDK 业务凭据走独立鉴权。 */
@Service
public class ConsoleProjectAccess {
    private static final String ATTRIBUTE = ConsoleProjectAccess.class.getName();
    private static final ThreadLocal<Scope> ASYNC_SCOPE = new ThreadLocal<>();
    private static final ThreadLocal<Scope> IMPORT_APPLICANT = new ThreadLocal<>();
    @Resource private RuleEngineConsoleLoginProperties properties;
    @Resource private ConsoleUserProjectMapper projects;
    @Resource private ConsolePermissionService permissions;

    /**
     * 优先沿用异步操作身份，管理请求内首次从会话加载范围并缓存。业务执行接口不套用控制台范围。
     *
     * @return 控制台授权范围，无相关上下文时为 null
     */
    public Scope current() {
        Scope async = ASYNC_SCOPE.get();
        if (async != null) return async;
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs)) return null;
        var request = attrs.getRequest();
        String path = request.getRequestURI();
        if (!path.startsWith("/api/rule/") || path.startsWith("/api/rule/sync/")
                || path.startsWith("/api/rule/openapi/") || path.startsWith("/api/rule/runtime/")
                || path.equals("/api/rule/auth/token") || path.equals("/api/rule/log/report")) return null;
        if (!properties.isEnabled()) return new Scope(null, Set.of(), Set.of());
        if (request.getAttribute(ATTRIBUTE) instanceof Scope scope) return scope;
        var session = request.getSession(false);
        Object identity = session == null ? null : session.getAttribute(properties.getSessionUserIdAttribute());
        Long id = identity instanceof Number number ? number.longValue() : null;
        Scope scope = id == null ? new Scope(null, Set.of(), Set.of()) : permissions.scope(id);
        request.setAttribute(ATTRIBUTE, scope);
        return scope;
    }

    /**
     * 要求目标为合法且获授权的项目，未授权时抛出访问拒绝异常。
     *
     * @param projectId 所属项目主键
     */
    public void requireProject(Long projectId) {
        Scope scope = current();
        if (scope != null && !scope.allowsProject(projectId)) {
            throw new ConsoleAccessDeniedException("无权访问该项目");
        }
    }

    /**
     * 按声明作用域校验全局访问开关或目标项目范围。
     *
     * @param resourceScope GLOBAL 表示全局资源，其余按项目核对
     * @param projectId 所属项目主键
     */
    public void requireScope(String resourceScope, Long projectId) {
        if ("GLOBAL".equals(resourceScope)) {
            Scope scope = current();
            if (scope != null && !scope.globalAccessible()) throw new ConsoleAccessDeniedException("无权访问全局内容");
        } else requireProject(projectId);
    }

    /**
     * 在本次实际项目核对操作权限，迁移时还需申请人具备非审批类操作的相同资格。
     *
     * @param permission 目标功能权限编码
     * @param projectId 所属项目主键
     */
    public void requirePermission(String permission, Long projectId) {
        Scope scope = current();
        if (scope != null && !scope.can(permission, projectId)) throw new ConsoleAccessDeniedException("当前项目/全局范围无此操作权限: " + permission);
        Scope applicant = IMPORT_APPLICANT.get();
        if (applicant != null && !permission.endsWith(":approve") && !applicant.can(permission, projectId)) {
            throw new ConsoleAccessDeniedException("迁移申请人缺少目标范围的授权: " + permission);
        }
    }

    /**
     * 新项目尚无可用项目主键时检查全部项目范围下的动作，迁移中同时复核申请人。
     *
     * @param code 要核对的权限编码
     */
    public void requireNewProjectPermission(String code) {
        Scope actor = current();
        Scope applicant = IMPORT_APPLICANT.get();
        if (actor != null && !actor.allowsNewProjectAction(code)
                || applicant != null && !code.endsWith(":approve") && !applicant.allowsNewProjectAction(code))
            throw new ConsoleAccessDeniedException("新建目标项目需要全部项目范围的 " + code);
    }

    /**
     * 每次迁移事务重新读取操作人和申请人授权，仅操作人承担资源审批权限，结束后恢复外层身份。
     *
     * @param <T> 回调返回的数据类型
     * @param userId 持久化的导入申请人账户主键
     * @param action 需要双重核验权限的迁移操作
     * @return 迁移回调产生的结果
     */
    public <T> T withImportApplicant(long userId, java.util.function.Supplier<T> action) {
        Scope actor = current();
        if (actor == null || actor.userId() == null) throw new ConsoleAccessDeniedException("迁移执行缺少操作账户");
        Scope previous = IMPORT_APPLICANT.get();
        Scope previousActor = ASYNC_SCOPE.get();
        var refreshed = permissions.scope(actor.userId());
        var applicant = actor.userId().equals(userId) ? refreshed : permissions.scope(userId);
        ASYNC_SCOPE.set(refreshed);
        IMPORT_APPLICANT.set(applicant);
        try { return action.get(); }
        finally {
            if (previous == null) IMPORT_APPLICANT.remove(); else IMPORT_APPLICANT.set(previous);
            if (previousActor == null) ASYNC_SCOPE.remove(); else ASYNC_SCOPE.set(previousActor);
        }
    }

    /**
     * 获取导入项目文件的归属账户，审批阶段沿用申请人的文件目录。
     *
     * @return 导入申请人主键，缺少已登录账户时拒绝
     */
    public long importApplicantId() {
        Scope applicant = IMPORT_APPLICANT.get();
        if (applicant == null) applicant = current();
        if (applicant == null || applicant.userId() == null || applicant.userId() <= 0)
            throw new ConsoleAccessDeniedException("导入 SFTP 文件需要已登录的控制台账户");
        return applicant.userId();
    }

    /** 同时检查全局可见与可编辑开关，阻止全局只读账户修改业务内容。 */
    public void requireGlobalEditable() {
        Scope scope = current();
        if (scope != null && !(scope.globalAccessible() && scope.globalEditable())) throw new ConsoleAccessDeniedException("当前账户只允许查看全局内容");
    }

    /**
     * 对影响整个节点的操作逐项验证全局和全部项目权限，任一范围不足时拒绝。
     *
     * @param required 执行此操作必须同时具备的权限编码
     */
    public void requireUnrestrictedPermissions(String... required) {
        Scope scope = current();
        if (scope == null) return;
        for (String permission : required) {
            if (!scope.globalCan(permission) || !scope.allProjectPermission(permission)) {
                throw new ConsoleAccessDeniedException("此操作影响当前节点全部项目，需要全局及所有项目的权限: " + permission);
            }
        }
    }

    /**
     * 读取全局运行状态时核对可见范围，受限账户只保留允许公开的状态和计数。
     *
     * @param details 服务实例的完整状态快照
     * @param permission 目标功能权限编码
     * @return 完整详情或已标记受限、移除失败明细的摘要
     */
    public java.util.Map<String, Object> globalStatusSummary(java.util.Map<String, Object> details, String permission) {
        Scope scope = current();
        if (scope == null || scope.globalCan(permission) && scope.allProjectPermission(permission)) return details;
        java.util.Map<String, Object> summary = new java.util.LinkedHashMap<>();
        for (String key : java.util.List.of("state", "targetCount", "preparedCount", "successCount", "failureCount", "cpuFallbackCount")) {
            if (details.containsKey(key)) summary.put(key, details.get(key));
        }
        summary.put("detailsRestricted", true);
        summary.put("failures", java.util.List.of());
        return summary;
    }

    /**
     * 提交后台工作前捕获当前请求范围，在线程退出时恢复原权限上下文。
     *
     * @param action 需要继承当前范围的无返回值任务
     * @return 可交给执行器的任务，无范围时返回原任务
     */
    public Runnable wrap(Runnable action) {
        Scope captured = current();
        if (captured == null) return ServiceTrace.wrap(action);
        return ServiceTrace.wrap(() -> {
            Scope previous = ASYNC_SCOPE.get();
            ASYNC_SCOPE.set(permissions == null || captured.userId() == null ? captured : permissions.scope(captured.userId()));
            try { action.run(); }
            finally { if (previous == null) ASYNC_SCOPE.remove(); else ASYNC_SCOPE.set(previous); }
        });
    }

    /**
     * 后台发布按持久化审批决定中的账户主键重新加载权限，结束后恢复原上下文。
     *
     * @param <T> 回调结果类型
     * @param accountId 已记录的审批人账户主键
     * @param action 依赖当前审核权限的后台操作
     * @return 以当前审批人权限运行后的结果
     */
    public <T> T withRecordedReviewer(long accountId, java.util.function.Supplier<T> action) {
        Scope previous = ASYNC_SCOPE.get();
        ASYNC_SCOPE.set(permissions.scope(accountId));
        try { return action.get(); }
        finally { if (previous == null) ASYNC_SCOPE.remove(); else ASYNC_SCOPE.set(previous); }
    }

    /**
     * Run a server-side bridge operation under a freshly loaded console account
     * scope. The bridge caller supplies only a short-lived server token and
     * never controls the account identity used for the permission checks.
     */
    public <T> T withUser(long accountId, java.util.function.Supplier<T> action) {
        if (accountId <= 0) throw new ConsoleAccessDeniedException("无效的控制台账户");
        Scope previous = ASYNC_SCOPE.get();
        ASYNC_SCOPE.set(permissions.scope(accountId));
        try { return action.get(); }
        finally { if (previous == null) ASYNC_SCOPE.remove(); else ASYNC_SCOPE.set(previous); }
    }

    /**
     * 在提交带结果的异步调用前捕获授权范围，执行完毕恢复工作线程原身份。
     *
     * @param <T> 任务的返回类型
     * @param action 需要继承请求范围的可调用任务
     * @return 保留原返回值与异常的包装任务
     */
    public <T> java.util.concurrent.Callable<T> wrap(java.util.concurrent.Callable<T> action) {
        Scope captured = current();
        if (captured == null) return ServiceTrace.wrap(action);
        return ServiceTrace.wrap(() -> {
            Scope previous = ASYNC_SCOPE.get();
            ASYNC_SCOPE.set(permissions == null || captured.userId() == null ? captured : permissions.scope(captured.userId()));
            try { return action.call(); }
            finally { if (previous == null) ASYNC_SCOPE.remove(); else ASYNC_SCOPE.set(previous); }
        });
    }

    /**
     * 将新建项目授予当前账户并更新请求或异步任务中的范围，避免继续使用旧清单。
     *
     * @param projectId 所属项目主键
     */
    public void grantCreatedProject(Long projectId) {
        Scope scope = current();
        if (scope == null || scope.userId() == null) return;
        var grant = new ConsoleUserProject();
        grant.setUserId(scope.userId()); grant.setProjectId(projectId);
        projects.insert(grant);
        var ids = new java.util.LinkedHashSet<>(scope.projectIds()); ids.add(projectId);
        Scope updated = new Scope(scope.userId(), ids, scope.permissions(), scope.allProjects(), scope.globalAccessible(), scope.globalEditable(), scope.projectOverrides());
        if (ASYNC_SCOPE.get() != null) ASYNC_SCOPE.set(updated);
        else if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs) attrs.getRequest().setAttribute(ATTRIBUTE, updated);
    }

    /**
     * 单次授权判断的账户范围，分别记录默认权限、全局读写开关、项目清单及局部权限例外。
     *
     * @param userId 控制台账户主键
     * @param projectIds 显式授权的项目主键集合
     * @param permissions 账户默认权限集合
     * @param allProjects 是否允许访问全部项目
     * @param globalAccessible 是否允许访问全局内容
     * @param globalEditable 是否允许编辑全局内容
     * @param projectOverrides 按项目和权限编码记录的允许或拒绝例外
     */
    public record Scope(Long userId, Set<Long> projectIds, Set<String> permissions, boolean allProjects,
                        boolean globalAccessible, boolean globalEditable, java.util.Map<Long, java.util.Map<String, String>> projectOverrides) {
        /**
         * 兼容只区分全局编辑能力的旧调用，默认允许访问全局内容。
         *
         * @param userId 控制台账户主键
         * @param projectIds 显式授权的项目主键集合
         * @param permissions 账户默认权限集合
         * @param allProjects 是否允许访问全部项目
         * @param globalEditable 是否允许编辑全局内容
         * @param projectOverrides 按项目和权限编码记录的允许或拒绝例外
         */
        public Scope(Long userId, Set<Long> projectIds, Set<String> permissions, boolean allProjects,
                     boolean globalEditable, java.util.Map<Long, java.util.Map<String, String>> projectOverrides) {
            this(userId, projectIds, permissions, allProjects, true, globalEditable, projectOverrides);
        }
        /**
         * 按指定项目清单构建受限范围，初始不含逐项目权限例外。
         *
         * @param userId 控制台账户主键
         * @param projectIds 显式授权的项目主键集合
         * @param permissions 账户默认权限集合
         */
        public Scope(Long userId, Set<Long> projectIds, Set<String> permissions) { this(userId, projectIds, permissions, false, true, java.util.Map.of()); }
        /**
         * 复制授权集合和项目覆盖，建立后续请求判断使用的范围快照。
         *
         * @param userId 控制台账户主键
         * @param projectIds 显式授权的项目主键集合
         * @param permissions 账户默认权限集合
         * @param allProjects 是否允许访问全部项目
         * @param globalAccessible 是否允许访问全局内容
         * @param globalEditable 是否允许编辑全局内容
         * @param projectOverrides 按项目和权限编码记录的允许或拒绝例外
         */
        public Scope {
            projectIds = Set.copyOf(projectIds); permissions = Set.copyOf(permissions);
            var overrides = new java.util.LinkedHashMap<Long, java.util.Map<String, String>>();
            projectOverrides.forEach((key, value) -> overrides.put(key, java.util.Map.copyOf(value)));
            projectOverrides = java.util.Map.copyOf(overrides);
        }
        /**
         * 检查项目本身是否落在授权清单或全部项目范围内。
         *
         * @param id 待核验的实际项目主键
         * @return 主键为正且允许访问时为 true
         */
        public boolean allowsProject(Long id) { return id != null && id > 0 && (allProjects || projectIds.contains(id)); }
        /**
         * 检查默认权限、全局可见和编辑开关。原生函数及 Python 代码等能力还要求全项目和账户、角色管理授权。
         *
         * @param code 要核对的权限编码
         * @return 当前账户可在全局范围执行相应操作时为 true
         */
        public boolean globalCan(String code) {
            if (code == null) return false;
            if ("transfer:overwrite".equals(code) && !globalCan("transfer:import")) return false;
            if (code.startsWith("account:") || code.startsWith("role:")) return permissions.contains(code);
            if (!globalAccessible) return false;
            if ("transfer:view".equals(code)) {
                return permissions.contains(code) || globalCan("transfer:import") || globalCan("transfer:export");
            }
            if (code != null && code.startsWith("institution-auth:")) return permissions.contains(code) && (code.endsWith(":view") || globalEditable);
            if (code != null && code.startsWith("system:")) return permissions.contains(code)
                    && (code.equals("system:view") || code.equals("system:audit") || globalEditable);
            if ("function:native".equals(code) || "model:python-code".equals(code)) return allProjects && globalEditable && permissions.contains(code)
                    && permissions.contains("account:manage") && permissions.contains("role:manage");
            return permissions.contains(code) && (globalEditable || !isContentMutation(code));
        }
        /**
         * 核对全部项目访问、默认授权及各项目拒绝例外。
         *
         * @param code 要核对的权限编码
         * @return 所有项目都具备所需权限时为 true
         */
        public boolean allProjectPermission(String code) {
            if ("transfer:overwrite".equals(code) && !allProjectPermission("transfer:import")) return false;
            return allProjects && permissions.contains(code) && projectOverrides.values().stream().noneMatch(value -> "DENY".equals(value.get(code)));
        }
        /**
         * 对项目能力先核对目标范围，再应用项目例外和默认授权。全局专属能力只走全局判断。
         *
         * @param code 要核对的权限编码
         * @param projectId 所属项目主键
         * @return 指定项目或全局范围内获准时为 true
         */
        public boolean can(String code, Long projectId) {
            if ("transfer:overwrite".equals(code) && !can("transfer:import", projectId)) return false;
            if (!isProjectPermission(code)) return globalCan(code);
            if (projectId == null || projectId <= 0) return globalCan(code);
            if (!allowsProject(projectId)) return false;
            if ("transfer:view".equals(code) && (can("transfer:import", projectId) || can("transfer:export", projectId))) return true;
            String effect = projectOverrides.getOrDefault(projectId, java.util.Map.of()).get(code);
            return "ALLOW".equals(effect) || (!"DENY".equals(effect) && permissions.contains(code));
        }
        /**
         * 判断入口权限在任意可用范围能否成立，不能替代具体资源的项目校验。
         *
         * @param code 要核对的权限编码
         * @return 在全局或至少一个可用项目具备权限时为 true
         */
        public boolean can(String code) {
            if ("transfer:overwrite".equals(code)) {
                if (globalCan(code) || allProjects && permissions.contains(code) && permissions.contains("transfer:import")) return true;
                return java.util.stream.Stream.concat(projectIds.stream(), projectOverrides.keySet().stream()).anyMatch(id -> can(code, id));
            }
            if (!isProjectPermission(code)) return globalCan(code);
            if ("transfer:view".equals(code) && (can("transfer:import") || can("transfer:export"))) return true;
            if (globalCan(code) || (allProjects && permissions.contains(code))) return true;
            return projectIds.stream().anyMatch(id -> can(code, id)) || (allProjects && projectOverrides.keySet().stream().anyMatch(id -> can(code, id)));
        }
        /**
         * 合并默认权限与例外中出现的编码，移除在任何范围都不可用的项。
         *
         * @return 供会话和菜单展示的只读权限清单
         */
        public Set<String> availablePermissions() {
            var codes = new java.util.LinkedHashSet<>(permissions);
            projectOverrides.values().forEach(value -> codes.addAll(value.keySet()));
            if (can("transfer:view")) codes.add("transfer:view");
            codes.removeIf(code -> !can(code));
            return Set.copyOf(codes);
        }
        /**
         * 判断尚未建成的目标项目可否执行指定动作，不使用现有项目的局部授权。
         *
         * @param code 要核对的权限编码
         * @return 全部项目范围和默认权限满足本次操作时为 true
         */
        public boolean allowsNewProjectAction(String code) {
            if ("transfer:overwrite".equals(code) && !permissions.contains("transfer:import")) return false;
            return allProjects && (permissions.contains(code) || "transfer:view".equals(code)
                    && (permissions.contains("transfer:import") || permissions.contains("transfer:export")));
        }
        /**
         * 将内部项目主键按数值排序并拼接成范围过滤列表。
         *
         * @return 供 SQL IN 使用的主键文本，空清单返回 NULL
         */
        public String projectSql() { return projectIds.isEmpty() ? "NULL" : projectIds.stream().sorted().map(String::valueOf).collect(Collectors.joining(",")); }
    }

    /**
     * 排除账户、角色、系统、机构及受限原生执行权限等全局专属能力。
     *
     * @param code 要核对的权限编码
     * @return 该权限允许按单个项目覆盖时为 true
     */
    public static boolean isProjectPermission(String code) {
        if (code == null) return false;
        if (code.startsWith("builtin-")) return Set.of("builtin-sftp:upload", "builtin-sftp:download", "builtin-sftp:logs").contains(code);
        return !(code.startsWith("account:") || code.startsWith("role:") || code.startsWith("system:")
                || code.startsWith("institution-auth:") || code.equals("function:native") || code.equals("model:python-code"));
    }

    /**
     * 区分修改业务内容与读取行为，用于执行全局只读限制。
     *
     * @param code 要核对的权限编码
     * @return 该操作会改变受控内容时为 true
     */
    public static boolean isContentMutation(String code) {
        if (code == null) return false;
        if (code.startsWith("project-auth:")) return !code.endsWith(":view") && !code.endsWith(":logs");
        return code.endsWith(":create") || code.endsWith(":edit") || code.endsWith(":delete")
                || code.endsWith(":upload") || code.endsWith(":approve") || code.endsWith(":submit")
                || Set.of("model:replace", "ledger:manage", "transfer:import", "transfer:overwrite", "rule:deploy", "billing:send", "billing:fund").contains(code);
    }
}
