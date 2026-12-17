package com.hengshucredit.rule.server.audit;

import com.hengshucredit.rule.model.ApiResponse;

import com.hengshucredit.rule.model.entity.ConsoleOperationLog;
import com.hengshucredit.rule.server.system.SystemSettingChanges;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import java.util.Map;

/** 在控制台请求通过鉴权后采集对象身份，响应返回时补充结果，最后由过滤器统一写入审计日志。 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ConsoleOperationAudit implements HandlerInterceptor {
    static final String STATE = ConsoleOperationAudit.class.getName();
    private static final int SUMMARY_LIMIT = 160;
    private final OperationLogMetadataResolver metadata;

    /** 单次请求共享的审计信息，记录开始时刻、授权结果、目标页面和审批进展。 */
    static class State {
        final ConsoleOperationLog log = new ConsoleOperationLog();
        final long started = System.nanoTime();
        boolean authorized;
        boolean executionFailed;
        ConsoleOperationPage page;
        String tab;
        String governanceAction;
        String approvalId;
        boolean deletionApproval;
    }

    /**
     * 标记已进入控制器的请求并读取可用元信息。删除前提前补齐对象名称及版本。
     *
     * @param request 携带本次审计状态的控制台请求
     * @param response 交给控制器处理的响应
     * @param handler 当前匹配的处理器，仅方法处理器参与采集
     * @return 始终放行，访问权限由前置鉴权链负责
     */
    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        State state = state(request);
        if (state == null || !(handler instanceof HandlerMethod)) return true;
        state.authorized = true;
        capture(request, null);
        if ("DELETE".equals(state.log.getAction())) completeMetadata(state.log);
        return true;
    }

    /**
     * 根据已授权请求的路径和固定属性区分新增、覆盖及治理动作，只提取元信息，不保存正文。
     *
     * @param request 携带本次审计状态的控制台请求
     * @param body 反序列化后的业务对象，尚未读取时传 null
     */
    public void capture(HttpServletRequest request, Object body) {
        State state = state(request);
        if (state == null || !state.authorized) return;
        if (body != null && "POST".equals(request.getMethod()) && request.getRequestURI().matches("/api/rule/console/(accounts|roles)")) {
            state.log.setAction(OperationLogMetadataResolver.property(body, "id") == null ? "CREATE" : "UPDATE");
        }
        if (body != null && request.getRequestURI().equals("/api/rule/definition/save")) {
            state.log.setAction(OperationLogMetadataResolver.property(body, "id") == null ? "CREATE" : "UPDATE");
        }
        if (body != null && request.getRequestURI().endsWith("/designer/drafts")) {
            state.log.setAction("OVERWRITE".equals(OperationLogMetadataResolver.property(body, "saveMode")) ? "UPDATE" : "CREATE");
        }
        if (request.getRequestURI().equals("/api/rule/governance/drafts")) {
            state.governanceAction = governanceAction(body);
            if (state.governanceAction != null) state.log.setAction(state.governanceAction);
        }
        // 请求仅用于提取固定元信息，不保存或序列化请求参数及正文。
        metadata.request(state.log, request, body);
    }

    /**
     * 从统一响应读取 HTTP 状态并补充已授权对象的信息，同时识别调试失败与待审批删除。
     *
     * @param request 携带本次审计状态的控制台请求
     * @param response 即将返回的响应对象，允许为空
     */
    public void result(HttpServletRequest request, Object response) {
        State state = state(request);
        if (state == null) return;
        Object data = null;
        if (response instanceof ApiResponse<?> body) { state.log.setResultCode(body.status().httpStatus()); data = body.getData(); }

        if (!state.authorized || data == null) return;
        if (java.util.Set.of("EXECUTE", "DEBUG").contains(state.log.getAction()) &&
                (Boolean.FALSE.equals(OperationLogMetadataResolver.property(data, "success")) ||
                 Boolean.FALSE.equals(OperationLogMetadataResolver.property(OperationLogMetadataResolver.property(data, "execution"), "success")))) state.executionFailed = true;
        if (state.log.getResultCode() != null && state.log.getResultCode() >= 400) return;
        Object approvalId = OperationLogMetadataResolver.property(data, "approvalRequestId");
        if (approvalId != null && approvalId.toString().matches("[0-9]{1,19}")) state.approvalId = approvalId.toString();
        state.deletionApproval = "DELETE".equals(state.log.getAction()) && Boolean.FALSE.equals(OperationLogMetadataResolver.property(data, "deleted")) && state.approvalId != null;
        if (data instanceof com.hengshucredit.rule.server.governance.GovernanceRequestView view) {
            state.governanceAction = governanceAction(data);
            if ("SYSTEM_SETTING".equals(view.resourceType())) {
                if (view.id() != null) state.approvalId = view.id().toString();
                if ("APPROVE".equals(state.log.getAction()) && !"APPROVED".equals(view.status())) state.executionFailed = true;
            }
        }
        metadata.describe(state.log, data);
    }

    /**
     * 请求结束后补齐目标和页面信息，生成限长摘要。被拒绝的操作跳过额外的对象查询。
     *
     * @param request 携带本次审计状态的控制台请求
     */
    public void finish(HttpServletRequest request) {
        State state = state(request);
        if (state == null) return;
        if (!state.authorized) metadata.request(state.log, request, null);
        if (state.page != null) metadata.page(state.log, state.page);
        if (state.authorized && !"DENIED".equals(state.log.getOutcome())) completeMetadata(state.log);
        String setting = "SYSTEM_SETTING".equals(state.log.getTargetType()) ? settingSummary(request, state) : null;
        state.log.setChangeSummary(limit(setting != null ? setting : summary(state), SUMMARY_LIMIT));
    }

    /**
     * 按系统配置的操作路径和审批结果生成摘要，成功时可补充变更内容。
     *
     * @param request 携带本次审计状态的控制台请求
     * @param state 请求期间累积的审计上下文
     * @return 配置变更摘要，未识别的操作返回 null 以便使用通用摘要
     */
    private String settingSummary(HttpServletRequest request, State state) {
        var record = state.log;
        boolean success = "SUCCESS".equals(record.getOutcome());
        String action = switch (record.getRequestPath()) {
            case "/api/rule/system/settings/mail/test" -> "发送测试邮件";
            case "/api/rule/system/settings/assets" -> "上传图片";
            case "/api/rule/system/settings/fonts" -> "上传字体文件";
            case "/api/rule/system/settings/brand" -> "保存配置";
            case "/api/rule/governance/drafts" -> "保存草稿";
            default -> switch (record.getAction()) {
                case "SUBMIT" -> "提交审批";
                case "APPROVE" -> success ? "审批通过并生效" : "审批未生效";
                case "REJECT" -> "驳回审批";
                case "CANCEL" -> "撤销申请";
                case "UPDATE" -> record.getRequestPath().endsWith("/draft") ? "保存草稿" : null;
                default -> null;
            };
        };
        if (action == null) return null;
        if (state.approvalId != null) action += " · 申请单 #" + state.approvalId;
        return success ? SystemSettingChanges.summary(request, record.getTargetId(), action, SUMMARY_LIMIT) : action;
    }

    /**
     * 尝试补全目标名称和版本，读取失败时只记录警告，保留已采集内容。
     *
     * @param record 正在构建的操作日志，原地补齐缺失字段
     */
    private void completeMetadata(ConsoleOperationLog record) {
        try { metadata.complete(record); }
        catch (RuntimeException error) { log.warn("操作日志读取对象元信息失败: {}", record.getRequestPath(), error); }
    }

    /**
     * 读取治理申请中允许记录的业务动作。
     *
     * @param body 请求或响应中带 action 属性的对象
     * @return 白名单中的操作编码，缺失或不支持时为空
     */
    private String governanceAction(Object body) {
        String value = java.util.Objects.toString(OperationLogMetadataResolver.property(body, "action"), "");
        return java.util.Set.of("CREATE", "UPDATE", "DELETE", "ENABLE", "DISABLE", "RESTORE").contains(value) ? value : null;
    }

    /**
     * 将模块、操作、目标、版本与审批结果组织为控制台可读的变更说明。
     *
     * @param state 请求期间累积的审计上下文
     * @return 供写入日志前截取的操作摘要
     */
    private String summary(State state) {
        ConsoleOperationLog record = state.log;
        String path = record.getRequestPath();
        String type = record.getTargetType();
        String object = type == null ? "" : switch (type) {
            case "RULE", "RULE_REVISION" -> "规则";
            case "CONSOLE_USER" -> "账户";
            case "CONSOLE_ROLE" -> "角色";
            case "SYSTEM_SETTING" -> "系统配置";
            case "DATA_OBJECT" -> "数据对象";
            case "VARIABLE" -> "变量";
            case "RULE_INPUT_FIELD" -> "规则输入字段";
            case "RULE_OUTPUT_FIELD" -> "规则输出字段";
            case "MODEL_INPUT_FIELD" -> "模型输入字段";
            case "MODEL_OUTPUT_FIELD", "MODEL_OUTPUT" -> "模型输出字段";
            case "DATA_OBJECT_FIELD", "DATA_FIELD" -> "对象字段";
            case "EXTERNAL_API" -> "外数 API";
            case "LEDGER_ARTICLE" -> "台账文章";
            case "LEDGER_PROJECT" -> "台账所属项目";
            case "APPROVAL_REQUEST" -> "审批申请";
            default -> "";
        };
        if (object.isEmpty()) object = Map.ofEntries(
                Map.entry("project", "项目"), Map.entry("rule", "规则"), Map.entry("field", "变量或数据对象"),
                Map.entry("list", "名单"), Map.entry("model", "模型"), Map.entry("function", "函数"),
                Map.entry("database", "数据库配置"), Map.entry("datasource", "外数配置"), Map.entry("experiment", "分流实验"),
                Map.entry("billing", "账单"), Map.entry("approval", "审批申请"), Map.entry("account", "账户或角色"), Map.entry("ledger", "台账"),
                Map.entry("transfer", "迁移配置"), Map.entry("log", "执行日志"), Map.entry("lineage", "血缘"), Map.entry("dashboard", "看板"))
                .getOrDefault(record.getModule(), "对象");
        ConsoleOperationPage page = ConsoleOperationPage.resolve(record.getPagePath());
        String subject = record.getTargetName() == null ? object : object + "「" + limit(record.getTargetName(), 48) + "」";
        if (record.getTargetId() != null) subject += " #" + limit(record.getTargetId(), 32);
        if (record.getTargetVersion() != null) subject += "（" + limit(record.getTargetVersion(), 40) + "）";
        if ("PAGE_VIEW".equals(record.getAction()) && record.getTargetId() == null && page != null) subject = page.label();
        String action = switch (record.getAction()) {
            case "READ", "PAGE_VIEW", "FIELD_VIEW" -> "查看";
            case "FIELD_SELECT" -> "选择";
            case "CREATE" -> "新增";
            case "DELETE" -> "删除";
            case "DEBUG" -> "调试";
            case "EXECUTE" -> "执行";
            case "COMPILE" -> "提交编译：";
            case "PUBLISH" -> path.endsWith("/designer/publish") ? "提交发布审批：" : "发布";
            case "OFFLINE" -> "下线";
            case "ROLLBACK", "RESTORE" -> "申请回滚";
            case "IMPORT" -> "导入";
            case "EXPORT" -> "导出";
            case "SUBMIT" -> "提交审批：";
            case "APPROVE" -> "批准审批：";
            case "REJECT" -> "驳回审批：";
            case "CANCEL" -> "取消";
            case "ENABLE" -> "申请启用";
            case "DISABLE" -> "申请停用";
            default -> "修改";
        };
        if ("LOGIN".equals(record.getAction())) return "登录控制台";
        if ("LOGOUT".equals(record.getAction())) return "退出控制台";
        if (state.deletionApproval) action = "发起删除审批：";
        String detail = "";
        if (path.endsWith("/permissions")) detail = "权限";
        else if (path.endsWith("/password")) { action = "重置"; detail = "密码"; }
        else if (path.endsWith("/status")) detail = "启用状态";
        else if (path.contains("/api-scenarios") && !"DEBUG".equals(record.getAction())) detail = "测试用例";
        else if (path.contains("/designer/drafts") || path.endsWith("/revisions/draft")) detail = "草稿";
        else if (path.contains("/script/") || path.contains("/scriptMode/")) detail = "脚本配置";
        if ("READ".equals(record.getAction())) {
            if (path.equals("/api/rule/console/accounts") || path.equals("/api/rule/console/roles")) detail = "列表";
            else if (path.equals("/api/rule/console/accounts/project-options")) detail = "可选项目";
            else if (path.equals("/api/rule/console/permissions")) detail = "权限目录";
            else if (path.startsWith("/api/rule/definition/")) {
                if (path.endsWith("/revisions/timeline")) detail = "生命周期时间线";
                else if (path.endsWith("/revisions")) detail = "修订列表";
                else if (path.startsWith("/api/rule/definition/content/")) detail = "设计内容";
                else if (path.startsWith("/api/rule/definition/detail/")) detail = "基本信息";
                else if (path.endsWith("/fields")) detail = "修订字段";
            }
        }
        if (state.governanceAction != null && path.equals("/api/rule/governance/drafts")) action = "发起" + action;
        String summary = action + subject + (detail.isEmpty() ? "" : "的" + detail);
        if (state.governanceAction != null && path.equals("/api/rule/governance/drafts")) summary += "审批申请";
        if (state.approvalId != null) summary += "；审批 #" + state.approvalId;
        if (page != null && !subject.equals(page.label())) summary += " / " + page.label();
        if (state.tab != null && !state.tab.isBlank()) summary += " / 页签「" + state.tab + "」";
        return summary;
    }

    /**
     * 从请求属性取出过滤器建立的审计状态。
     *
     * @param request 携带本次审计状态的控制台请求
     * @return 本次请求的共享状态，未纳入审计时为空
     */
    static State state(HttpServletRequest request) { return (State) request.getAttribute(STATE); }
    /**
     * 按字段容量截取文本，避免长标题或路径超出存储范围。
     *
     * @param value 原始文本
     * @param length 允许保留的非负字符数
     * @return 最长为给定长度的前缀，null 原样保留
     */
    static String limit(String value, int length) { return value == null ? null : value.substring(0, Math.min(value.length(), length)); }
}
