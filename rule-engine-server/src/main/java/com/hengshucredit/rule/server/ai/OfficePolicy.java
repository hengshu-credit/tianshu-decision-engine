package com.hengshucredit.rule.server.ai;

/** Office 预览副本的可配置安全边界。前端设置只决定本次打开请求，服务端始终重新校验。 */
final class OfficePolicy {
    static final int DEFAULT_MAX_BYTES = 10 << 20;
    static final int MIN_MAX_BYTES = 1 << 20;
    static final int MAX_MAX_BYTES = 50 << 20;
    static final int DEFAULT_CLEANUP_MINUTES = 30;
    static final int MIN_CLEANUP_MINUTES = 5;
    static final int MAX_CLEANUP_MINUTES = 24 * 60;

    private OfficePolicy() {}

    static int maxBytes(Integer value) {
        int bytes = value == null ? DEFAULT_MAX_BYTES : value;
        if (bytes < MIN_MAX_BYTES || bytes > MAX_MAX_BYTES)
            throw new IllegalArgumentException("Office 预览大小应为 1 至 50 MiB");
        return bytes;
    }

    static int cleanupMinutes(Integer value) {
        int minutes = value == null ? DEFAULT_CLEANUP_MINUTES : value;
        if (minutes < MIN_CLEANUP_MINUTES || minutes > MAX_CLEANUP_MINUTES)
            throw new IllegalArgumentException("Office 临时副本清理时间应为 5 至 1440 分钟");
        return minutes;
    }
}
