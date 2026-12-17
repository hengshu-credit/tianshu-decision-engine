package com.hengshucredit.rule.server.auth;

import com.alibaba.fastjson.JSON;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** 单项鉴权配置的入口白名单和执行保护策略。解析与保存时统一检查地址、突发容量、并发和总超时。 */
public class ProjectAccessPolicy {
    private static final Pattern HOST_LABEL = Pattern.compile(
            "^[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?$");
    private List<String> ipWhitelist = new ArrayList<>();
    private List<String> hostWhitelist = new ArrayList<>();
    private int qps;
    private int burst;
    private int maxConcurrent;
    private int requestTimeoutMs;

    /**
     * 读取持久化策略并执行校验，空配置按默认策略处理。
     *
     * @param json 访问策略 JSON 文本，允许空白
     * @return 完成默认值补齐的策略对象
     */
    public static ProjectAccessPolicy parse(String json) {
        ProjectAccessPolicy policy = json == null || json.trim().isEmpty()
                ? new ProjectAccessPolicy() : JSON.parseObject(json, ProjectAccessPolicy.class);
        if (policy == null) policy = new ProjectAccessPolicy();
        policy.validate();
        return policy;
    }

    /**
     * 先检查策略并补足默认突发容量，再生成持久化内容。
     *
     * @return 当前策略的 JSON 文本
     */
    public String toJson() {
        validate();
        return JSON.toJSONString(this);
    }

    /** 初始化缺失的白名单，校验条目数与各项限制。启用限速且未设突发容量时取每秒速率。 */
    public void validate() {
        if (ipWhitelist == null) ipWhitelist = new ArrayList<>();
        if (hostWhitelist == null) hostWhitelist = new ArrayList<>();
        if (ipWhitelist.size() > 256) throw new IllegalArgumentException("IP 白名单最多 256 项");
        if (hostWhitelist.size() > 256) throw new IllegalArgumentException("Host 白名单最多 256 项");
        for (String cidr : ipWhitelist) {
            if (!TrustedClientAddressResolver.isValidCidr(cidr)) {
                throw new IllegalArgumentException("IP 白名单不是合法 IP/CIDR: " + cidr);
            }
        }
        for (String host : hostWhitelist) validateHost(host);
        if (qps < 0 || qps > 100000) throw new IllegalArgumentException("qps 必须在 0 到 100000 之间");
        if (burst < 0 || burst > 1000000) throw new IllegalArgumentException("burst 必须在 0 到 1000000 之间");
        if (qps > 0 && burst == 0) burst = qps;
        if (qps > 0 && burst < qps) throw new IllegalArgumentException("burst 不能小于 qps");
        if (maxConcurrent < 0 || maxConcurrent > 10000) {
            throw new IllegalArgumentException("maxConcurrent 必须在 0 到 10000 之间");
        }
        if (requestTimeoutMs != 0 && (requestTimeoutMs < 100 || requestTimeoutMs > 600000)) {
            throw new IllegalArgumentException("requestTimeoutMs 必须为 0 或 100 到 600000 毫秒");
        }
    }

    /**
     * 检查单条 Host 白名单的标签长度和通配符位置，拒绝协议、路径及端口。
     *
     * @param host 域名或以星号和点开头的子域名模式
     */
    private void validateHost(String host) {
        if (host == null || host.trim().isEmpty()) throw new IllegalArgumentException("Host 白名单不能为空");
        String value = host.trim();
        if (value.contains("://") || value.contains("/") || value.contains(":")
                || (value.contains("*") && !value.startsWith("*."))
                || value.substring(value.startsWith("*.") ? 2 : 0).contains("*")) {
            throw new IllegalArgumentException("Host 白名单格式不合法: " + host);
        }
        String hostname = value.startsWith("*.") ? value.substring(2) : value;
        if (hostname.length() > 253) {
            throw new IllegalArgumentException("Host 白名单格式不合法: " + host);
        }
        for (String label : hostname.split("\\.", -1)) {
            if (!HOST_LABEL.matcher(label).matches()) {
                throw new IllegalArgumentException("Host 白名单格式不合法: " + host);
            }
        }
    }

    /**
     * 取出调用方地址限制。
     *
     * @return 允许的 IP 地址或网段列表
     */
    public List<String> getIpWhitelist() { return ipWhitelist; }
    /**
     * 替换地址限制，具体格式由 validate 校验。
     *
     * @param ipWhitelist 允许的 IP 或 CIDR 条目列表
     */
    public void setIpWhitelist(List<String> ipWhitelist) { this.ipWhitelist = ipWhitelist; }
    /**
     * 读取入口域名限制。
     *
     * @return 允许访问的主机名及通配模式
     */
    public List<String> getHostWhitelist() { return hostWhitelist; }
    /**
     * 设置域名白名单，保存时再校验格式。
     *
     * @param hostWhitelist 允许的主机名或子域名模式
     */
    public void setHostWhitelist(List<String> hostWhitelist) { this.hostWhitelist = hostWhitelist; }
    /**
     * 获取令牌桶的补充速率。
     *
     * @return 每秒允许的请求数，0 表示不限制速率
     */
    public int getQps() { return qps; }
    /**
     * 指定鉴权凭据的持续请求速率。
     *
     * @param qps 每秒请求上限，0 关闭速率限制
     */
    public void setQps(int qps) { this.qps = qps; }
    /**
     * 查询令牌桶最多可累积的请求额度。
     *
     * @return 突发容量，未显式配置时在校验阶段按 QPS 补齐
     */
    public int getBurst() { return burst; }
    /**
     * 指定瞬时可消费的令牌上限。
     *
     * @param burst 启用限速后不得小于 QPS，0 表示使用默认容量
     */
    public void setBurst(int burst) { this.burst = burst; }
    /**
     * 读取当前凭据可同时执行的请求上限。
     *
     * @return 并发许可数，0 表示不限制
     */
    public int getMaxConcurrent() { return maxConcurrent; }
    /**
     * 设置同一鉴权配置可占用的并发名额。
     *
     * @param maxConcurrent 并发请求上限，0 表示不限制
     */
    public void setMaxConcurrent(int maxConcurrent) { this.maxConcurrent = maxConcurrent; }
    /**
     * 读取一次业务请求的超时预算。
     *
     * @return 毫秒数，0 表示未单独配置
     */
    public int getRequestTimeoutMs() { return requestTimeoutMs; }
    /**
     * 设置凭据级请求总时限。
     *
     * @param requestTimeoutMs 0 或 100 到 600000 之间的毫秒数
     */
    public void setRequestTimeoutMs(int requestTimeoutMs) { this.requestTimeoutMs = requestTimeoutMs; }
}
