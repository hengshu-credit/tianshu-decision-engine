package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.model.entity.RuleSftpDatasource;
import com.hengshucredit.rule.server.mapper.RuleSftpDatasourceMapper;
import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.Session;
import com.jcraft.jsch.SftpException;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Service;

import jakarta.annotation.Resource;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URL;
import java.net.HttpURLConnection;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;

/**
 * 基于 JSch ChannelSftp 的轻量连接池。Session/Channel 均只被一个借用者使用，
 * 读取完成后归还池中；数据源更新或删除时由 refresh 立即关闭旧池。
 */
@Service
public class SftpConnectPools implements DisposableBean {
    static final int MAX_SAFE_FILE_SIZE_BYTES = 256 * 1024 * 1024;
    @Resource
    private RuleSftpDatasourceMapper datasourceMapper;

    private final ConcurrentMap<Long, SftpPoolHolder> pools = new ConcurrentHashMap<>();
    private volatile boolean closed;

    /** 仅供一次指定业务版本的读写使用，调用方负责在请求结束时销毁连接。 */
    public SftpConnectPools isolated(RuleSftpDatasource selected) {
        if (closed || selected.getId() == null || !Integer.valueOf(1).equals(selected.getStatus()))
            throw new IllegalArgumentException("指定的 SFTP 数据源不可用");
        var result = new SftpConnectPools();
        result.pools.put(selected.getId(), result.new SftpPoolHolder(result.normalized(selected)));
        return result;
    }

    /**
     * 从连接池借用通道读取远端文件。
     *
     * @param datasourceId 数据源主键
     * @param remotePath 远程路径
     * @return 文件的字节数组
     * @throws Exception 建立SFTP通道或访问远端文件失败
     */
    public byte[] readFile(Long datasourceId, String remotePath) throws Exception {
        return readFileWithRetry(datasourceId, remotePath, 2, 200, 2D).content();
    }

    /**
     * 通过已授权通道上传文件。
     *
     * @param datasourceId 数据源主键
     * @param remotePath 远程路径
     * @param content 资源内容
     * @throws Exception 建立SFTP通道或访问远端文件失败
     */
    public void uploadFile(Long datasourceId, String remotePath, byte[] content) throws Exception {
        uploadFileWithRetry(datasourceId, remotePath, content, 2, 200, 2D);
    }

    /**
     * 按可重试条件重新尝试上传。调用入口见 {@code uploadFile}。
     *
     * @param datasourceId 数据源主键
     * @param remotePath 远程路径
     * @param content 资源内容
     * @param retryCount 重试数量
     * @param backoffMs 退避，单位为毫秒
     * @param backoffMultiplier 退避倍率
     * @throws IllegalArgumentException 待上传文件不能为空
     */
    public void uploadFileWithRetry(Long datasourceId, String remotePath, byte[] content, int retryCount,
                                    long backoffMs, double backoffMultiplier) throws Exception {
        if (content == null || content.length == 0) throw new IllegalArgumentException("待上传文件不能为空");
        int retries = Math.max(0, Math.min(5, retryCount));
        long delay = Math.max(0, Math.min(60000, backoffMs));
        double multiplier = Math.max(1D, Math.min(5D, backoffMultiplier));
        Exception last = null;
        for (int attempt = 0; attempt <= retries; attempt++) {
            try {
                RequestDeadlineContext.check();
                uploadFileOnce(datasourceId, remotePath, content);
                return;
            } catch (Exception failure) {
                last = failure;
                if (attempt >= retries || !isRetryable(failure)) throw failure;
                RequestDeadlineContext.check();
                if (delay > 0) {
                    long sleepMs = Math.min(delay, Math.max(1, RequestDeadlineContext.remainingMillis()));
                    try {
                        Thread.sleep(sleepMs);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw interrupted;
                    }
                }
                delay = Math.min(60000, Math.max(delay + 1, (long) Math.ceil(delay * multiplier)));
            }
        }
        throw last == null ? new IllegalStateException("SFTP文件上传失败") : last;
    }

