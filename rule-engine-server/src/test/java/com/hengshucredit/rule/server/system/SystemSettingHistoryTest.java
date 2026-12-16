package com.hengshucredit.rule.server.system;

import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.model.entity.ConsoleOperationLog;
import com.hengshucredit.rule.model.entity.GovernanceApprovalRequest;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.audit.*;
import com.hengshucredit.rule.server.auth.CredentialCipher;
import com.hengshucredit.rule.server.auth.ProjectAuthProperties;
import com.hengshucredit.rule.server.auth.TrustedClientAddressResolver;
import com.hengshucredit.rule.server.consolelogin.RuleEngineConsoleLoginProperties;
import com.hengshucredit.rule.server.governance.GovernanceRequestView;
import com.hengshucredit.rule.server.governance.GovernanceSecretCodec;
import com.hengshucredit.rule.server.governance.ResourceSnapshot;
import org.junit.Before;
import org.junit.Test;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.Assert.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

public class SystemSettingHistoryTest {
    private SystemSettingsService settings;
    private MockMvc mvc;
    private ConsoleOperationLog saved;
    private final MockHttpSession session = new MockHttpSession();

    @Before public void setup() {
        var jdbc = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("CREATE TABLE rule_system_setting (id BIGINT PRIMARY KEY, config_json CLOB, secret_ciphertext CLOB, secret_digest VARCHAR(64), version BIGINT DEFAULT 0, update_by VARCHAR(128), update_time TIMESTAMP)");
        for (int i = 1; i <= 4; i++) jdbc.update("INSERT INTO rule_system_setting(id,config_json) VALUES (?, '{}')", i);
        var keys = new ProjectAuthProperties();
        keys.setActiveKeyId("test");
        keys.setMasterKeys(Map.of("test", "test-only-master-key-0123456789-abcdef"));
        var login = new RuleEngineConsoleLoginProperties();
        login.setEnabled(true);
        var env = new StandardEnvironment();
        env.getPropertySources().remove("systemEnvironment");
        env.getPropertySources().remove("systemProperties");
        settings = new SystemSettingsService(jdbc, new GovernanceSecretCodec(new CredentialCipher(keys)), login, env, new SystemFontService(jdbc));
        var audit = new ConsoleOperationAudit(new OperationLogMetadataResolver(Map.of()));
        var logs = new ConsoleOperationLogService(null) {
            @Override public void append(ConsoleOperationLog log) { saved = log; }
        };
        session.setAttribute(login.getSessionUserIdAttribute(), 1L);
        session.setAttribute(login.getSessionUsernameAttribute(), "admin");
        mvc = MockMvcBuilders.standaloneSetup(new Actions(settings))
                .setControllerAdvice(new ConsoleOperationBodyAdvice(audit)).addInterceptors(audit)
                .addFilters(new ConsoleOperationAuditFilter(login, new TrustedClientAddressResolver(null), audit, logs)).build();
    }

    @Test public void brandListsOnlyRealChangesAndDoesNotCopyFreeText() throws Exception {
        var brand = settings.get("brand");
        brand.put("subtitle", "PRIVATE");
        brand.put("logoUrl", "/logo?PRIVATE");
        brand.put("watermarkTransparency", 72);
        brand.put("watermarkEnabled", true);
        brand.put("font", Map.of("source", "LOCAL", "family", "PRIVATE", "assetId", "", "face", 0, "instance", 0));
        saveBrand(brand);
        assertEquals("v1", saved.getTargetVersion());
        assertEquals("基本信息", saved.getTargetName());
        String summary = saved.getChangeSummary();
        assertTrue(summary, summary.contains("系统副标题、系统 Logo"));
        assertTrue(summary, summary.contains("引擎字体 / 字体来源"));
        assertTrue(summary, summary.contains("页面水印 / 开关（关闭 → 开启）"));
        assertTrue(summary, summary.contains("透明度（88% → 72%）"));
        assertFalse(summary.contains("系统名称"));
        assertFalse(summary.contains("浏览器图标"));
        assertFalse(CanonicalJson.write(saved).contains("PRIVATE"));
        saveBrand(settings.get("brand"));
        assertEquals("保存配置 · 无字段变化", saved.getChangeSummary());
        saveBrand(brand);
        assertEquals("FAILED", saved.getOutcome());
        assertEquals("保存配置", saved.getChangeSummary());
    }

