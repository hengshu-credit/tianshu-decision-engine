package com.hengshucredit.rule.core.function;

import com.hengshucredit.rule.core.engine.RuntimeContextBridge;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.imageio.ImageIO;

/** 模型图片入参函数：统一将 Base64、Data URI 或 HTTP(S) URL 转为规范 Base64。 */
public class ImageInputFunctions {

    public static final int MAX_IMAGE_BYTES = 10 * 1024 * 1024;
    private static final String USER_AGENT = "Tianshu-Decision-Engine/1.0";
    private final HttpConnectionFactory connectionFactory;

    /**
     * 使用 URL 默认连接实现初始化图片输入函数。
     */
    public ImageInputFunctions() {
        this(url -> (HttpURLConnection) url.openConnection());
    }

    /**
     * 注入 HTTP 连接创建逻辑，便于独立验证读取、超时与大小限制。
     *
     * @param connectionFactory 非空的 HTTP 连接工厂
     */
    ImageInputFunctions(HttpConnectionFactory connectionFactory) {
        this.connectionFactory = Objects.requireNonNull(connectionFactory, "connectionFactory");
    }

    /**
     * 将 Base64、Data URI 或 HTTP(S) 地址统一转换为无前缀的 Base64，远程输入会触发下载。
     *
     * @param image 图片原文或地址
     * @param timeoutMs 下载超时毫秒数，所有输入均校验 100 至 300000 的范围
     * @return 标准 Base64 文本
     * @throws IllegalArgumentException 格式非法、下载失败或图片超过 10 MiB
     */
    public String imageToBase64(String image, double timeoutMs) {
        if (RuntimeContextBridge.offlineReplay() && (image == null || image.isBlank() || isHttpUrl(image.trim()))) return null;
        if (image == null || image.trim().isEmpty()) {
            throw new IllegalArgumentException("图片内容不能为空");
        }
        int timeout = timeout(timeoutMs);
        String value = image.trim();
        if (isHttpUrl(value)) {
            return Base64.getEncoder().encodeToString(download(value, timeout));
        }
        if (value.regionMatches(true, 0, "data:", 0, 5)) {
            int comma = value.indexOf(',');
            if (comma < 0 || !value.substring(0, comma).toLowerCase().contains(";base64")) {
                throw new IllegalArgumentException("图片 Data URI 必须使用 base64 编码");
            }
            value = value.substring(comma + 1);
        } else if (value.contains("://")) {
            throw new IllegalArgumentException("图片地址仅支持 HTTP(S) URL，不支持本地路径或其他协议");
        }
        return canonicalBase64(value);
    }

    /**
     * 可选的文件处理入口。options 支持 format、maxBytes、maxDimension、width、height、zip、zipName；
     * options 为空时保持原始文件内容，不做预处理。
     *
     * @param image Base64、Data URI 或 HTTP(S) 图片地址
     * @param timeoutMs 下载超时毫秒数
     * @param options 可选的尺寸、编码、大小限制与压缩配置映射
     * @return 处理后文件的标准 Base64 文本
     */
    public String imageToBase64WithOptions(String image, double timeoutMs, Object options) {
        String base64 = imageToBase64(image, timeoutMs);
        if (base64 == null) return null;
        byte[] bytes = Base64.getDecoder().decode(base64);
        Map<?, ?> config = options instanceof Map<?, ?> map ? map : Map.of();
        int maxBytes = positiveInt(config.get("maxBytes"), MAX_IMAGE_BYTES, "文件大小上限");
        int maxDimension = positiveInt(config.get("maxDimension"), 0, "图片分辨率上限");
        int width = positiveInt(config.get("width"), 0, "图片宽度");
        int height = positiveInt(config.get("height"), 0, "图片高度");
        String format = text(config.get("format"));
        if (maxDimension > 0 || width > 0 || height > 0 || !format.isBlank()) {
            bytes = transformImage(bytes, format, maxDimension, width, height);
        }
        if (Boolean.TRUE.equals(config.get("zip")) || "ZIP_BASE64".equalsIgnoreCase(format)) {
            bytes = zip(bytes, text(config.get("zipName")).isBlank() ? "document.bin" : text(config.get("zipName")));
        }
        if (bytes.length > maxBytes) throw new IllegalArgumentException("处理后文件超过 " + maxBytes + " 字节");
        return Base64.getEncoder().encodeToString(bytes);
    }