    /**
     * 从业务系统提供的 HTTP(S) 地址读取文件，大小和超时均受本次配置限制。
     *
     * @param address 地址
     * @param maxBytes 最大字节数
     * @param timeoutMs 超时时间，单位为毫秒
     * @return 文件地址的字节数组
     * @throws Exception 建立SFTP通道或访问远端文件失败
     */
    public byte[] readFileAddress(String address, int maxBytes, int timeoutMs) throws Exception {
        if (address == null || address.isBlank()) throw new IllegalArgumentException("业务文件地址不能为空");
        URI uri = URI.create(address.trim());
        if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null || uri.getUserInfo() != null) {
            throw new IllegalArgumentException("业务文件地址仅支持合法 HTTP(S) URL");
        }
        int timeout = Math.max(100, Math.min(300000, timeoutMs));
        HttpURLConnection connection = null;
        try {
            RequestDeadlineContext.check();
            connection = (HttpURLConnection) new URL(uri.toString()).openConnection();
            connection.setRequestMethod("GET");
            connection.setRequestProperty("User-Agent", "Tianshu-Decision-Engine/1.0");
            connection.setInstanceFollowRedirects(true);
            int remaining = RequestDeadlineContext.remainingMillis();
            int effectiveTimeout = Math.min(timeout, remaining == Integer.MAX_VALUE ? timeout : Math.max(100, remaining));
            connection.setConnectTimeout(effectiveTimeout);
            connection.setReadTimeout(effectiveTimeout);
            connection.connect();
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) throw new IllegalArgumentException("业务文件下载失败，HTTP状态码：" + status);
            long contentLength = connection.getContentLengthLong();
            if (contentLength > maxBytes) throw new IllegalArgumentException("业务文件超过单文件读取上限：" + maxBytes + " 字节");
            try (InputStream input = connection.getInputStream()) {
                return readLimited(input, maxBytes);
            }
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    /**
     * 读取失败时区分连接错误和业务错误再决定是否重试。调用入口见 {@code readFile}。
     *
     * @param datasourceId 数据源主键
     * @param remotePath 远程路径
     * @param retryCount 重试数量
     * @param backoffMs 退避，单位为毫秒
     * @param backoffMultiplier 退避倍率
     * @return 读取结果
     * @throws Exception 建立SFTP通道或访问远端文件失败
     */
    public ReadResult readFileWithRetry(Long datasourceId, String remotePath, int retryCount,
                                        long backoffMs, double backoffMultiplier) throws Exception {
        int retries = Math.max(0, Math.min(5, retryCount));
        long delay = Math.max(0, Math.min(60000, backoffMs));
        double multiplier = Math.max(1D, Math.min(5D, backoffMultiplier));
        Exception last = null;
        for (int attempt = 0; attempt <= retries; attempt++) {
            try {
                RequestDeadlineContext.check();
                return new ReadResult(readFileOnce(datasourceId, remotePath), attempt);
            } catch (Exception failure) {
                last = failure;
                if (attempt >= retries || !isRetryable(failure)) throw failure;
                RequestDeadlineContext.check();
                if (delay > 0) {
                    long sleepMs = Math.min(delay, Math.max(1, RequestDeadlineContext.remainingMillis()));
                    try {
                        Thread.sleep(sleepMs);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw interrupted;
                    }
                }
                delay = Math.min(60000, Math.max(delay + 1, (long) Math.ceil(delay * multiplier)));
            }
        }
        throw last == null ? new IllegalStateException("SFTP文件读取失败") : last;
    }

    /**
     * 使用一次通道租用读取文件。供 {@code readFileWithRetry} 使用。
     *
     * @param datasourceId 数据源主键
     * @param remotePath 远程路径
     * @return 文件单次的字节数组
     * @throws Exception 建立SFTP通道或访问远端文件失败
     */
    protected byte[] readFileOnce(Long datasourceId, String remotePath) throws Exception {
        if (datasourceId == null) throw new IllegalArgumentException("SFTP数据源ID不能为空");
        SftpPoolHolder holder = pool(datasourceId);
        String path = remotePath(remotePath, holder.datasource);
        PooledChannel pooled = holder.borrow();
        boolean reusable = true;
        try {
            ChannelSftp channel = pooled.channel;
            SftpATTRSInfo stat = stat(channel, path);
            int maxBytes = holder.datasource.getMaxFileSizeBytes();
            if (stat.size > maxBytes) {
                throw new IllegalArgumentException("SFTP文件超过单文件读取上限：" + maxBytes + " 字节");
            }
            try (InputStream input = channel.get(path)) {
                return readLimited(input, maxBytes);
            }
        } catch (Exception e) {
            reusable = false;
            throw e;
        } finally {
            holder.release(pooled, reusable);
        }
    }

