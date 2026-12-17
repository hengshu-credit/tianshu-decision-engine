package com.hengshucredit.rule.server.system;

import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.server.audit.ConsoleOperationLogService;
import com.hengshucredit.rule.server.consolelogin.ConsoleMailService;
import com.hengshucredit.rule.server.security.RequirePermission;
import com.hengshucredit.rule.server.service.ConsoleOperatorResolver;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import java.util.Arrays;
import java.util.Map;

/** 提供公开品牌资源与受控系统配置接口。品牌可直接保存，邮件、登录和结果码等配置的审批状态随管理视图返回。 */
@RestController
public class SystemSettingsController {
    private final SystemSettingsService settings;
    @org.springframework.beans.factory.annotation.Autowired
    private SystemFontService fonts;
    private final SystemSettingsAccess access;
    private final SystemBrandAssetService assets;
    private final ConsoleOperatorResolver operators;
    private final ConsoleOperationLogService logs;
    private final ConsoleMailService mail;
    private final com.hengshucredit.rule.server.governance.GovernanceApprovalService approvals;
    @org.springframework.beans.factory.annotation.Autowired
    private com.hengshucredit.rule.server.consolelogin.ConsoleAuthRateLimiter rateLimiter;
    /**
     * 装配品牌资源、权限、邮件和审批查询服务。
     *
     * @param settings 系统配置读写服务
     * @param access 系统配置权限检查器
     * @param assets 图片资源管理服务
     * @param operators 当前操作者解析器
     * @param logs 控制台操作日志服务
     * @param mail 通知邮件服务
     * @param approvals 配置审批与草稿查询服务
     */
    public SystemSettingsController(SystemSettingsService settings, SystemSettingsAccess access, SystemBrandAssetService assets,
                                    ConsoleOperatorResolver operators, ConsoleOperationLogService logs, ConsoleMailService mail,
                                    com.hengshucredit.rule.server.governance.GovernanceApprovalService approvals) {
        this.settings = settings; this.access = access; this.assets = assets; this.operators = operators; this.logs = logs; this.mail = mail; this.approvals = approvals;
    }

    /**
     * 初始化登录页或控制台时获取公开品牌信息。
     *
     * @return 允许匿名读取的品牌字段
     */
    @GetMapping("/api/auth/console/brand")
    public ApiResponse<Map<String, Object>> brand() { return ApiResponse.ok(settings.publicBrand()); }

