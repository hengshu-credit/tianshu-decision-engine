package com.hengshucredit.rule.server.auth;

import org.springframework.stereotype.Component;

import jakarta.servlet.http.HttpServletRequest;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** 仅当直接对端在可信代理网段内时采纳转发地址，供访问限制与审计确认客户端来源。 */
@Component
public class TrustedClientAddressResolver {
    private final List<Cidr> trustedProxies;

    /**
     * 预先解析部署配置的可信代理网段，未配置时使用空清单。
     *
     * @param properties 项目鉴权配置
     */
    public TrustedClientAddressResolver(ProjectAuthProperties properties) {
        this.trustedProxies = parseCidrs(properties == null
                ? Collections.<String>emptyList() : properties.getTrustedProxyCidrs());
    }

    /**
     * 审计场景先解开 Spring 等请求包装，依据真实传输对端判断能否采纳代理头。
     *
     * @param request 包含实际连接对端及转发头的 HTTP 请求
     * @return 经可信链核对的客户端地址
     */
    public String resolveTransport(HttpServletRequest request) {
        while (request instanceof jakarta.servlet.http.HttpServletRequestWrapper wrapper
                && wrapper.getRequest() instanceof HttpServletRequest original) request = original;
        return resolve(request);
    }

    /**
     * 直连可信代理时从右向左检查转发链，优先选择最靠近服务的非可信来源。
     *
     * @param request 包含实际连接对端及转发头的 HTTP 请求
     * @return 规范化地址，无法解析时可为空
     */
    public String resolve(HttpServletRequest request) {
        String remote = normalizeAddress(request == null ? null : request.getRemoteAddr());
        if (remote == null || !matches(remote, trustedProxies)) return remote;
        List<String> forwarded = forwardedAddresses(request);
        if (forwarded.isEmpty()) return remote;
        forwarded.add(remote);
        for (int index = forwarded.size() - 1; index >= 0; index--) {
            String address = normalizeAddress(forwarded.get(index));
            if (address != null && !matches(address, trustedProxies)) return address;
        }
        return normalizeAddress(forwarded.get(0));
    }

    /**
     * 校验单个来源地址是否属于允许网段。
     *
     * @param address 待检查的来源地址
     * @param cidrs 允许的 IP 或 CIDR 配置列表
     * @return 任一网段匹配时为 true
     */
    public boolean matchesIp(String address, List<String> cidrs) {
        return matches(normalizeAddress(address), parseCidrs(cidrs));
    }