    /**
     * 使用一次通道租用写入文件。供 {@code uploadFileWithRetry} 使用。
     *
     * @param datasourceId 数据源主键
     * @param remotePath 远程路径
     * @param content 资源内容
     * @throws Exception 建立SFTP通道或访问远端文件失败
     */
    protected void uploadFileOnce(Long datasourceId, String remotePath, byte[] content) throws Exception {
        if (datasourceId == null) throw new IllegalArgumentException("SFTP数据源ID不能为空");
        SftpPoolHolder holder = pool(datasourceId);
        String path = remotePath(remotePath, holder.datasource);
        if (content == null || content.length > holder.datasource.getMaxFileSizeBytes()) {
            throw new IllegalArgumentException("SFTP文件超过单文件读取上限：" + holder.datasource.getMaxFileSizeBytes() + " 字节");
        }
        PooledChannel pooled = holder.borrow();
        boolean reusable = true;
        try (InputStream input = new ByteArrayInputStream(content)) {
            pooled.channel.put(input, path, ChannelSftp.OVERWRITE);
        } catch (Exception failure) {
            reusable = false;
            throw failure;
        } finally {
            holder.release(pooled, reusable);
        }
    }

    /**
     * 判断当前失败能否重新建立连接后重试。供 {@code readFileWithRetry} 使用。
     *
     * @param failure 捕获的{@code Throwable}，用于保留原始失败原因
     * @return 满足条件时返回 true，否则返回 false
     */
    private boolean isRetryable(Throwable failure) {
        if (failure instanceof IllegalArgumentException || failure instanceof RequestDeadlineContext.DeadlineTimeoutException
                || failure instanceof java.util.concurrent.TimeoutException) return false;
        if (failure instanceof SftpException sftp) {
            return sftp.id != ChannelSftp.SSH_FX_NO_SUCH_FILE
                    && sftp.id != ChannelSftp.SSH_FX_PERMISSION_DENIED;
        }
        return failure instanceof SocketTimeoutException || failure instanceof IOException
                || failure instanceof JSchException || failure instanceof IllegalStateException;
    }

    /**
     * 使用指定配置测试连接可用性。
     *
     * @param datasource SFTP服务器和登录配置
     * @throws Exception 建立SFTP通道或访问远端文件失败
     */
    public void testConnection(RuleSftpDatasource datasource) throws Exception {
        RuleSftpDatasource effective = normalized(datasource);
        PooledChannel pooled = createChannel(effective);
        try {
            pooled.channel.pwd();
        } finally {
            closeQuietly(pooled);
        }
    }

    /**
     * 配置变化时关闭对应的旧连接池。调用入口见 {@code RuleSftpDatasourceService.deleteDatasource}。
     *
     * @param datasourceId 数据源主键
     */
    public void refresh(Long datasourceId) {
        if (datasourceId == null) return;
        SftpPoolHolder holder = pools.remove(datasourceId);
        if (holder != null) holder.close();
    }

