package com.hengshucredit.rule.server.system;

import com.hengshucredit.rule.model.ExternalCodeMapping;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.consolelogin.RuleEngineConsoleLoginProperties;
import com.hengshucredit.rule.server.governance.GovernanceSecretCodec;
import com.hengshucredit.rule.server.governance.ResourceSnapshot;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.PropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 全局配置按分组和版本原子保存，匿名请求只能取得允许公开的品牌字段。敏感信息由独立的密文载荷保存。 */
@Service
public class SystemSettingsService {
    public static final String SINGLE_SESSION = "singleSessionEnabled";
    public static final String RESOURCE_TYPE = "SYSTEM_SETTING";
    public static final Map<Long, String> GROUPS = Map.of(1L, "brand", 2L, "mail", 3L, "access", 4L, "codes");
    private static final Map<String, Object> WATERMARK_DEFAULTS = Map.of(
            "watermarkEnabled", false, "watermarkContent", "{系统名称} {用户名} {登录时间}",
            "watermarkTransparency", 88, "watermarkLayout", "DIAGONAL", "watermarkDensity", "NORMAL");
    private final JdbcTemplate jdbc;
    private final SystemFontService fonts;
    private final GovernanceSecretCodec secrets;
    private final RuleEngineConsoleLoginProperties login;
    private final ConfigurableEnvironment environment;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.context.ApplicationEventPublisher events;

    /**
     * 组合数据库设置、部署环境与登录默认值，统一处理凭据和字体解析。
     *
     * @param jdbc 查询和写入业务库的JDBC模板
     * @param secrets 审批快照的凭据编解码器
     * @param login 控制台登录默认配置
     * @param environment 识别部署覆盖的Spring环境
     * @param fonts 字体资源校验与解析服务
     */
    public SystemSettingsService(JdbcTemplate jdbc, GovernanceSecretCodec secrets,
                                 RuleEngineConsoleLoginProperties login, ConfigurableEnvironment environment, SystemFontService fonts) {
        this.fonts = fonts; this.jdbc = jdbc; this.secrets = secrets; this.login = login; this.environment = environment;
    }

    /**
     * 按分组键定位固定配置行，拒绝未知分组。
     *
     * @param group 品牌、邮件、访问策略或结果码的分组键
     * @return 该分组的稳定主键
     */
    public long id(String group) {
        return GROUPS.entrySet().stream().filter(row -> row.getValue().equals(group)).mapToLong(Map.Entry::getKey)
                .findFirst().orElseThrow(() -> new IllegalArgumentException("不支持的系统配置分组"));
    }

    /**
     * 读取单一配置及其版本、凭据密文与摘要，未初始化时报告错误。
     *
     * @param id 系统配置分组主键
     * @return 经默认值与部署设置合并后的生效快照
     */
    public ResourceSnapshot snapshot(long id) {
        String group = group(id);
        var rows = jdbc.queryForList("SELECT config_json, secret_ciphertext, secret_digest, version FROM rule_system_setting WHERE id = ?", id);
        if (rows.isEmpty()) throw new IllegalStateException("系统配置表尚未初始化");
        return snapshot(id, group, rows.get(0));
    }

    /**
     * 一次读取全部四组配置，按单组相同规则处理默认值及凭据。
     *
     * @return 按分组名索引的公开配置内容
     */
    public Map<String, Object> getGroups() {
        var rows = jdbc.queryForList("SELECT id, config_json, secret_ciphertext, secret_digest, version "
                + "FROM rule_system_setting WHERE id IN (1, 2, 3, 4) ORDER BY id");
        if (rows.size() != GROUPS.size()) throw new IllegalStateException("系统配置表尚未初始化");
        Map<String, Object> result = new LinkedHashMap<>();
        for (var row : rows) {
            long id = ((Number) row.get("id")).longValue();
            String group = group(id);
            result.put(group, CanonicalJson.readMap(snapshot(id, group, row).snapshotJson()));
        }
        return result;
    }

