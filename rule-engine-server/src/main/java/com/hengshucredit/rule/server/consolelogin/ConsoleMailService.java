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

/** 为控制台发送账户验证、找回、系统通知和账单邮件。按生效配置或测试草稿选择发件服务，品牌模板同时支持纯文本和 HTML。 */
@Service
public class ConsoleMailService {
    private static final String PLAIN_FOOTER = "\n\n如有任何问题，欢迎随时沟通。\n\n顺颂商祺！\nhscredit@hengshucredit.com\n上海衡枢真信科技有限公司\n\nHENGSHU CREDIT · 鉴真伪，斟信用，衡风险，枢定策\nhttps://www.hengshucredit.com";
    @Autowired(required = false) private JavaMailSender mailSender;
    @Autowired(required = false) private SystemSettingsService settings;
    @Autowired(required = false) private SystemBrandAssetService assets;
    @Resource private RuleEngineConsoleLoginProperties properties;

    /**
     * 判断生效邮件配置或已有发送器是否具备必要发件参数。
     *
     * @return 所需配置已提供时为 true，不执行网络试发
     */
    public boolean configured() {
        if (settings == null) return mailSender != null && properties.getMail() != null
                && properties.getMail().getFrom() != null && !properties.getMail().getFrom().isBlank();
        Map<String, Object> config = settings.mail();
        return !String.valueOf(config.get("email")).isBlank() && !String.valueOf(config.get("host")).isBlank()
                && config.get("password") instanceof String password && !password.isBlank();
    }
    /**
     * 向目标邮箱发送激活或验证链接，使用当前验证期限。
     *
     * @param email 单个接收邮箱
     * @param username 收件人称呼
     * @param link 可选的可信操作链接
     */
    public void sendVerification(String email, String username, String link) {
        send(email, "账户邮箱验证", username, "请验证您的邮箱以完成账户激活，之后由管理员为您分配业务权限。",
                link, "验证邮箱并激活", verificationTtlMinutes(), null);
    }
    /**
     * 向已确认的邮箱发送限时密码重置邮件。
     *
     * @param email 单个接收邮箱
     * @param username 收件人称呼
     * @param link 可选的可信操作链接
     */
    public void sendPasswordReset(String email, String username, String link) {
        send(email, "密码重置通知", username, "我们收到了您的密码重置请求，请点击下方按钮设置新密码。",
                link, "设置新密码", passwordResetTtlMinutes(), null);
    }
    /**
     * 使用待测试配置发送一封通知样式测试邮件，未另外指定基线快照。
     *
     * @param recipient 测试收件人地址
     * @param config 邮件服务器与发件账号配置
     */
    public void test(String recipient, Map<String, Object> config) {
        test(recipient, config, null);
    }
    /**
     * 从草稿和基准配置解析本次发件参数并实际试发，保留正式配置。
     *
     * @param recipient 测试收件人地址
     * @param config 邮件服务器与发件账号配置
     * @param base 恢复未修改凭据等设置所需的基准快照
     */
    public void test(String recipient, Map<String, Object> config, com.hengshucredit.rule.server.governance.ResourceSnapshot base) {
        if (settings == null) throw new IllegalStateException("邮件配置服务未就绪");
        send(recipient, "通知邮箱测试", "管理员", "您已收到通知邮箱测试邮件，系统后续通知将使用同一邮箱及品牌版式。",
                null, null, 0, settings.mailDraft(config, base));
    }
    /**
     * 以管理员称呼发送不带操作链接的系统通知。
     *
     * @param email 单个接收邮箱
     * @param title 邮件主题
     * @param text 正文提示文本
     */
    public void sendSystemNotification(String email, String title, String text) {
        send(email, title, "管理员", text, null, null, 0, null);
    }
    /**
     * 为邮件生成操作链接取得可信站点地址。
     *
     * @return 优先取系统设置中的根地址，未接入时取部署配置
     */
    public String baseUrl() { return settings == null ? properties.getMail().getBaseUrl() : (String) settings.access().get("baseUrl"); }
    /**
     * 查询系统是否开放邮件注册。
     *
     * @return 当前采用的注册开关
     */
    public boolean registrationEnabled() { return settings == null ? properties.isRegistrationEnabled() : Boolean.TRUE.equals(settings.access().get("registrationEnabled")); }
    /**
     * 查询是否启用通过邮件找回密码。
     *
     * @return 当前密码恢复开关
     */
    public boolean passwordRecoveryEnabled() { return settings == null ? properties.isPasswordRecoveryEnabled() : Boolean.TRUE.equals(settings.access().get("passwordRecoveryEnabled")); }
    /**
     * 读取邮件模板展示的邮箱验证有效期。
     *
     * @return 验证链接的有效分钟数
     */
    public int verificationTtlMinutes() { return settings == null ? properties.getMail().getVerificationTtlMinutes() : ((Number) settings.access().get("verificationTtlMinutes")).intValue(); }
    /**
     * 获取重置邮件使用的期限提示。
     *
     * @return 找回链接的有效分钟数
     */
    public int passwordResetTtlMinutes() { return settings == null ? properties.getMail().getPasswordResetTtlMinutes() : ((Number) settings.access().get("passwordResetTtlMinutes")).intValue(); }