    /**
     * 校验原图尺寸，按需用双线性插值缩放并重新编码。只指定一边时按比例计算另一边。
     *
     * @param bytes 原始图片字节
     * @param format 目标编码，重编码时空白或 ORIGINAL 采用 PNG
     * @param maxDimension 原图单边最大像素数，零表示不限制
     * @param width 目标宽度，零表示未指定
     * @param height 目标高度，零表示未指定
     * @return 原始或转换后的图片字节
     */
    private byte[] transformImage(byte[] bytes, String format, int maxDimension, int width, int height) {
        try {
            BufferedImage source = ImageIO.read(new ByteArrayInputStream(bytes));
            if (source == null) throw new IllegalArgumentException("文件内容不是支持的图片格式");
            if (maxDimension > 0 && (source.getWidth() > maxDimension || source.getHeight() > maxDimension)) {
                throw new IllegalArgumentException("图片宽高不能超过 " + maxDimension + " 像素");
            }
            if (width <= 0 && height <= 0 && format.isBlank()) return bytes;
            int targetWidth = width > 0 ? width : Math.max(1, (int) Math.round(source.getWidth() * (height / (double) source.getHeight())));
            int targetHeight = height > 0 ? height : Math.max(1, (int) Math.round(source.getHeight() * (width / (double) source.getWidth())));
            if (width <= 0 && height <= 0) { targetWidth = source.getWidth(); targetHeight = source.getHeight(); }
            String targetFormat = format.isBlank() || "ORIGINAL".equalsIgnoreCase(format) ? "png" : format.toLowerCase(java.util.Locale.ROOT);
            if (!Set.of("png", "jpg", "jpeg", "webp").contains(targetFormat)) throw new IllegalArgumentException("图片格式仅支持 png、jpg、jpeg 或 webp");
            BufferedImage target = new BufferedImage(targetWidth, targetHeight, targetFormat.equals("jpg") || targetFormat.equals("jpeg") ? BufferedImage.TYPE_INT_RGB : BufferedImage.TYPE_INT_ARGB);
            Graphics2D graphics = target.createGraphics();
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            graphics.drawImage(source, 0, 0, targetWidth, targetHeight, null);
            graphics.dispose();
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            if (!ImageIO.write(target, targetFormat, output)) throw new IllegalArgumentException("当前运行环境不支持图片格式 " + targetFormat);
            return output.toByteArray();
        } catch (IOException error) {
            throw new IllegalArgumentException("图片预处理失败: " + error.getMessage(), error);
        }
    }

    /**
     * 解析文件处理选项中的正整数，缺失时使用调用方指定的默认值。
     *
     * @param value 配置值
     * @param defaultValue 空白时使用的后备值
     * @param label 出错时显示的配置名称
     * @return 通过范围检查的正整数或默认值
     */
    private static int positiveInt(Object value, int defaultValue, String label) {
        if (value == null || String.valueOf(value).isBlank()) return defaultValue;
        try { int number = Integer.parseInt(String.valueOf(value)); if (number < 1 || number > MAX_IMAGE_BYTES) throw new IllegalArgumentException(label + "必须在 1 字节到 10 MB 之间"); return number; }
        catch (NumberFormatException error) { throw new IllegalArgumentException(label + "必须是整数", error); }
    }

    /**
     * 读取格式名或压缩文件名并去除两端空白。
     *
     * @param value 选项原值
     * @return 配置文本，null 按空串处理
     */
    private static String text(Object value) { return value == null ? "" : String.valueOf(value).trim(); }

    /**
     * 生成仅含一个条目的 ZIP，固定条目时间以消除当前时间影响。
     *
     * @param bytes 待压缩内容
     * @param name 归档内文件名
     * @return 完整 ZIP 字节数组
     */
    private static byte[] zip(byte[] bytes, String name) {
        try (ByteArrayOutputStream output = new ByteArrayOutputStream(); ZipOutputStream zip = new ZipOutputStream(output)) {
            ZipEntry entry = new ZipEntry(name); entry.setTime(0); zip.putNextEntry(entry); zip.write(bytes); zip.closeEntry(); zip.finish(); return output.toByteArray();
        } catch (IOException error) { throw new IllegalArgumentException("文件压缩失败", error); }
    }