    /**
     * 汇总连接池的占用和空闲状态。
     *
     * @return 当前通道池的使用情况
     */
    public Map<String, Object> snapshot() {
        Map<String, Object> result = new LinkedHashMap<>();
        Map<String, Map<String, Object>> details = new LinkedHashMap<>();
        long active = 0;
        long idle = 0;
        long pending = 0;
        var ids = List.copyOf(pools.keySet());
        var visible = ids.isEmpty() ? List.<RuleSftpDatasource>of() : datasourceMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<RuleSftpDatasource>()
                        .select(RuleSftpDatasource::getId).in(RuleSftpDatasource::getId, ids));
        for (RuleSftpDatasource source : visible) {
            SftpPoolHolder holder = pools.get(source.getId());
            if (holder == null) continue;
            Map<String, Object> item = holder.snapshot();
            details.put(String.valueOf(source.getId()), item);
            active += ((Number) item.get("active")).longValue();
            idle += ((Number) item.get("idle")).longValue();
            pending += ((Number) item.get("pending")).longValue();
        }
        result.put("poolCount", details.size());
        result.put("active", active);
        result.put("idle", idle);
        result.put("pending", pending);
        result.put("pools", details);
        return result;
    }

    /**
     * 读取当前SFTP数据源配置。调用入口见 {@code pool}。
     *
     * @param id 目标记录主键
     * @return SFTP数据源
     */
    public RuleSftpDatasource datasource(Long id) {
        RuleSftpDatasource datasource = datasourceMapper.selectById(id);
        if (datasource == null) throw new IllegalArgumentException("SFTP数据源不存在");
        if (!Integer.valueOf(1).equals(datasource.getStatus())) {
            throw new IllegalArgumentException("SFTP数据源未启用");
        }
        return normalized(datasource);
    }

    /**
     * 返回已加载到连接池的配置，避免每次文件读取都额外查询数据库。
     *
     * @param id 目标记录主键
     * @return SFTP数据源
     * @throws Exception 建立SFTP通道或访问远端文件失败
     */
    public RuleSftpDatasource connectionConfig(Long id) throws Exception {
        return pool(id).datasource;
    }

    @FunctionalInterface
    public interface ChannelOperation<T> {
        T run(ChannelSftp channel) throws Exception;
    }

    /** 管理端每次重新读取生效配置。禁止将新授权带到旧主机、旧账号或旧根目录。 */
    public <T> T withChannel(RuleSftpDatasource current, ChannelOperation<T> operation) throws Exception {
        SftpPoolHolder holder = pool(current.getId());
        if (!current.equals(holder.datasource)) {
            refresh(current.getId());
            throw new IllegalArgumentException("SFTP 配置已更改，请刷新后重试");
        }
        PooledChannel pooled = holder.borrow();
        boolean reusable = false;
        try {
            T result = operation.run(pooled.channel);
            reusable = true;
            return result;
        } finally {
            holder.release(pooled, reusable);
        }
    }

    /**
     * 仅查看本节点已缓存的配置，日志写入失败时不触发新的建池或数据库访问。
     *
     * @param id 数据源主键
     * @return SFTP数据源
     */
    public RuleSftpDatasource cachedDatasource(Long id) {
        SftpPoolHolder holder = id == null ? null : pools.get(id);
        return holder == null || holder.closed ? null : holder.datasource;
    }

    /**
     * 拼接远端目录与目标文件路径。调用入口见 {@code readFileOnce}。
     *
     * @param path 需要定位的路径
     * @param datasource SFTP服务器和登录配置
     * @return 远程路径
     */
    public String remotePath(String path, RuleSftpDatasource datasource) {
        if (path == null || path.trim().isEmpty()) throw new IllegalArgumentException("SFTP远端文件路径不能为空");
        String value = path.trim().replace('\\', '/');
        if (value.indexOf('\0') >= 0) throw new IllegalArgumentException("SFTP远端文件路径非法");
        String base = datasource == null ? "" : nullToEmpty(datasource.getBasePath()).replace('\\', '/');
        if (!base.isEmpty() && !value.startsWith("/")) value = base + "/" + value;
        String[] parts = value.split("/");
        List<String> clean = new ArrayList<>();
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part)) continue;
            if ("..".equals(part)) throw new IllegalArgumentException("SFTP路径不能包含上级目录");
            clean.add(part);
        }
        return (value.startsWith("/") ? "/" : "") + String.join("/", clean);
    }

    /**
     * 获取指定数据源对应的连接池。供 {@code readFileOnce} 使用。
     *
     * @param id 目标记录主键
     * @return SFTP连接池句柄
     * @throws IllegalStateException SFTP连接池已关闭
     */
    private SftpPoolHolder pool(Long id) throws Exception {
        if (closed) throw new IllegalStateException("SFTP连接池已关闭");
        SftpPoolHolder current = pools.get(id);
        if (current != null && !current.closed) return current;
        synchronized (pools) {
            current = pools.get(id);
            if (current != null && !current.closed) return current;
            RuleSftpDatasource datasource = datasource(id);
            current = new SftpPoolHolder(datasource);
            pools.put(id, current);
            current.ensureMinIdle();
            return current;
        }
    }

    /**
     * 按主机、认证和超时配置创建新的SFTP通道。供 {@code borrow} 使用。
     *
     * @param datasource SFTP服务器和登录配置
     * @return 池化通道
     * @throws Exception 建立SFTP通道或访问远端文件失败
     */
    private PooledChannel createChannel(RuleSftpDatasource datasource) throws Exception {
        JSch jsch = new JSch();
        if (hasText(datasource.getKnownHosts())) {
            jsch.setKnownHosts(new ByteArrayInputStream(datasource.getKnownHosts().getBytes(StandardCharsets.UTF_8)));
        }
        if (hasText(datasource.getPrivateKey())) {
            byte[] key = datasource.getPrivateKey().getBytes(StandardCharsets.UTF_8);
            if (hasText(datasource.getPassphrase())) {
                jsch.addIdentity("rule-sftp-" + datasource.getDatasourceCode(), key, null,
                        datasource.getPassphrase().getBytes(StandardCharsets.UTF_8));
            } else {
                jsch.addIdentity("rule-sftp-" + datasource.getDatasourceCode(), key, null, null);
            }
        }
        Session session = null;
        ChannelSftp channel = null;
        try {
            session = jsch.getSession(datasource.getUsername(), datasource.getHost(), datasource.getPort());
            java.util.Properties config = new java.util.Properties();
            config.put("StrictHostKeyChecking", Boolean.TRUE.equals(datasource.getStrictHostKeyChecking()) ? "yes" : "no");
            config.putAll(extraConfig(datasource.getExtraConfig()));
            session.setConfig(config);
            if (!hasText(datasource.getPrivateKey()) && hasText(datasource.getPassword())) session.setPassword(datasource.getPassword());
            session.setTimeout(datasource.getSocketTimeoutMs());
            session.connect(datasource.getConnectTimeoutMs());
            channel = (ChannelSftp) session.openChannel("sftp");
            channel.connect(datasource.getSessionTimeoutMs());
            return new PooledChannel(session, channel);
        } catch (Exception failure) {
            if (channel != null) {
                try { channel.disconnect(); } catch (RuntimeException ignored) { }
            }
            if (session != null) {
                try { session.disconnect(); } catch (RuntimeException ignored) { }
            }
            throw failure;
        }
    }

    /**
     * 整理远端路径或连接配置。供 {@code datasource} 使用。
     *
     * @param source SFTP服务器和登录配置
     * @return SFTP数据源
     */
    private RuleSftpDatasource normalized(RuleSftpDatasource source) {
        RuleSftpDatasource value = source == null ? new RuleSftpDatasource() : source;
        if (value.getPort() == null || value.getPort() <= 0) value.setPort(22);
        if (value.getConnectTimeoutMs() == null || value.getConnectTimeoutMs() <= 0) value.setConnectTimeoutMs(10000);
        if (value.getSessionTimeoutMs() == null || value.getSessionTimeoutMs() <= 0) value.setSessionTimeoutMs(30000);
        if (value.getSocketTimeoutMs() == null || value.getSocketTimeoutMs() <= 0) value.setSocketTimeoutMs(30000);
        if (value.getMaxPoolSize() == null || value.getMaxPoolSize() <= 0) value.setMaxPoolSize(8);
        if (value.getMinIdle() == null || value.getMinIdle() < 0) value.setMinIdle(1);
        if (value.getMinIdle() > value.getMaxPoolSize()) value.setMinIdle(value.getMaxPoolSize());
        if (value.getBorrowTimeoutMs() == null || value.getBorrowTimeoutMs() <= 0) value.setBorrowTimeoutMs(5000);
        if (value.getIdleTimeoutMs() == null || value.getIdleTimeoutMs() <= 0) value.setIdleTimeoutMs(600000);
        if (value.getMaxFileSizeBytes() == null || value.getMaxFileSizeBytes() <= 0) value.setMaxFileSizeBytes(10 * 1024 * 1024);
        if (value.getMaxFileSizeBytes() > MAX_SAFE_FILE_SIZE_BYTES) {
            throw new IllegalArgumentException("SFTP单文件读取上限不能超过 " + MAX_SAFE_FILE_SIZE_BYTES + " 字节");
        }
        if (!hasText(value.getFileNameEncoding())) value.setFileNameEncoding("UTF-8");
        return value;
    }

    /**
     * 读取扩展连接选项。供 {@code createChannel} 使用。
     *
     * @param json JSON原文
     * @return 扩展连接选项
     * @throws IllegalArgumentException SFTP扩展配置必须是合法 JSON
     */
    private Map<String, String> extraConfig(String json) {
        if (!hasText(json)) return Collections.emptyMap();
        try {
            Map<String, Object> values = JSON.parseObject(json);
            Map<String, String> result = new LinkedHashMap<>();
            if (values != null) values.forEach((key, value) -> {
                if (key != null && value != null) result.put(key, String.valueOf(value));
            });
            return result;
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("SFTP扩展配置必须是合法 JSON", e);
        }
    }

    /**
     * 查询远端文件属性。供 {@code readFileOnce} 使用。
     *
     * @param channel 通道
     * @param path 需要定位的路径
     * @return SFTP属性信息
     * @throws Exception 建立SFTP通道或访问远端文件失败
     */
    private SftpATTRSInfo stat(ChannelSftp channel, String path) throws Exception {
        com.jcraft.jsch.SftpATTRS stat = channel.stat(path);
        return new SftpATTRSInfo(stat.getSize());
    }

    /**
     * 在大小限制以内读取远端字节。供 {@code readFileOnce} 使用。
     *
     * @param input 供本次处理读取的输入流
     * @param maxBytes 最大字节数
     * @return 受限的字节数组
     * @throws IllegalArgumentException SFTP文件超过单文件读取上限
     */
    private byte[] readLimited(InputStream input, int maxBytes) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream(Math.min(maxBytes, 8192));
        byte[] buffer = new byte[8192];
        int total = 0;
        int count;
        while ((count = input.read(buffer)) >= 0) {
            if (count == 0) continue;
            total += count;
            if (total > maxBytes) throw new IllegalArgumentException("SFTP文件超过单文件读取上限：" + maxBytes + " 字节");
            output.write(buffer, 0, count);
        }
        return output.toByteArray();
    }

    /**
     * 尝试关闭连接且保留原异常。供 {@code borrow} 使用。
     *
     * @param pooled 池化
     */
    private static void closeQuietly(PooledChannel pooled) {
        if (pooled == null) return;
        try { pooled.channel.disconnect(); } catch (RuntimeException ignored) { }
        try { pooled.session.disconnect(); } catch (RuntimeException ignored) { }
    }

    /**
     * 判断文本是否包含非空白字符。
     *
     * @param value 待检查的文本，可为 null
     * @return 文本非空且含有非空白字符时返回true
     */
    private static boolean hasText(String value) { return value != null && !value.trim().isEmpty(); }
    /**
     * 将缺省文本转换为空串。供 {@code remotePath} 使用。
     *
     * @param value 待处理的原值
     * @return 空值转为空
     */
    private static String nullToEmpty(String value) { return value == null ? "" : value.trim(); }

    /** 销毁组件并释放长期持有的资源。 */
    @Override
    public void destroy() {
        closed = true;
        pools.values().forEach(SftpPoolHolder::close);
        pools.clear();
    }

    /** SFTP连接池使用的SFTP连接池句柄。 */
    private final class SftpPoolHolder {
        private final RuleSftpDatasource datasource;
        private final java.util.ArrayDeque<PooledChannel> idle = new java.util.ArrayDeque<>();
        private int total;
        private int active;
        private int waiting;
        private volatile boolean closed;

        /**
         * 构造SFTP连接池句柄，供SFTP连接池使用。
         *
         * @param datasource SFTP服务器和登录配置
         */
        private SftpPoolHolder(RuleSftpDatasource datasource) { this.datasource = datasource; }

        /**
         * 补足配置要求的最少空闲连接。
         *
         * @throws Exception 建立SFTP通道或访问远端文件失败
         */
        private synchronized void ensureMinIdle() throws Exception {
            while (!closed && total < datasource.getMinIdle()) {
                idle.offer(createChannel(datasource));
                total++;
            }
        }

        /**
         * 从池中独占借用一个可用通道。
         *
         * @return 池化通道
         * @throws Exception 建立SFTP通道或访问远端文件失败
         */
        private PooledChannel borrow() throws Exception {
            int budget = Math.min(datasource.getBorrowTimeoutMs(), RequestDeadlineContext.remainingMillis());
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budget);
            while (true) {
                synchronized (this) {
                    if (closed) throw new IllegalStateException("SFTP连接池已关闭");
                    PooledChannel pooled = idle.poll();
                    if (pooled != null) {
                        if (isConnected(pooled) && !isExpired(pooled)) {
                            active++;
                            return pooled;
                        }
                        total--;
                        closeQuietly(pooled);
                        continue;
                    }
                    long left = deadline - System.nanoTime();
                    if (left <= 0) throw new IllegalStateException("SFTP连接池借用超时");
                    if (total < datasource.getMaxPoolSize()) {
                        total++; // Reserve capacity before opening the network connection outside the monitor.
                        active++;
                        break;
                    }
                    waiting++;
                    try { TimeUnit.NANOSECONDS.timedWait(this, left); }
                    finally { waiting--; }
                }
            }
            PooledChannel created;
            try { created = createChannel(datasource); }
            catch (Exception | Error failure) {
                synchronized (this) { total--; active--; notifyAll(); }
                throw failure;
            }
            synchronized (this) {
                if (!closed) return created;
            }
            release(created, false);
            throw new IllegalStateException("SFTP连接池已关闭");
        }

        /**
         * 归还当前借用的通道或关闭无法再使用的连接。
         *
         * @param pooled 池化
         * @param reusable 是否允许复用
         */
        private void release(PooledChannel pooled, boolean reusable) {
            synchronized (this) {
                active = Math.max(0, active - 1);
                if (reusable && !closed && !isExpired(pooled) && isConnected(pooled)) {
                    pooled.lastUsed = System.currentTimeMillis();
                    idle.offer(pooled);
                    notifyAll();
                    return;
                }
                total = Math.max(0, total - 1);
                notifyAll();
            }
            closeQuietly(pooled);
        }

        /**
         * 判断连接是否超过可复用时间。
         *
         * @param pooled 池化
         * @return 连接是否超过可复用时间
         */
        private boolean isExpired(PooledChannel pooled) {
            return pooled == null || System.currentTimeMillis() - pooled.lastUsed > datasource.getIdleTimeoutMs();
        }

        /**
         * 核对会话和通道是否仍然连通。
         *
         * @param pooled 池化
         * @return 会话和通道是否仍然连通
         */
        private boolean isConnected(PooledChannel pooled) {
            return pooled != null && pooled.session.isConnected() && pooled.channel.isConnected() && !pooled.channel.isClosed();
        }

        /**
         * 汇总连接池的占用和空闲状态。
         *
         * @return 当前通道池的使用情况
         */
        private synchronized Map<String, Object> snapshot() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("active", active);
            result.put("idle", idle.size());
            result.put("total", total);
            result.put("pending", waiting);
            result.put("maxPoolSize", datasource.getMaxPoolSize());
            return result;
        }

        /** 结束SFTP连接池的使用，释放本次调用占用的资源。 */
        private synchronized void close() {
            if (closed) return;
            closed = true;
            List<PooledChannel> channels = new ArrayList<>(idle);
            idle.clear();
            notifyAll();
            channels.forEach(SftpConnectPools::closeQuietly);
            total = active;
        }
    }

    /** SFTP连接池使用的池化通道。 */
    private static final class PooledChannel {
        private final Session session;
        private final ChannelSftp channel;
        private long lastUsed = System.currentTimeMillis();

        /**
         * 构造池化通道，供SFTP连接池使用。
         *
         * @param session 本次操作使用的会话
         * @param channel 通道
         */
        private PooledChannel(Session session, ChannelSftp channel) {
            this.session = session;
            this.channel = channel;
        }
    }

    /**
     * 封装SFTP连接池使用的SFTP属性信息。
     *
     * @param size 处理数量或容量上限
     */
    private record SftpATTRSInfo(long size) { }

    /**
     * 封装SFTP连接池使用的读取结果。
     *
     * @param content 资源内容
     * @param retryCount 重试数量
     */
    public record ReadResult(byte[] content, int retryCount) { }
}