    /**
     * 比较主机名，通配符只接受对应后缀的子域名，空白名单不限定主机。
     *
     * @param presentedHost 请求携带的主机名
     * @param allowedHosts 可含子域名通配形式的允许列表
     * @return 未配置限制或匹配任一允许项时为 true
     */
    public boolean matchesHost(String presentedHost, List<String> allowedHosts) {
        if (allowedHosts == null || allowedHosts.isEmpty()) return true;
        String host = normalizeHost(presentedHost);
        if (host == null) return false;
        for (String allowed : allowedHosts) {
            String candidate = normalizeHost(allowed);
            if (candidate == null) continue;
            if (candidate.startsWith("*.")) {
                String suffix = candidate.substring(1);
                if (host.endsWith(suffix) && host.length() > suffix.length()) return true;
            } else if (host.equals(candidate)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 在保存访问策略前检查单个网段配置是否合法。
     *
     * @param value 单个 IP 或带前缀长度的 CIDR 文本
     * @return 地址及前缀均可解析时为 true
     */
    public static boolean isValidCidr(String value) {
        try {
            Cidr.parse(value);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * 优先读取 Forwarded 的 for 参数，缺失时按顺序读取 X-Forwarded-For。
     *
     * @param request 包含实际连接对端及转发头的 HTTP 请求
     * @return 按代理头顺序排列的地址文本
     */
    private List<String> forwardedAddresses(HttpServletRequest request) {
        String forwarded = request.getHeader("Forwarded");
        List<String> result = new ArrayList<>();
        if (forwarded != null && !forwarded.trim().isEmpty()) {
            for (String element : forwarded.split(",")) {
                for (String part : element.split(";")) {
                    String trimmed = part.trim();
                    if (trimmed.regionMatches(true, 0, "for=", 0, 4)) {
                        result.add(unquote(trimmed.substring(4).trim()));
                        break;
                    }
                }
            }
            return result;
        }
        String xff = request.getHeader("X-Forwarded-For");
        if (xff != null) Collections.addAll(result, xff.split(","));
        return result;
    }

    /**
     * 整理主机名大小写和端口表达，识别方括号包裹的地址。
     *
     * @param value 请求或白名单中的主机标识
     * @return 供域名比较的主机部分，无法提取时为空
     */
    private String normalizeHost(String value) {
        if (value == null) return null;
        String host = value.trim().toLowerCase(Locale.ROOT);
        if (host.isEmpty()) return null;
        if (host.startsWith("[")) {
            int end = host.indexOf(']');
            if (end < 0) return null;
            host = host.substring(1, end);
        } else {
            int colon = host.lastIndexOf(':');
            if (colon > 0 && host.indexOf(':') == colon && digits(host.substring(colon + 1))) {
                host = host.substring(0, colon);
            }
        }
        while (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        return host.isEmpty() ? null : host;
    }

    /**
     * 解析转发或直连地址，去掉引号、括号和端口等附加信息。
     *
     * @param value 单个对端或代理头地址
     * @return 规范的 IP 地址文本，无法解析时为空
     */
    private String normalizeAddress(String value) {
        if (value == null) return null;
        String address = unquote(value.trim());
        if (address.startsWith("[")) {
            int end = address.indexOf(']');
            if (end < 0) return null;
            address = address.substring(1, end);
        } else {
            int colon = address.lastIndexOf(':');
            if (colon > 0 && address.indexOf(':') == colon && digits(address.substring(colon + 1))) {
                address = address.substring(0, colon);
            }
        }
        byte[] bytes = literalAddress(address);
        if (bytes == null) return null;
        try {
            return InetAddress.getByAddress(bytes).getHostAddress();
        } catch (UnknownHostException e) {
            return null;
        }
    }

    /**
     * 把候选地址解析为字节，再逐个比较已解析的网段。
     *
     * @param address 单个来源地址
     * @param cidrs 经过校验的网段集合
     * @return 地址有效且命中至少一个网段时为 true
     */
    private boolean matches(String address, List<Cidr> cidrs) {
        byte[] bytes = literalAddress(address);
        if (bytes == null) return false;
        for (Cidr cidr : cidrs) if (cidr.matches(bytes)) return true;
        return false;
    }

    /**
     * 将可信代理或白名单项逐一转换为网络前缀。
     *
     * @param values IP 或网段字符串集合
     * @return 可复用的网段列表，未提供配置时为空列表
     */
    private List<Cidr> parseCidrs(List<String> values) {
        List<Cidr> result = new ArrayList<>();
        if (values == null) return result;
        for (String value : values) result.add(Cidr.parse(value));
        return result;
    }

    /**
     * 只处理字面 IP 地址，校验 IPv4 各段及 IPv6 的字节长度。
     *
     * @param value 不含端口的地址文本
     * @return 地址字节，主机名或非法地址返回 null
     */
    private static byte[] literalAddress(String value) {
        if (value == null || value.isEmpty()) return null;
        if (value.indexOf(':') >= 0) {
            if (!value.matches("[0-9A-Fa-f:.]+")) return null;
            try {
                byte[] bytes = InetAddress.getByName(value).getAddress();
                return bytes.length == 16 ? bytes : null;
            } catch (UnknownHostException e) {
                return null;
            }
        }
        String[] parts = value.split("\\.", -1);
        if (parts.length != 4) return null;
        byte[] bytes = new byte[4];
        for (int index = 0; index < parts.length; index++) {
            if (!digits(parts[index])) return null;
            int number;
            try {
                number = Integer.parseInt(parts[index]);
            } catch (NumberFormatException e) {
                return null;
            }
            if (number < 0 || number > 255) return null;
            bytes[index] = (byte) number;
        }
        return bytes;
    }

    /**
     * 检查端口或地址段是否完全由数字组成。
     *
     * @param value 需要判断的文本片段
     * @return 非空且每个字符均为数字时为 true
     */
    private static boolean digits(String value) {
        if (value == null || value.isEmpty()) return false;
        for (int index = 0; index < value.length(); index++) {
            if (!Character.isDigit(value.charAt(index))) return false;
        }
        return true;
    }

    /**
     * 移除代理地址外层成对的双引号。
     *
     * @param value 从请求头取得的地址片段
     * @return 去除包裹后的内容，未成对时保留原值
     */
    private String unquote(String value) {
        return value != null && value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")
                ? value.substring(1, value.length() - 1) : value;
    }

    /** 解析完成的网络前缀。匹配时先比较地址族，再从高位开始核对指定位数。 */
    private static class Cidr {
        private final byte[] network;
        private final int prefix;

        /**
         * 保存地址字节和已校验的掩码长度。
         *
         * @param network IPv4 或 IPv6 的网络地址字节
         * @param prefix 参与比较的高位数量
         */
        private Cidr(byte[] network, int prefix) {
            this.network = network;
            this.prefix = prefix;
        }

        /**
         * 将 IP 或 CIDR 转换成可匹配的网段，单地址采用完整前缀。
         *
         * @param value 单个地址或网段配置
         * @return 已解析网段，地址或长度不合法时抛出参数错误
         */
        private static Cidr parse(String value) {
            if (value == null || value.trim().isEmpty()) throw new IllegalArgumentException("CIDR 不能为空");
            String[] parts = value.trim().split("/", -1);
            if (parts.length > 2) throw new IllegalArgumentException("CIDR 格式错误");
            byte[] address = literalAddress(parts[0]);
            if (address == null) throw new IllegalArgumentException("IP 地址格式错误");
            int max = address.length * 8;
            int prefix = parts.length == 1 ? max : parsePrefix(parts[1], max);
            byte[] network = address.clone();
            for (int bit = prefix; bit < max; bit++) {
                network[bit / 8] = (byte) (network[bit / 8] & ~(1 << (7 - bit % 8)));
            }
            return new Cidr(network, prefix);
        }

        /**
         * 将十进制前缀约束到相应地址族允许的位数。
         *
         * @param value 斜杠后的数字文本
         * @param max 地址族的总位数
         * @return 已经检查范围的前缀长度
         */
        private static int parsePrefix(String value, int max) {
            try {
                int prefix = Integer.parseInt(value);
                if (prefix < 0 || prefix > max) throw new IllegalArgumentException("CIDR 前缀越界");
                return prefix;
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("CIDR 前缀格式错误", e);
            }
        }

        /**
         * 逐位核对网络前缀，长度不同的地址族不能相互命中。
         *
         * @param address 已解析的客户端地址字节
         * @return 给定地址属于当前网段时为 true
         */
        private boolean matches(byte[] address) {
            if (address == null || address.length != network.length) return false;
            for (int bit = 0; bit < prefix; bit++) {
                int mask = 1 << (7 - bit % 8);
                if ((address[bit / 8] & mask) != (network[bit / 8] & mask)) return false;
            }
            return true;
        }
    }
}