    /**
     * 合并部署覆盖和数据库值，保留独立的单会话策略，邮件密码仅在隔离载荷中保存。
     *
     * @param id 系统配置分组主键
     * @param group 品牌、邮件、访问策略或结果码的分组键
     * @param row 含配置正文及独立密文的存储行
     * @return 带版本和凭据状态的全局配置快照
     */
    private ResourceSnapshot snapshot(long id, String group, Map<String, Object> row) {
        Map<String, Object> value = new LinkedHashMap<>(defaults(group));
        boolean managed = deploymentManaged(group);
        Map<String, Object> stored = CanonicalJson.readMap((String) row.get("config_json"));
        if (!managed) value.putAll(stored);
        else if ("access".equals(group)) value.put(SINGLE_SESSION, stored.getOrDefault(SINGLE_SESSION, false));
        value.put("id", id); value.put("scope", "GLOBAL"); value.put("projectId", 0L);
        value.put("settingName", label(group)); value.put("group", group);
        value.put("configVersion", ((Number) row.get("version")).longValue());
        String cipher = managed ? null : (String) row.get("secret_ciphertext");
        // 兼容尚未由页面接管的邮件凭据；公开快照始终只含已配置状态。
        if (cipher == null && "mail".equals(group) && !environment.getProperty("spring.mail.password", "").isBlank()) {
            value.put("password", environment.getProperty("spring.mail.password"));
        }
        return secrets.normalize(new ResourceSnapshot(CanonicalJson.write(value), "ACTIVE", cipher, managed ? null : (String) row.get("secret_digest")), Set.of("password"));
    }