    /**
     * 通过 HTTP(S) GET 读取远程内容，检查响应状态、声明大小和实际累计字节，结束时断开连接。
     *
     * @param value 远程图片地址
     * @param timeoutMs 连接及读取超时预算，单位毫秒
     * @return 下载的原始字节
     * @throws IllegalArgumentException 地址无效、响应失败、超时或超过大小限制
     */
    private byte[] download(String value, int timeoutMs) {
        HttpURLConnection connection = null;
        long deadline = System.currentTimeMillis() + timeoutMs;
        try {
            URL url = new URL(value);
            String protocol = url.getProtocol();
            if (!"http".equalsIgnoreCase(protocol) && !"https".equalsIgnoreCase(protocol)) {
                throw new IllegalArgumentException("图片地址仅支持 HTTP(S) URL");
            }
            connection = connectionFactory.open(url);
            connection.setRequestMethod("GET");
            connection.setRequestProperty("User-Agent", USER_AGENT);
            connection.setInstanceFollowRedirects(true);
            connection.setConnectTimeout(timeoutMs);
            connection.setReadTimeout(timeoutMs);
            connection.connect();

            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) {
                throw new IllegalArgumentException("图片下载失败，HTTP 状态码 " + status);
            }
            long contentLength = connection.getContentLengthLong();
            if (contentLength > MAX_IMAGE_BYTES) {
                throw new IllegalArgumentException("图片大小不能超过 10 MB");
            }
            int remaining = remainingMillis(deadline);
            connection.setReadTimeout(remaining);
            try (InputStream input = connection.getInputStream();
                 ByteArrayOutputStream output = new ByteArrayOutputStream(
                         contentLength > 0 ? (int) Math.min(contentLength, MAX_IMAGE_BYTES) : 8192)) {
                byte[] buffer = new byte[8192];
                int total = 0;
                int read;
                while ((read = input.read(buffer)) >= 0) {
                    if (read == 0) continue;
                    total += read;
                    if (total > MAX_IMAGE_BYTES) {
                        throw new IllegalArgumentException("图片大小不能超过 10 MB");
                    }
                    output.write(buffer, 0, read);
                    if (System.currentTimeMillis() > deadline) {
                        throw new IllegalArgumentException("图片下载超时（" + timeoutMs + " ms）");
                    }
                }
                return output.toByteArray();
            }
        } catch (SocketTimeoutException e) {
            throw new IllegalArgumentException("图片下载超时（" + timeoutMs + " ms）", e);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (IOException e) {
            throw new IllegalArgumentException("图片下载失败: " + e.getMessage(), e);
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    /**
     * 使用 MIME 解码器读取输入，按解码后大小校验再以标准 Base64 编码。
     *
     * @param value 去除前缀的 Base64 文本
     * @return 规范化的 Base64 文本
     */
    private String canonicalBase64(String value) {
        try {
            byte[] decoded = Base64.getMimeDecoder().decode(value);
            if (decoded.length > MAX_IMAGE_BYTES) {
                throw new IllegalArgumentException("图片大小不能超过 10 MB");
            }
            return Base64.getEncoder().encodeToString(decoded);
        } catch (IllegalArgumentException e) {
            if (e.getMessage() != null && e.getMessage().contains("10 MB")) throw e;
            throw new IllegalArgumentException("图片必须是有效 Base64 或 HTTP(S) URL", e);
        }
    }

    /**
     * 校验图片请求允许的超时时间并四舍五入至毫秒。
     *
     * @param timeoutMs 100 至 300000 之间的有限毫秒数
     * @return 供连接使用的整数超时
     */
    private int timeout(double timeoutMs) {
        if (Double.isNaN(timeoutMs) || Double.isInfinite(timeoutMs)
                || timeoutMs < 100D || timeoutMs > 300000D) {
            throw new IllegalArgumentException("图片下载超时必须在 100 到 300000 毫秒之间");
        }
        return (int) Math.round(timeoutMs);
    }

    /**
     * 建立连接后按剩余预算缩短正文读取超时。
     *
     * @param deadline 下载截止时刻的毫秒时间戳
     * @return 剩余的正数毫秒数
     * @throws IllegalArgumentException 下载已超时
     */
    private int remainingMillis(long deadline) {
        long remaining = deadline - System.currentTimeMillis();
        if (remaining <= 0L) throw new IllegalArgumentException("图片下载超时");
        return (int) Math.min(Integer.MAX_VALUE, remaining);
    }

    /**
     * 判断是否走网络下载路径，协议头不区分大小写。
     *
     * @param value 已去除两端空白的输入
     * @return 以 HTTP 或 HTTPS 协议头开始时为 true
     */
    private boolean isHttpUrl(String value) {
        return value.regionMatches(true, 0, "http://", 0, 7)
                || value.regionMatches(true, 0, "https://", 0, 8);
    }

    /**
     * 为图片读取提供可替换的 HTTP 连接创建入口，便于独立校验下载限制和错误处理。
     */
    @FunctionalInterface
    interface HttpConnectionFactory {
        /**
         * 为单次图片读取创建连接，后续超时、连接和释放由下载器负责。
         *
         * @param url HTTP(S) 地址
         * @return 待配置的 HTTP 连接
         * @throws IOException 无法创建连接
         */
        HttpURLConnection open(URL url) throws IOException;
    }
}