    /**
     * 校验收件地址并按品牌模板生成普通通知，指定草稿时用其发件设置实际投递。
     *
     * @param email 单个接收邮箱
     * @param title 邮件主题
     * @param username 收件人称呼
     * @param text 正文提示文本
     * @param link 可选的可信操作链接
     * @param action 操作按钮文字
     * @param ttl 链接有效分钟数
     * @param draft 仅测试时使用的候选配置，空值使用生效配置
     */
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

    /**
     * 校验单个账单收件邮箱，拒绝多个地址混在同一字段中。
     *
     * @param email 单个接收邮箱
     * @return 邮箱格式及长度均通过校验时为 true
     */
    public static boolean validBillRecipient(String email) {
        if (email == null || email.length() > 254 || !email.matches("[^\\s@,;<>]+@[^\\s@,;<>]+\\.[^\\s@,;<>]+")) return false;
        try {
            new jakarta.mail.internet.InternetAddress(email, true).validate();
            return true;
        } catch (jakarta.mail.internet.AddressException invalid) {
            return false;
        }
    }

    /**
     * 检查单个收件人后按无抄送模式独立发送账单和附件。
     *
     * @param brand 账单使用的品牌、标志、字体和配色
     * @param email 单个接收邮箱
     * @param title 邮件主题
     * @param recipientName 邮件正文中的收件称呼
     * @param introduction 账单导读说明
     * @param plain 纯文本版账单说明
     * @param tables 服务端生成的账单表格 HTML
     * @param filename 账单附件文件名
     * @param attachment 账单附件的原始字节
     */
    public void sendStatement(SystemBrandAssetService.StatementBrand brand, String email, String title,
                              String recipientName, String introduction, String plain, String tables,
                              String filename, byte[] attachment) {
        if (!validBillRecipient(email)) throw new IllegalArgumentException("请先在计费配置中设置有效的账单收件邮箱");
        sendStatement(brand, List.of(email), List.of(), title, recipientName, introduction, plain, tables, filename, attachment);
    }

    /**
     * 检查主送与抄送地址，忽略大小写后有重复项时拒绝发送。有抄送时全组共享邮件并互见地址，无抄送时只允许单独投递。
     *
     * @param brand 账单使用的品牌、标志、字体和配色
     * @param recipients 主送地址清单
     * @param cc 抄送地址清单
     * @param title 邮件主题
     * @param recipientName 邮件正文中的收件称呼
     * @param introduction 账单导读说明
     * @param plain 纯文本版账单说明
     * @param tables 服务端生成的账单表格 HTML
     * @param filename 账单附件文件名
     * @param attachment 账单附件的原始字节
     */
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

