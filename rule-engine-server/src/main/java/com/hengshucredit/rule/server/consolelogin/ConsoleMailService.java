package com.hengshucredit.rule.server.consolelogin;

import com.hengshucredit.rule.server.system.EngineMailFont;
import com.hengshucredit.rule.server.system.MailTheme;
import com.hengshucredit.rule.server.system.SystemBrandAssetService;
import com.hengshucredit.rule.server.system.SystemSettingsService;
import jakarta.annotation.Resource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;
import org.springframework.web.util.HtmlUtils;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class ConsoleMailService {
    private static final String PLAIN_FOOTER = "\n\n如有任何问题，欢迎随时沟通。\n\n顺颂商祺！\nhscredit@hengshucredit.com\n上海衡枢真信科技有限公司\n\nHENGSHU CREDIT · 鉴真伪，斟信用，衡风险，枢定策\nhttps://www.hengshucredit.com";
    @Autowired(required = false) private JavaMailSender mailSender;
    @Autowired(required = false) private SystemSettingsService settings;
    @Autowired(required = false) private SystemBrandAssetService assets;
    @Resource private RuleEngineConsoleLoginProperties properties;

    public boolean configured() {
        if (settings == null) return mailSender != null && properties.getMail() != null
                && properties.getMail().getFrom() != null && !properties.getMail().getFrom().isBlank();
        Map<String, Object> config = settings.mail();
        return !String.valueOf(config.get("email")).isBlank() && !String.valueOf(config.get("host")).isBlank()
                && config.get("password") instanceof String password && !password.isBlank();
    }
    public void sendVerification(String email, String username, String link) {
        send(email, "账户邮箱验证", username, "请验证您的邮箱以完成账户激活，之后由管理员为您分配业务权限。",
                link, "验证邮箱并激活", verificationTtlMinutes(), null);
    }
    public void sendPasswordReset(String email, String username, String link) {
        send(email, "密码重置通知", username, "我们收到了您的密码重置请求，请点击下方按钮设置新密码。",
                link, "设置新密码", passwordResetTtlMinutes(), null);
    }
    public void test(String recipient, Map<String, Object> config) {
        test(recipient, config, null);
    }
    public void test(String recipient, Map<String, Object> config, com.hengshucredit.rule.server.governance.ResourceSnapshot base) {
        if (settings == null) throw new IllegalStateException("邮件配置服务未就绪");
        send(recipient, "通知邮箱测试", "管理员", "您已收到通知邮箱测试邮件，系统后续通知将使用同一邮箱及品牌版式。",
                null, null, 0, settings.mailDraft(config, base));
    }
    public void sendSystemNotification(String email, String title, String text) {
        send(email, title, "管理员", text, null, null, 0, null);
    }
    public String baseUrl() { return settings == null ? properties.getMail().getBaseUrl() : (String) settings.access().get("baseUrl"); }
    public boolean registrationEnabled() { return settings == null ? properties.isRegistrationEnabled() : Boolean.TRUE.equals(settings.access().get("registrationEnabled")); }
    public boolean passwordRecoveryEnabled() { return settings == null ? properties.isPasswordRecoveryEnabled() : Boolean.TRUE.equals(settings.access().get("passwordRecoveryEnabled")); }
    public int verificationTtlMinutes() { return settings == null ? properties.getMail().getVerificationTtlMinutes() : ((Number) settings.access().get("verificationTtlMinutes")).intValue(); }
    public int passwordResetTtlMinutes() { return settings == null ? properties.getMail().getPasswordResetTtlMinutes() : ((Number) settings.access().get("passwordResetTtlMinutes")).intValue(); }

    private void send(String email, String title, String username, String text, String link, String action, int ttl, Map<String, Object> draft) {
        if (email == null || !email.matches("[^\\s@]+@[^\\s@]+\\.[^\\s@]+")) throw new IllegalArgumentException("收件邮箱格式无效");
        if (draft == null && !configured()) throw new IllegalStateException("通知邮箱尚未配置");
        Map<String, Object> brand = settings == null ? Map.of("systemName", "天枢决策引擎", "subtitle", "天工开物，枢衡定策") : settings.get("brand");
        EngineMailFont font = settings == null ? EngineMailFont.engineDefault() : settings.mailFont(brand);
        Map<String, Object> config = draft == null && settings != null ? settings.mail() : draft;
        JavaMailSender sender = config == null ? mailSender : sender(config);
        String from = config == null ? properties.getMail().getFrom() : (String) config.get("email");
        String name = (String) brand.get("systemName");
        String logoSource = "cid:tianshu-logo";
        if (settings != null) {
            String url = (String) brand.get("logoUrl");
            if (url != null && !url.isEmpty() && String.valueOf(brand.getOrDefault("logoId", "")).isEmpty()) {
                if (url.startsWith("/") && !baseUrl().isBlank()) logoSource = java.net.URI.create(baseUrl()).resolve(url).toString();
                else if (!url.startsWith("/")) logoSource = url;
            }
        }
        String plain = title + "\n\n尊敬的" + username + "：\n" + text
                + (link == null ? "" : "\n" + link + "\n链接有效期：" + ttl + " 分钟") + PLAIN_FOOTER;
        try {
            deliver(sender, from, name, List.of(email), List.of(), title, plain,
                    html(name, (String) brand.get("subtitle"), title, username, text, link, action, ttl, logoSource, font, settings == null ? MailTheme.DEFAULT : settings.mailTheme()),
                    font, "cid:tianshu-logo".equals(logoSource) && assets != null ? assets.logo() : null, null, null);
        } catch (java.io.IOException error) {
            throw new IllegalStateException("邮件模板读取失败", error);
        }
    }

    public static boolean validBillRecipient(String email) {
        if (email == null || email.length() > 254 || !email.matches("[^\\s@,;<>]+@[^\\s@,;<>]+\\.[^\\s@,;<>]+")) return false;
        try {
            new jakarta.mail.internet.InternetAddress(email, true).validate();
            return true;
        } catch (jakarta.mail.internet.AddressException invalid) {
            return false;
        }
    }

    public void sendStatement(SystemBrandAssetService.StatementBrand brand, String email, String title,
                              String recipientName, String introduction, String plain, String tables,
                              String filename, byte[] attachment) {
        if (!validBillRecipient(email)) throw new IllegalArgumentException("请先在计费配置中设置有效的账单收件邮箱");
        sendStatement(brand, List.of(email), List.of(), title, recipientName, introduction, plain, tables, filename, attachment);
    }

    /** 有抄送时全组共用一封邮件，主送和抄送地址彼此可见。无抄送只接受单独投递。 */
    public void sendStatement(SystemBrandAssetService.StatementBrand brand, List<String> recipients, List<String> cc,
                              String title, String recipientName, String introduction, String plain, String tables,
                              String filename, byte[] attachment) {
        if (recipients == null || recipients.isEmpty() || cc == null || cc.isEmpty() && recipients.size() > 1)
            throw new IllegalArgumentException("请选择账单收件人，无抄送时请逐个投递");
        var seen = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        for (var group : List.of(recipients, cc)) {
            for (var email : group) {
                if (!validBillRecipient(email)) throw new IllegalArgumentException("账单收件或抄送邮箱无效");
                if (!seen.add(email)) throw new IllegalArgumentException("账单收件和抄送邮箱不可重复");
            }
        }
        if (!configured()) throw new IllegalStateException("请先在系统设置中配置通知邮箱");
        Map<String, Object> config = settings == null ? null : settings.mail();
        try {
            String body = renderNotification(brand.name(), brand.subtitle(), title, recipientName, introduction,
                    tables, "cid:tianshu-logo", brand.font(), brand.theme());
            deliver(config == null ? mailSender : sender(config),
                    config == null ? properties.getMail().getFrom() : (String) config.get("email"),
                    brand.name(), recipients, cc, title, plain + PLAIN_FOOTER, body, brand.font(), brand.logo(), filename, attachment);
        } catch (java.io.IOException error) {
            throw new IllegalStateException("通知邮件模板读取失败", error);
        }
    }

    private void deliver(JavaMailSender sender, String from, String name, List<String> recipients, List<String> cc, String title,
                         String plain, String body, EngineMailFont font, byte[] inlineLogo, String filename, byte[] attachment) {
        try {
            var message = sender.createMimeMessage();
            var helper = new MimeMessageHelper(message, MimeMessageHelper.MULTIPART_MODE_MIXED_RELATED, StandardCharsets.UTF_8.name());
            helper.setFrom(from, name);
            helper.setTo(recipients.toArray(String[]::new));
            if (!cc.isEmpty()) helper.setCc(cc.toArray(String[]::new));
            helper.setSubject(name + " · " + title);
            helper.setText(plain, body);
            if (inlineLogo != null) helper.addInline("tianshu-logo", new ByteArrayResource(inlineLogo), "image/png");
            helper.addInline("tianshu-font", font.file(), font.mimeType());
            if (attachment != null) helper.addAttachment(filename, new ByteArrayResource(attachment),
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
            sender.send(message);
        } catch (org.springframework.mail.MailException | jakarta.mail.MessagingException | java.io.IOException error) {
            throw new IllegalStateException("邮件发送失败，请检查服务器地址、端口、加密方式及授权码", error);
        }
    }

    private JavaMailSender sender(Map<String, Object> config) {
        var sender = new JavaMailSenderImpl();
        sender.setHost((String) config.get("host")); sender.setPort(((Number) config.get("port")).intValue());
        sender.setUsername((String) config.get("email")); sender.setPassword((String) config.get("password"));
        var props = sender.getJavaMailProperties(); props.setProperty("mail.smtp.auth", "true");
        boolean tls = "TLS".equals(config.get("encryption"));
        props.setProperty("mail.smtp.ssl.enable", String.valueOf(tls));
        props.setProperty("mail.smtp.ssl.checkserveridentity", "true");
        props.setProperty("mail.smtp.starttls.enable", String.valueOf(!tls));
        props.setProperty("mail.smtp.starttls.required", String.valueOf(!tls));
        props.setProperty("mail.smtp.connectiontimeout", "10000"); props.setProperty("mail.smtp.timeout", "10000"); props.setProperty("mail.smtp.writetimeout", "10000");
        return sender;
    }

    static String html(String name, String subtitle, String title, String username, String text, String link, String action, int ttl) throws java.io.IOException {
        return html(name, subtitle, title, username, text, link, action, ttl, "cid:tianshu-logo");
    }
    static String html(String name, String subtitle, String title, String username, String text, String link, String action, int ttl, String logoSource) throws java.io.IOException {
        return html(name, subtitle, title, username, text, link, action, ttl, logoSource, EngineMailFont.engineDefault(), MailTheme.DEFAULT);
    }

    private static String html(String name, String subtitle, String title, String username, String text, String link,
                               String action, int ttl, String logoSource, EngineMailFont font, MailTheme theme) throws java.io.IOException {
        if (!"cid:tianshu-logo".equals(logoSource)) SystemSettingsService.validateImageUrl(logoSource);
        if (link != null) {
            var uri = java.net.URI.create(link);
            if (!("https".equals(uri.getScheme()) || "http".equals(uri.getScheme())) || uri.getHost() == null || uri.getUserInfo() != null) throw new IllegalArgumentException("邮件操作链接无效");
        }
        String button = link == null ? "" : "<p style=\"padding:10px 12px;background:" + theme.month() + ";border-left:3px solid " + theme.accent() + "\">链接有效期：" + ttl
                + " 分钟</p><p><a href=\"" + escape(link) + "\" style=\"display:block;padding:12px;background:" + theme.accent() + ";color:" + theme.onAccent() + ";text-align:center;text-decoration:none;border-radius:0\">"
                + escape(action) + "</a></p><p style=\"font-size:12px;color:" + theme.muted() + "\">若非您本人操作，请忽略此邮件。请勿向他人转发此链接。</p>";
        return renderNotification(name, subtitle, title, username, text, button, logoSource, font, theme);
    }

    private static String renderNotification(String name, String subtitle, String title, String username, String text,
                                             String content, String logoSource, EngineMailFont font, MailTheme theme) throws java.io.IOException {
        String template = new ClassPathResource("brand/notification.html").getContentAsString(StandardCharsets.UTF_8);
        Map<String, String> values = new java.util.HashMap<>(theme.templateColors());
        values.putAll(Map.of("name", escape(name), "subtitle", escape(subtitle), "title", escape(title),
                "username", escape(username), "text", escape(text), "action", content, "logo", escape(logoSource), "fontstyle", escape(font.inlineCss()), "fontface", font.faceCss()));
        Matcher matcher = Pattern.compile("\\{\\{([a-z]+)}}").matcher(template);
        StringBuffer result = new StringBuffer();
        while (matcher.find()) matcher.appendReplacement(result, Matcher.quoteReplacement(values.getOrDefault(matcher.group(1), "")));
        matcher.appendTail(result); return result.toString();
    }
    private static String escape(String value) { return HtmlUtils.htmlEscape(value == null ? "" : value, StandardCharsets.UTF_8.name()); }
}