    /**
     * 返回当前品牌明确引用的图片，禁止内容嗅探并要求缓存重新验证。
     *
     * @param id 生效Logo或图标的资源标识
     * @return PNG 图片响应
     */
    @GetMapping("/api/auth/console/brand/assets/{id}")
    public ResponseEntity<byte[]> asset(@PathVariable String id) {
        return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG).cacheControl(CacheControl.noCache())
                .header("X-Content-Type-Options", "nosniff").body(assets.publicAsset(id));
    }

    /**
     * 核对系统编辑权限及 32 MiB 上传上限后保存并解析字体。
     *
     * @param file 上传的字体文件
     * @param request 携带控制台会话的HTTP请求
     * @return 资源标识和可用子字体信息
     * @throws java.io.IOException 读取上传的字体或图片失败
     */
    @PostMapping("/api/rule/system/settings/fonts")
    @RequirePermission("system:edit")
    public ApiResponse<Map<String, Object>> uploadFont(@RequestParam MultipartFile file, HttpServletRequest request) throws java.io.IOException {
        access.require(request, "system:edit");
        if (file.isEmpty() || file.getSize() > EngineFontFile.MAX_BYTES) throw new IllegalArgumentException("字体大小应在 32 MB 以内");
        return ApiResponse.ok(fonts.upload(file.getBytes(), operators.resolve()));
    }

    /**
     * 设置页读取上传字体的可选样式前检查查看权限。
     *
     * @param id 已上传字体的资源标识
     * @param request 携带控制台会话的HTTP请求
     * @return 字体资源与实例元数据
     */
    @GetMapping("/api/rule/system/settings/fonts/{id}")
    @RequirePermission("system:view")
    public ApiResponse<Map<String, Object>> fontMetadata(@PathVariable String id, HttpServletRequest request) {
        access.require(request, "system:view"); return ApiResponse.ok(fonts.metadata(id));
    }

    /**
     * 允许有编辑权限的管理员预览尚未生效的字体。
     *
     * @param id 已上传字体的资源标识
     * @param face 从零开始的子字体下标
     * @param request 携带控制台会话的HTTP请求
     * @return 选定子字体的二进制响应
     */
    @GetMapping("/api/rule/system/settings/fonts/{id}/{face}")
    @RequirePermission("system:edit")
    public ResponseEntity<byte[]> previewFont(@PathVariable String id, @PathVariable int face, HttpServletRequest request) {
        access.require(request, "system:edit"); return fontResponse(id, face);
    }

    /**
     * 公开请求只能下载当前已配置的上传字体和指定子字体。
     *
     * @param id 已上传字体的资源标识
     * @param face 从零开始的子字体下标
     * @return 当前生效字体的二进制响应
     */
    @GetMapping("/api/auth/console/brand/fonts/{id}/{face}")
    public ResponseEntity<byte[]> publicFont(@PathVariable String id, @PathVariable int face) {
        Object raw = settings.get("brand").get("font");
        if (!(raw instanceof Map<?, ?> font) || !"UPLOAD".equals(font.get("source")) || !id.equals(font.get("assetId"))
                || face != SystemSettingsService.number(font.get("face"), "子字体")) throw new IllegalArgumentException("字体未生效");
        return fontResponse(id, face);
    }

    /**
     * 为预览与公开字体共用相同的媒体类型和缓存策略。
     *
     * @param id 已上传字体的资源标识
     * @param face 从零开始的子字体下标
     * @return 带防嗅探头的独立字体响应
     */
    private ResponseEntity<byte[]> fontResponse(String id, int face) {
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("font/sfnt")).cacheControl(CacheControl.noCache())
                .header("X-Content-Type-Options", "nosniff").body(fonts.face(id, face));
    }

    /**
     * 加载系统设置页所需的公开分组内容、部署覆盖、结果码目录及审批状态。
     *
     * @param request 携带控制台会话的HTTP请求
     * @return 当前用户可查看的管理配置
     */
    @GetMapping("/api/rule/system/settings")
    @RequirePermission("system:view")
    public ApiResponse<Map<String, Object>> get(HttpServletRequest request) {
        access.require(request, "system:view");
        Map<String, Object> value = settings.getGroups();
        value.put("deploymentManaged", Map.of("mail", settings.deploymentManaged("mail"), "access", settings.deploymentManaged("access")));
        value.put("codeCatalog", Arrays.stream(PlatformCode.values()).map(code -> Map.of("code", code.code(), "message", code.message(), "httpStatus", code.httpStatus())).toList());
        value.put("states", approvals.resourceStates(SystemSettingsService.RESOURCE_TYPE, java.util.List.of(2L, 3L, 4L), operators.resolve()));
        return ApiResponse.ok(value);
    }

    /**
     * 核验系统编辑权后直接保存品牌组配置，其他配置不走此入口。
     *
     * @param body 带配置主键和版本号的品牌表单
     * @param request 携带控制台会话的HTTP请求
     * @return 保存后生效的公开品牌信息
     */
    @PutMapping("/api/rule/system/settings/brand")
    @RequirePermission("system:edit")
    public ApiResponse<Map<String, Object>> saveBrand(@RequestBody Map<String, Object> body, HttpServletRequest request) {
        access.require(request, "system:edit"); return ApiResponse.ok(settings.saveBrand(body, operators.resolve()));
    }

    /**
     * 校验图片上传权限与大小，上传本身不改变当前生效品牌。
     *
     * @param file 待保存的Logo或图标图片
     * @param request 携带控制台会话的HTTP请求
     * @return 新图片的资源标识
     * @throws java.io.IOException 读取上传的字体或图片失败
     */
    @PostMapping("/api/rule/system/settings/assets")
    @RequirePermission("system:edit")
    public ApiResponse<Map<String, String>> upload(@RequestParam MultipartFile file, HttpServletRequest request) throws java.io.IOException {
        access.require(request, "system:edit");
        if (file.isEmpty() || file.getSize() > 1024 * 1024) throw new IllegalArgumentException("图片大小应在 1 MB 以内");
        return ApiResponse.ok(Map.of("id", assets.upload(file.getBytes(), operators.resolve())));
    }

    /**
     * 同时校验邮件测试和系统编辑权限，限流后核对可选草稿摘要，再按待测配置发送测试邮件。
     *
     * @param body 收件人与可选草稿配置
     * @param request 携带控制台会话的HTTP请求
     * @return 测试提交成功的空响应
     */
    @PostMapping("/api/rule/system/settings/mail/test")
    @RequirePermission("system:mail-test")
    public ApiResponse<Void> test(@RequestBody MailTest body, HttpServletRequest request) {
        access.require(request, "system:mail-test"); access.require(request, "system:edit");
        if (body == null) throw new IllegalArgumentException("邮件测试参数不能为空");
        rateLimiter.check("system-mail-test", operators.resolve(), request.getRemoteAddr());
        com.hengshucredit.rule.server.governance.ResourceSnapshot snapshot = null;
        if (body.draftId() != null) {
            var draft = approvals.editableWorkspace(SystemSettingsService.RESOURCE_TYPE, 2L, operators.resolve());
            if (draft == null || !body.draftId().equals(draft.id()) || !java.util.Objects.equals(body.snapshotDigest(), draft.snapshotDigest())) throw new IllegalArgumentException("邮件草稿已变化，请刷新后再测试");
            snapshot = approvals.editableCredentialSnapshot(SystemSettingsService.RESOURCE_TYPE, 2L, operators.resolve());
        }
        mail.test(body.recipient(), body.config(), snapshot); return ApiResponse.ok();
    }

    /**
     * 按系统审计权限读取系统配置操作历史。
     *
     * @param pageNum 从1开始的页码
     * @param pageSize 每页记录数，最大100条
     * @param request 携带控制台会话的HTTP请求
     * @return 当前可见的系统变更日志页
     */
    @GetMapping("/api/rule/system/settings/history")
    @RequirePermission("system:audit")
    public ApiResponse<com.baomidou.mybatisplus.core.metadata.IPage<com.hengshucredit.rule.model.entity.ConsoleOperationLog>> history(
            @RequestParam(defaultValue = "1") int pageNum, @RequestParam(defaultValue = "20") int pageSize, HttpServletRequest request) {
        access.require(request, "system:audit");
        return ApiResponse.ok(logs.systemChanges(pageNum, pageSize));
    }
    /**
     * 为测试邮件绑定收件人及可选的草稿身份，防止沿用已变化的凭据。
     *
     * @param recipient 测试收件地址
     * @param config 覆盖已保存配置的临时设置
     * @param draftId 当前审批草稿主键，可为空
     * @param snapshotDigest 发送前需核对的草稿快照摘要
     */
    public record MailTest(String recipient, Map<String, Object> config, Long draftId, String snapshotDigest) { }
}