    /**
     * 组装 MIME 邮件及内嵌资源和可选附件并发送，投递异常转为可处理的发送错误。
     *
     * @param sender 按生效或测试配置选择的发件服务
     * @param from 发件邮箱地址
     * @param name 邮件展示的系统品牌名称
     * @param recipients 主送地址清单
     * @param cc 抄送地址清单
     * @param title 邮件主题
     * @param plain 纯文本版账单说明
     * @param body 已渲染的 HTML 正文
     * @param font 邮件文本与内嵌字体配置
     * @param inlineLogo 作为内嵌资源发送的品牌标志
     * @param filename 账单附件文件名
     * @param attachment 账单附件的原始字节
     */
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

    /**
     * 用当前邮件服务器、传输和认证设置构造发送器。
     *
     * @param config 邮件服务器与发件账号配置
     * @return 可执行本次 SMTP 投递的邮件发送器
     */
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

    /**
     * 用内嵌品牌标志生成通知邮件。
     *
     * @param name 邮件展示的系统品牌名称
     * @param subtitle 品牌副标题
     * @param title 邮件主题
     * @param username 收件人称呼
     * @param text 正文提示文本
     * @param link 可选的可信操作链接
     * @param action 操作按钮文字
     * @param ttl 链接有效分钟数
     * @return 填好标题、称呼及可选动作按钮的 HTML 正文
     * @throws java.io.IOException 渲染通知邮件失败
     */
    static String html(String name, String subtitle, String title, String username, String text, String link, String action, int ttl) throws java.io.IOException {
        return html(name, subtitle, title, username, text, link, action, ttl, "cid:tianshu-logo");
    }
    /**
     * 指定标志来源生成通知，字体与配色沿用默认设置。
     *
     * @param name 邮件展示的系统品牌名称
     * @param subtitle 品牌副标题
     * @param title 邮件主题
     * @param username 收件人称呼
     * @param text 正文提示文本
     * @param link 可选的可信操作链接
     * @param action 操作按钮文字
     * @param ttl 链接有效分钟数
     * @param logoSource 内嵌标志标识或受支持的图片地址
     * @return 用于发送的 HTML 正文
     * @throws java.io.IOException 渲染通知邮件失败
     */
    static String html(String name, String subtitle, String title, String username, String text, String link, String action, int ttl, String logoSource) throws java.io.IOException {
        return html(name, subtitle, title, username, text, link, action, ttl, logoSource, EngineMailFont.engineDefault(), MailTheme.DEFAULT);
    }

    /**
     * 校验图片与操作链接，按需添加有效期和按钮后渲染通知。
     *
     * @param name 邮件展示的系统品牌名称
     * @param subtitle 品牌副标题
     * @param title 邮件主题
     * @param username 收件人称呼
     * @param text 正文提示文本
     * @param link 可选的可信操作链接
     * @param action 操作按钮文字
     * @param ttl 链接有效分钟数
     * @param logoSource 内嵌标志标识或受支持的图片地址
     * @param font 邮件文本与内嵌字体配置
     * @param theme 邮件配色设置
     * @return 按给定品牌样式生成的邮件 HTML
     * @throws java.io.IOException 渲染通知邮件失败
     */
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

    /**
     * 读取通知模板并转义文本占位符，将已生成的受信 HTML 内容嵌入相应位置。
     *
     * @param name 邮件展示的系统品牌名称
     * @param subtitle 品牌副标题
     * @param title 邮件主题
     * @param username 收件人称呼
     * @param text 正文提示文本
     * @param content 服务端构建的按钮或账单表格片段
     * @param logoSource 内嵌标志标识或受支持的图片地址
     * @param font 邮件文本与内嵌字体配置
     * @param theme 邮件配色设置
     * @return 可以直接交给投递器的 HTML 正文
     * @throws java.io.IOException 渲染通知邮件失败
     */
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
    /**
     * 转义写入邮件模板的动态文本。
     *
     * @param value 待展示的文本值
     * @return 适合嵌入 HTML 的文本，null 转为空串
     */
    private static String escape(String value) { return HtmlUtils.htmlEscape(value == null ? "" : value, StandardCharsets.UTF_8.name()); }
}