    @Test public void testMailAndUploadsAreNotReportedAsConfigurationSaves() throws Exception {
        for (var action : Map.of("mail/test", "发送测试邮件", "fonts", "上传字体文件", "assets", "上传图片").entrySet()) {
            mvc.perform(post("/api/rule/system/settings/" + action.getKey()).session(session)
                    .header("X-Console-Page", "/system/settings"));
            assertEquals(action.getValue(), saved.getChangeSummary());
        }
    }

    @Test public void draftAndApprovalUseTheSettingGroupAndOnlySafeDifferences() throws Exception {
        var mail = settings.get("mail");
        mail.put("host", "PRIVATE");
        mail.put("password", "PRIVATE");
        draft(mail, "drafts");
        assertEquals("保存草稿", saved.getChangeSummary().split(" · ")[0]);
        assertTrue(saved.getChangeSummary().contains("SMTP 服务器、邮箱授权码 / SMTP 密码"));
        assertFalse(CanonicalJson.write(saved).contains("PRIVATE"));
        var access = settings.get("access");
        access.put("singleSessionEnabled", true);
        access.put("passwordResetTtlMinutes", 61);
        draft(access, "requests/19/submit");
        assertEquals("登录与安全", saved.getTargetName());
        assertTrue(saved.getChangeSummary(), saved.getChangeSummary().contains("提交审批"));
        assertTrue(saved.getChangeSummary().contains("单点登录（关闭 → 开启）"));
        assertTrue(saved.getChangeSummary().contains("密码重置有效期"));
        var codes = settings.get("codes");
        codes.put("mappings", Map.of("100001", Map.of("message", "PRIVATE", "code", "")));
        draft(codes, "requests/19/approve");
        assertEquals("4", saved.getTargetId());
        assertTrue(saved.getChangeSummary(), saved.getChangeSummary().contains("审批通过"));
        assertTrue(saved.getChangeSummary().contains("100001 / 对外描述"));
        assertFalse(saved.getChangeSummary().contains("对外 code"));
        assertFalse(CanonicalJson.write(saved).contains("PRIVATE"));
        var many = new LinkedHashMap<String, Object>();
        for (var code : com.hengshucredit.rule.model.PlatformCode.values()) many.put(code.code(), Map.of("code", "PRIVATE"));
        codes.put("mappings", many);
        draft(codes, "drafts");
        assertTrue(saved.getChangeSummary().length() <= 160);
        assertTrue(saved.getChangeSummary(), saved.getChangeSummary().endsWith("项"));
    }

    private void saveBrand(Map<String, Object> brand) throws Exception {
        mvc.perform(put("/api/rule/system/settings/brand").session(session).header("X-Console-Page", "/system/settings")
                .contentType(MediaType.APPLICATION_JSON).content(CanonicalJson.write(brand)));
    }

    private void draft(Map<String, Object> value, String path) throws Exception {
        mvc.perform(post("/api/rule/governance/" + path).session(session)
                .contentType(MediaType.APPLICATION_JSON).content(CanonicalJson.write(value)));
    }

    @RestController
    record Actions(SystemSettingsService settings) {
        @PutMapping("/api/rule/system/settings/brand")
        public ApiResponse<?> brand(@RequestBody Map<String, Object> body) {
            try { return ApiResponse.ok(settings.saveBrand(body, "admin")); }
            catch (IllegalArgumentException conflict) { return ApiResponse.fail(com.hengshucredit.rule.model.PlatformCode.RESOURCE_CONFLICT, "PRIVATE"); }
        }
        @PostMapping({"/api/rule/system/settings/mail/test", "/api/rule/system/settings/assets", "/api/rule/system/settings/fonts"})
        public ApiResponse<Void> test() { return ApiResponse.ok(); }

        @PostMapping({"/api/rule/governance/drafts", "/api/rule/governance/requests/19/{action}"})
        public ApiResponse<?> draft(@RequestBody Map<String, Object> body, @PathVariable(required = false) String action) {
            var next = settings.normalize(ResourceSnapshot.ofJson(CanonicalJson.write(body)));
            var request = new GovernanceApprovalRequest();
            request.setResourceType("SYSTEM_SETTING");
            request.setResourceId(((Number) body.get("id")).longValue());
            request.setId(19L);
            request.setAction("UPDATE");
            request.setStatus("approve".equals(action) ? "APPROVED" : "submit".equals(action) ? "PENDING" : "EDITING");
            request.setDraftSnapshotJson(next.snapshotJson());
            return ApiResponse.ok(GovernanceRequestView.from(request));
        }
    }
}