    /**
     * 按分组获取生效快照的公开部分，供管理和渲染流程读取。
     *
     * @param group 品牌、邮件、访问策略或结果码的分组键
     * @return 不含明文凭据的配置映射
     */
    public Map<String, Object> get(String group) { return CanonicalJson.readMap(snapshot(id(group)).snapshotJson()); }
    /**
     * 仅供内部邮件发送服务恢复当前凭据。
     *
     * @return 包含可用认证内容的邮件参数
     */
    public Map<String, Object> mail() { return secrets.restore(snapshot(2)); }
    /**
     * 基于当前生效配置构造临时邮件测试参数，保留现有凭据处理规则。
     *
     * @param config 本次邮件测试的临时配置
     * @return 校验后的测试邮件配置
     */
    public Map<String, Object> mailDraft(Map<String, Object> config) {
        return mailDraft(config, null);
    }
    /**
     * 按可选草稿或生效快照合并临时参数，验证分组与内容后恢复测试所需凭据。
     *
     * @param config 本次邮件测试的临时配置
     * @param base 可选的已授权邮件草稿快照
     * @return 仅供本次发送使用的完整配置
     */
    public Map<String, Object> mailDraft(Map<String, Object> config, ResourceSnapshot base) {
        ResourceSnapshot current = base == null ? snapshot(2) : base;
        Map<String, Object> value = new LinkedHashMap<>(CanonicalJson.readMap(current.snapshotJson()));
        if (config != null) value.putAll(config);
        if (number(value.get("id"), "配置 ID") != 2) throw new IllegalArgumentException("邮件测试配置无效");
        ResourceSnapshot draft = normalize(new ResourceSnapshot(CanonicalJson.write(value), "ACTIVE", current.secretPayloadCiphertext(), current.secretDigest()));
        validate(draft); return secrets.restore(draft);
    }
    /**
     * 读取注册、找回密码和单会话等当前有效策略。
     *
     * @return 登录与安全分组配置
     */
    public Map<String, Object> access() { return get("access"); }
    /**
     * 为对外响应和 SDK 同步读取已生效的映射及版本。
     *
     * @return 平台标准结果码到外部结果的映射
     */
    public ExternalCodeMapping mapping() {
        Map<String, Object> config = get("codes");
        return ExternalCodeMapping.from(((Number) config.get("configVersion")).longValue(), config);
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.hengshucredit.rule.server.consolelogin.ConsoleThemePreferenceService themePreferences;

    /**
     * 发送邮件时读取当前登录账户的主题偏好，无控制台会话时使用默认配色。
     *
     * @return 邮件和工作簿使用的主题
     */
    public MailTheme mailTheme() {
        if (org.springframework.web.context.request.RequestContextHolder.getRequestAttributes() instanceof
                org.springframework.web.context.request.ServletRequestAttributes attrs) {
            var session = attrs.getRequest().getSession(false);
            if (session != null && session.getAttribute(login.getSessionUserIdAttribute()) instanceof Number id)
                return MailTheme.from(themePreferences.load(id.longValue()));
        }
        return MailTheme.DEFAULT;
    }

    /**
     * 根据生效品牌中的字体来源构造内嵌资源，未指定时采用平台默认字体。
     *
     * @param brand 已生效的品牌配置
     * @return 可用于发送邮件的字体定义
     */
    public EngineMailFont mailFont(Map<String, Object> brand) {
        Object value = brand.get("font");
        return value == null || SystemFontService.DEFAULT.equals(value)
                ? EngineMailFont.engineDefault() : fonts.mailFont(value);
    }

    /**
     * 只输出允许公开的品牌名称、图像、水印和字体信息，未设浏览器图标时采用 Logo。
     *
     * @return 登录页与控制台可直接使用的品牌视图
     */
    public Map<String, Object> publicBrand() {
        Map<String, Object> brand = get("brand");
        String logo = brandImageUrl(brand, "logo");
        String favicon = brandImageUrl(brand, "favicon");
        Map<String, Object> result = new LinkedHashMap<>(Map.of("systemName", brand.get("systemName"), "subtitle", brand.get("subtitle"),
                "logoUrl", logo, "faviconUrl", favicon.isEmpty() ? logo : favicon,
                "version", brand.get("configVersion")));
        WATERMARK_DEFAULTS.keySet().forEach(key -> result.put(key, brand.get(key)));
        result.put("font", fonts.resolve(brand.get("font")));
        return result;
    }

    /**
     * 优先使用上传图片的访问路径，未上传时读取配置的地址。
     *
     * @param brand 已生效的品牌配置
     * @param field logo或favicon属性前缀
     * @return 所选图像的最终展示地址
     */
    private String brandImageUrl(Map<String, Object> brand, String field) {
        String uploaded = assetUrl(brand.get(field + "Id"));
        return uploaded.isEmpty() ? (String) brand.get(field + "Url") : uploaded;
    }

    /**
     * 兼容旧表单缺少的品牌和会话字段，核验全局范围及字段集合，分离凭据并采集审计差异。
     *
     * @param draft 本次提交的设置草稿
     * @return 可用于审批或持久化的规范快照
     */
    public ResourceSnapshot normalize(ResourceSnapshot draft) {
        Map<String, Object> value = CanonicalJson.readMap(draft.snapshotJson());
        long id = number(value.get("id"), "系统配置 ID");
        String group = group(id);
        // Older clients and saved configurations did not include image URL fields.
        if ("brand".equals(group)) {
            if (!value.containsKey("font")) value.put("font", get("brand").get("font"));
            value.putIfAbsent("logoUrl", ""); value.putIfAbsent("faviconUrl", "");
            // 旧页面保存品牌时保留当前水印策略，避免遗漏字段导致意外关闭。
            if (WATERMARK_DEFAULTS.keySet().stream().anyMatch(key -> !value.containsKey(key))) {
                Map<String, Object> current = get("brand");
                for (String key : WATERMARK_DEFAULTS.keySet()) if (!value.containsKey(key)) value.put(key, current.get(key));
            }
        }
        if ("access".equals(group) && !value.containsKey(SINGLE_SESSION)) {
            value.put(SINGLE_SESSION, access().get(SINGLE_SESSION));
        }
        Set<String> allowed = new java.util.HashSet<>(defaults(group).keySet());
        allowed.addAll(Set.of("id", "scope", "projectId", "settingName", "group", "configVersion", GovernanceSecretCodec.SECRET_STATE_KEY));
        if (value.keySet().stream().anyMatch(key -> !allowed.contains(key))) throw new IllegalArgumentException("系统配置包含未知字段");
        if (!group.equals(value.get("group")) || !"GLOBAL".equals(value.get("scope"))
                || number(value.get("projectId"), "项目范围") != 0) throw new IllegalArgumentException("系统配置必须为全局范围");
        for (String key : defaults(group).keySet()) {
            if (!"password".equals(key) && !value.containsKey(key)) throw new IllegalArgumentException("配置字段缺失: " + key);
        }
        value.put("settingName", label(group));
        var normalized = secrets.normalize(new ResourceSnapshot(CanonicalJson.write(value), "ACTIVE", draft.secretPayloadCiphertext(), draft.secretDigest()), Set.of("password"));
        SystemSettingChanges.capture(id, () -> snapshot(id), normalized);
        return normalized;
    }

    /**
     * 按配置组检查品牌样式、SMTP、注册找回依赖或结果码映射，单独修改会话策略无需配置邮箱。
     *
     * @param snapshot 包含公开内容和独立凭据载荷的配置快照
     */
    public void validate(ResourceSnapshot snapshot) {
        Map<String, Object> value = secrets.restore(snapshot);
        String group = group(number(value.get("id"), "系统配置 ID"));
        number(value.get("configVersion"), "配置版本");
        switch (group) {
            case "brand" -> {
                fonts.resolve(value.get("font"));
                bool(value, "watermarkEnabled");
                text(value, "watermarkContent", 200, true);
                long transparency = number(value.get("watermarkTransparency"), "水印透明度");
                if (transparency > 100) throw new IllegalArgumentException("水印透明度应为 0–100 的整数");
                if (!(value.get("watermarkLayout") instanceof String layout) || !Set.of("DIAGONAL", "HORIZONTAL", "VERTICAL").contains(layout)) throw new IllegalArgumentException("水印排列方式无效");
                if (!(value.get("watermarkDensity") instanceof String density) || !Set.of("SPARSE", "NORMAL", "DENSE").contains(density)) throw new IllegalArgumentException("水印密度无效");
                text(value, "systemName", 40, true); text(value, "subtitle", 100, false);
                requireAsset(value.get("logoId")); requireAsset(value.get("faviconId"));
                for (String field : List.of("logo", "favicon")) {
                    String url = text(value, field + "Url", 2048, false);
                    validateImageUrl(url);
                    if (!url.isEmpty() && !String.valueOf(value.get(field + "Id")).isEmpty()) throw new IllegalArgumentException("图片地址与上传图片只能选择一种");
                }
            }
            case "mail" -> {
                text(value, "email", 256, false); text(value, "host", 253, false); text(value, "password", 4096, false);
                int port = Math.toIntExact(number(value.get("port"), "SMTP 端口"));
                if (port < 1 || port > 65535) throw new IllegalArgumentException("SMTP 端口必须为 1–65535");
                if (!Set.of("STARTTLS", "TLS").contains(value.get("encryption"))) throw new IllegalArgumentException("请选择 STARTTLS 或 SSL/TLS");
                String email = (String) value.get("email"), host = (String) value.get("host");
                if (!email.isEmpty() || !host.isEmpty()) {
                    if (!email.matches("[^\\s@]+@[^\\s@]+\\.[^\\s@]+")) throw new IllegalArgumentException("通知邮箱格式无效");
                    if (host.isBlank() || host.matches(".*[\\s/\\\\].*")) throw new IllegalArgumentException("SMTP 主机不能包含协议、路径或空白");
                    if (!(value.get("password") instanceof String password) || password.isBlank()) throw new IllegalArgumentException("请填写邮箱授权码");
                }
                ensureEditable(group);
            }
            case "access" -> {
                Map<String, Object> effective = access();
                // 升级前已提交的审批快照也可能缺少新字段。
                if (!value.containsKey(SINGLE_SESSION)) value.put(SINGLE_SESSION, effective.get(SINGLE_SESSION));
                bool(value, SINGLE_SESSION);
                bool(value, "registrationEnabled"); bool(value, "passwordRecoveryEnabled");
                // 单独修改会话策略时不要求同时配置邮件；部署覆盖的其他字段仍然只读。
                boolean onlySessionChanged = !effective.get(SINGLE_SESSION).equals(value.get(SINGLE_SESSION))
                        && defaults(group).keySet().stream().filter(key -> !SINGLE_SESSION.equals(key))
                        .allMatch(key -> java.util.Objects.equals(effective.get(key), value.get(key)));
                if (onlySessionChanged) break;
                String base = text(value, "baseUrl", 2048, false);
                if (!base.isEmpty()) validateBaseUrl(base);
                for (String key : List.of("verificationTtlMinutes", "passwordResetTtlMinutes")) {
                    long ttl = number(value.get(key), "链接有效期");
                    if (ttl < 5 || ttl > 1440) throw new IllegalArgumentException("链接有效期应为 5–1440 分钟");
                }
                if (Boolean.TRUE.equals(value.get("registrationEnabled")) || Boolean.TRUE.equals(value.get("passwordRecoveryEnabled"))) {
                    if (base.isBlank()) throw new IllegalArgumentException("请配置控制台访问地址");
                    Map<String, Object> mail = mail();
                    if (String.valueOf(mail.get("email")).isBlank() || String.valueOf(mail.get("host")).isBlank()) {
                        throw new IllegalArgumentException("请先配置并启用通知邮箱");
                    }
                }
                ensureEditable(group);
            }
            case "codes" -> ExternalCodeMapping.from(0, value);
            default -> throw new IllegalArgumentException("不支持的配置分组");
        }
    }

    /**
     * 仅允许直接保存品牌分组，验证并按原版本写入后重新读取公开设置。
     *
     * @param value 待保存的品牌分组内容
     * @param actor 当前操作者名
     * @return 已生效品牌的公开视图
     */
    @Transactional
    public Map<String, Object> saveBrand(Map<String, Object> value, String actor) {
        if (value == null) throw new IllegalArgumentException("品牌配置不能为空");
        if (number(value.get("id"), "配置 ID") != 1) throw new IllegalArgumentException("只允许直接保存品牌配置");
        ResourceSnapshot snapshot = normalize(ResourceSnapshot.ofJson(CanonicalJson.write(value)));
        validate(snapshot); persist(snapshot, actor); return publicBrand();
    }

    /**
     * 按分组主键和旧版本原子写入公开配置与凭据，版本冲突时拒绝覆盖，成功后发布脱敏变更通知。
     *
     * @param snapshot 包含公开内容和独立凭据载荷的配置快照
     * @param actor 当前操作者名
     */
    @Transactional
    public void persist(ResourceSnapshot snapshot, String actor) {
        Map<String, Object> value = CanonicalJson.readMap(snapshot.snapshotJson());
        long id = number(value.get("id"), "配置 ID"), version = number(value.get("configVersion"), "配置版本");
        String configJson = id == 3 ? applyAccessPolicy(value) : snapshot.snapshotJson();
        if (jdbc.update("UPDATE rule_system_setting SET config_json = ?, secret_ciphertext = ?, secret_digest = ?, version = version + 1, update_by = ?, update_time = CURRENT_TIMESTAMP WHERE id = ? AND version = ?",
                configJson, snapshot.secretPayloadCiphertext(), snapshot.secretDigest(), actor, id, version) != 1) {
            throw new IllegalArgumentException("系统配置已被更新，请重新加载后再保存");
        }
        if (events != null) events.publishEvent(new SystemNotification("系统配置变更通知", label(group(id)) + "已更新并生效，请登录控制台查看变更记录。"));
    }

    /**
     * 切换到单会话时与登录共用安全锁，只保留各账户最新的有效会话。部署接管其他字段时保留数据库原值。
     *
     * @param value 本次提交的访问配置
     * @return 应写回数据库的访问策略 JSON
     */
    private String applyAccessPolicy(Map<String, Object> value) {
        String json = jdbc.queryForObject("SELECT config_json FROM rule_system_setting WHERE id=3 FOR UPDATE", String.class);
        var stored = CanonicalJson.readMap(json);
        Object previous = stored.getOrDefault(SINGLE_SESSION, false);
        Object enabled = value.getOrDefault(SINGLE_SESSION, previous);
        if (Boolean.TRUE.equals(enabled) && !Boolean.TRUE.equals(previous)) {
            // 与成功登录按同一把锁排序。保留每个账户最新的会话，未编号的升级前会话需重新登录。
            jdbc.queryForObject("SELECT id FROM console_security_lock WHERE id=1 FOR UPDATE", Integer.class);
            jdbc.update("""
                    INSERT INTO console_user_session_state(user_id, latest_sequence, minimum_sequence)
                    SELECT id, 0, 1 FROM console_user WHERE merged_into_user_id IS NULL
                    ON DUPLICATE KEY UPDATE minimum_sequence=GREATEST(latest_sequence, 1)
                    """);
        }
        // 部署覆盖其他字段时保留它们原先的数据库值，撤销覆盖后仍可恢复。
        Map<String, Object> updated = deploymentManaged("access") ? stored : value;
        updated.put(SINGLE_SESSION, enabled);
        return CanonicalJson.write(updated);
    }

    /**
     * 检查环境变量、系统属性及启动参数是否明确接管邮件或访问策略。
     *
     * @param group 品牌、邮件、访问策略或结果码的分组键
     * @return 是否存在优先于页面设置的部署值
     */
    public boolean deploymentManaged(String group) {
        if (!Set.of("mail", "access").contains(group)) return false;
        String[] keys = "mail".equals(group) ? new String[]{"CONSOLE_MAIL_FROM", "CONSOLE_SMTP_HOST", "CONSOLE_SMTP_PORT", "CONSOLE_SMTP_PASSWORD", "CONSOLE_SMTP_USERNAME", "CONSOLE_SMTP_STARTTLS", "spring.mail.host", "spring.mail.port", "spring.mail.username", "spring.mail.password", "rule-engine.console-login.mail.from"}
                : new String[]{"CONSOLE_REGISTRATION_ENABLED", "CONSOLE_PASSWORD_RECOVERY_ENABLED", "CONSOLE_MAIL_BASE_URL", "CONSOLE_VERIFICATION_TTL_MINUTES", "CONSOLE_PASSWORD_RESET_TTL_MINUTES", "rule-engine.console-login.registration-enabled", "rule-engine.console-login.password-recovery-enabled", "rule-engine.console-login.mail.base-url", "rule-engine.console-login.mail.verification-ttl-minutes", "rule-engine.console-login.mail.password-reset-ttl-minutes"};
        for (PropertySource<?> source : environment.getPropertySources()) {
            if (!Set.of("systemEnvironment", "systemProperties", "commandLineArgs").contains(source.getName())) continue;
            for (String key : keys) if (source.getProperty(key) != null && !source.getProperty(key).toString().isBlank()) return true;
        }
        return false;
    }

    /**
     * 持久化受管分组前阻止从控制台覆盖部署参数。
     *
     * @param group 品牌、邮件、访问策略或结果码的分组键
     */
    private void ensureEditable(String group) { if (deploymentManaged(group)) throw new IllegalArgumentException("当前分组由部署环境覆盖，请先移除环境覆盖再通过页面维护"); }
    /**
     * 按固定配置行主键解析分组，未知主键会被拒绝。
     *
     * @param id 系统配置分组主键
     * @return 配置分组标识
     */
    private String group(long id) { String group = GROUPS.get(id); if (group == null) throw new IllegalArgumentException("系统配置不存在"); return group; }
    /**
     * 为配置快照和通知生成业务名称。
     *
     * @param group 品牌、邮件、访问策略或结果码的分组键
     * @return 分组在控制台中的显示标签
     */
    private String label(String group) { return Map.of("brand", "基本信息", "mail", "通知邮箱", "access", "登录与安全", "codes", "对外结果码").get(group); }
    /**
     * 把已选图片资源转换为受控公开访问路径。
     *
     * @param id 图片资源标识
     * @return 图片路径，未选择资源时为空串
     */
    private String assetUrl(Object id) { return id == null || id.toString().isEmpty() ? "" : "/api/auth/console/brand/assets/" + id; }
    /**
     * 校验非空图片引用唯一指向已有的 PNG 资源。
     *
     * @param id 待验证的图片资源标识
     */
    private void requireAsset(Object id) {
        if (!(id instanceof String text)) throw new IllegalArgumentException("图片引用必须为资源 ID");
        if (text.isEmpty()) return;
        if (jdbc.queryForObject("SELECT COUNT(*) FROM rule_system_asset WHERE id = ? AND content_type = 'image/png'", Long.class, text) != 1L) throw new IllegalArgumentException("图片资源不存在");
    }

    /**
     * 提供各组初始化值以及允许的业务字段集合，邮件与访问设置继承部署默认值。
     *
     * @param group 品牌、邮件、访问策略或结果码的分组键
     * @return 对应分组的默认属性映射
     */
    private Map<String, Object> defaults(String group) {
        return switch (group) {
            case "brand" -> {
                Map<String, Object> brand = new LinkedHashMap<>(Map.of("systemName", "天枢决策引擎", "subtitle", "天工开物，枢衡定策", "logoId", "", "faviconId", "", "logoUrl", "", "faviconUrl", ""));
                brand.putAll(WATERMARK_DEFAULTS);
                brand.put("font", SystemFontService.DEFAULT);
                yield brand;
            }
            case "mail" -> Map.of("email", login.getMail().getFrom(), "host", environment.getProperty("spring.mail.host", ""),
                    "port", environment.getProperty("spring.mail.port", Integer.class, 587), "encryption", environment.getProperty("spring.mail.properties.mail.smtp.ssl.enable", Boolean.class, false) ? "TLS" : "STARTTLS", "password", "");
            case "access" -> Map.of(SINGLE_SESSION, false, "registrationEnabled", login.isRegistrationEnabled(), "passwordRecoveryEnabled", login.isPasswordRecoveryEnabled(),
                    "baseUrl", login.getMail().getBaseUrl(), "verificationTtlMinutes", login.getMail().getVerificationTtlMinutes(), "passwordResetTtlMinutes", login.getMail().getPasswordResetTtlMinutes());
            case "codes" -> Map.of("enabled", false, "mappings", Map.of());
            default -> throw new IllegalArgumentException("配置分组不存在");
        };
    }

    /**
     * 检查控制台基址是含主机的 HTTP 或 HTTPS 地址，拒绝凭据、查询参数及片段。
     *
     * @param value 用于生成注册和找回链接的控制台地址
     */
    public static void validateBaseUrl(String value) {
        try {
            URI uri = URI.create(value);
            if (!Set.of("https", "http").contains(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null) throw new IllegalArgumentException();
        } catch (IllegalArgumentException error) { throw new IllegalArgumentException("控制台地址必须是无凭据、查询串及片段的 HTTP(S) 地址"); }
    }
    /**
     * 检查品牌图片使用无凭据的 HTTP 地址或本站根路径，拒绝歧义路径和空白。
     *
     * @param value 可为空的图片地址
     */
    public static void validateImageUrl(String value) {
        if (value.isEmpty()) return;
        try {
            URI uri = URI.create(value);
            if (value.contains("\\") || value.chars().anyMatch(Character::isWhitespace) || uri.getUserInfo() != null) throw new IllegalArgumentException();
            boolean local = value.startsWith("/") && !value.startsWith("//") && uri.getRawAuthority() == null;
            boolean remote = ("https".equals(uri.getScheme()) || "http".equals(uri.getScheme())) && uri.getHost() != null;
            if (!local && !remote) throw new IllegalArgumentException();
        } catch (IllegalArgumentException error) { throw new IllegalArgumentException("图片地址必须是 HTTP(S) 地址或以 / 开头的本站路径，不能包含登录凭据"); }
    }
    /**
     * 校验配置开关为真实布尔值，避免字符串被隐式转换。
     *
     * @param value 待检查的配置对象
     * @param key 待检查的配置字段名
     */
    private static void bool(Map<String, Object> value, String key) { if (!(value.get(key) instanceof Boolean)) throw new IllegalArgumentException(key + " 必须为布尔值"); }
    /**
     * 读取配置主键、版本及非负整数选项，非法值按字段名称提示。
     *
     * @param value 待检查数值
     * @param name 错误信息中使用的名称
     * @return 校验后的长整型配置值
     */
    public static long number(Object value, String name) {
        if (!(value instanceof Number number) || number.doubleValue() != number.longValue() || number.longValue() < 0) throw new IllegalArgumentException(name + " 必须是非负整数");
        return number.longValue();
    }
    /**
     * 核对文本类型、长度和必填性，允许未提供的密码保留空值。
     *
     * @param value 配置对象
     * @param key 待检查的配置字段名
     * @param max 最大字符数
     * @param required 是否要求非空白文本
     * @return 通过检查的文本，缺失密码返回空串
     */
    private static String text(Map<String, Object> value, String key, int max, boolean required) {
        Object raw = value.get(key);
        if (raw == null && "password".equals(key)) return "";
        if (!(raw instanceof String text) || text.length() > max || required && text.isBlank()) throw new IllegalArgumentException(key + " 格式或长度无效");
        return text;
    }
}
