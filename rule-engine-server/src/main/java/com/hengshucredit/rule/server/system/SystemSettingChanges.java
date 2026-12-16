package com.hengshucredit.rule.server.system;

import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.governance.ResourceSnapshot;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/** 只把表单位置和固定选项交给操作日志。自由文本、地址、凭据和快照都不进入审计上下文。 */
public record SystemSettingChanges(String groupId, List<String> fields) {
    private static final String ATTRIBUTE = SystemSettingChanges.class.getName();
    private static final Map<String, String> OPTIONS = Map.of(
            "DIAGONAL", "斜向平铺", "HORIZONTAL", "水平平铺", "VERTICAL", "竖向平铺",
            "SPARSE", "稀疏", "NORMAL", "标准", "DENSE", "密集",
            "STARTTLS", "STARTTLS", "TLS", "SSL / TLS");

    static void capture(long id, Supplier<ResourceSnapshot> effective, ResourceSnapshot proposed) {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs)) return;
        var request = attrs.getRequest();
        String path = request.getRequestURI();
        if (!path.equals("/api/rule/system/settings/brand") && !path.startsWith("/api/rule/governance/")) return;
        var before = effective.get();
        var old = CanonicalJson.readMap(before.snapshotJson());
        var next = CanonicalJson.readMap(proposed.snapshotJson());
        var fields = new ArrayList<String>();
        switch (SystemSettingsService.GROUPS.get(id)) {
            case "brand" -> {
                field(fields, old, next, "systemName", "系统名称");
                field(fields, old, next, "subtitle", "系统副标题");
                if (changed(old, next, "logoId") || changed(old, next, "logoUrl")) fields.add("系统 Logo");
                if (changed(old, next, "faviconId") || changed(old, next, "faviconUrl")) fields.add("浏览器图标");
                var previousFont = map(old.get("font"));
                var font = map(next.get("font"));
                field(fields, previousFont, font, "source", "引擎字体 / 字体来源");
                field(fields, previousFont, font, "family", "引擎字体 / 本机字体名称");
                field(fields, previousFont, font, "assetId", "引擎字体 / 字体文件");
                field(fields, previousFont, font, "face", "引擎字体 / 子字体");
                field(fields, previousFont, font, "instance", "引擎字体 / 字体样式");
                field(fields, old, next, "watermarkEnabled", "页面水印 / 开关");
                field(fields, old, next, "watermarkContent", "页面水印 / 水印内容");
                field(fields, old, next, "watermarkTransparency", "页面水印 / 透明度");
                field(fields, old, next, "watermarkLayout", "页面水印 / 排列方式");
                field(fields, old, next, "watermarkDensity", "页面水印 / 密度");
            }
            case "mail" -> {
                field(fields, old, next, "email", "通知邮箱");
                field(fields, old, next, "host", "SMTP 服务器");
                field(fields, old, next, "port", "端口");
                field(fields, old, next, "encryption", "连接加密");
                if (!Objects.equals(before.secretDigest(), proposed.secretDigest())) fields.add("邮箱授权码 / SMTP 密码");
            }
            case "access" -> {
                field(fields, old, next, "singleSessionEnabled", "单点登录");
                field(fields, old, next, "registrationEnabled", "允许新用户注册");
                field(fields, old, next, "passwordRecoveryEnabled", "允许通过邮箱找回密码");
                field(fields, old, next, "baseUrl", "控制台访问地址");
                field(fields, old, next, "verificationTtlMinutes", "注册验证有效期");
                field(fields, old, next, "passwordResetTtlMinutes", "密码重置有效期");
            }
            case "codes" -> {
                field(fields, old, next, "enabled", "启用对外映射");
                var left = map(old.get("mappings"));
                var right = map(next.get("mappings"));
                for (var status : PlatformCode.values()) {
                    String code = status.code();
                    var a = map(left.get(code));
                    var b = map(right.get(code));
                    if (changedText(a, b, "code")) fields.add(code + " / 对外 code");
                    if (changedText(a, b, "message")) fields.add(code + " / 对外描述");
                }
                if (fields.isEmpty() && changed(old, next, "mappings")) fields.add("结果码映射表");
            }
        }
        request.setAttribute(ATTRIBUTE, new SystemSettingChanges(Long.toString(id), List.copyOf(fields)));
    }

    private static Map<?, ?> map(Object raw) {
        return raw instanceof Map<?, ?> value ? value : Map.of();
    }

    private static boolean changedText(Map<?, ?> old, Map<?, ?> next, String key) {
        return !Objects.toString(old.get(key), "").equals(Objects.toString(next.get(key), ""));
    }

    private static boolean changed(Map<?, ?> old, Map<?, ?> next, String key) {
        return !Objects.equals(old.get(key), next.get(key));
    }

    private static void field(List<String> fields, Map<?, ?> old, Map<?, ?> next, String key, String label) {
        if (!changed(old, next, key)) return;
        String from = display(key, old.get(key)), to = display(key, next.get(key));
        fields.add(from == null || to == null ? label : label + "（" + from + " → " + to + "）");
    }

    private static String display(String key, Object value) {
        return switch (key) {
            case "singleSessionEnabled", "registrationEnabled", "passwordRecoveryEnabled", "watermarkEnabled", "enabled" ->
                    value instanceof Boolean flag ? flag ? "开启" : "关闭" : null;
            case "watermarkTransparency" -> value instanceof Integer n ? n + "%" : null;
            case "verificationTtlMinutes", "passwordResetTtlMinutes" -> value instanceof Integer n ? n + " 分钟" : null;
            case "watermarkLayout", "watermarkDensity", "encryption" -> value instanceof String text ? OPTIONS.get(text) : null;
            default -> null;
        };
    }

    /** 按完整字段收尾，避免长列表被数据库摘要长度限制截断到半个字段。 */
    public static String summary(HttpServletRequest request, String targetId, String action, int limit) {
        if (!(request.getAttribute(ATTRIBUTE) instanceof SystemSettingChanges changes)
                || !changes.groupId.equals(targetId)) return action;
        var fields = changes.fields;
        if (fields.isEmpty()) return action + " · 无字段变化";
        String prefix = action + " · ";
        for (int count = fields.size(); count > 0; count--) {
            String text = prefix + String.join("、", fields.subList(0, count));
            if (count < fields.size()) text += "等 " + fields.size() + " 项";
            if (text.length() <= limit) return text;
        }
        return action;
    }
}
