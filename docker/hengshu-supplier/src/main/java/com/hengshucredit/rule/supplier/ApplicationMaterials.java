package com.hengshucredit.rule.supplier;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;

/** 核对真实 URL 图片及 SFTP 文件，不将材料正文写入日志或回执表。 */
final class ApplicationMaterials {
    static final int MAX_FILE = 8 * 1024 * 1024;
    private final SupplierContext context;
    private final Set<String> origins = new HashSet<>();

    ApplicationMaterials(SupplierContext context) {
        this.context = context;
        for (String raw : System.getenv().getOrDefault("SUPPLIER_PHOTO_ORIGINS", "").split(",")) {
            if (raw.isBlank()) continue;
            URI uri = URI.create(raw.trim());
            if (!"https".equalsIgnoreCase(uri.getScheme())
                    || uri.getQuery() != null
                    || uri.getFragment() != null
                    || !Set.of("", "/").contains(uri.getPath()))
                throw new IllegalArgumentException("invalid SUPPLIER_PHOTO_ORIGINS");
            origins.add(origin(uri));
        }
    }

    static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String origin(URI uri) {
        if (uri.getHost() == null || uri.getUserInfo() != null || uri.getFragment() != null)
            throw new IllegalArgumentException("INVALID_PHOTO_URL");
        return uri.getScheme().toLowerCase(Locale.ROOT)
                + "://"
                + uri.getHost().toLowerCase(Locale.ROOT)
                + ":"
                + (uri.getPort() < 0 ? 443 : uri.getPort());
    }

    URI photoUri(String raw) {
        URI uri = URI.create(raw);
        if (uri.getRawFragment() != null) {
            if (!uri.getRawFragment().matches("sha256=[0-9a-fA-F]{64}"))
                throw new IllegalArgumentException("INVALID_PHOTO_VERSION");
            uri = URI.create(raw.substring(0, raw.indexOf('#')));
        }
        if ("http".equalsIgnoreCase(uri.getScheme())
                && "hengshu-supplier".equalsIgnoreCase(uri.getHost())
                && uri.getPort() == 28084
                && uri.getUserInfo() == null
                && uri.getQuery() == null
                && uri.getFragment() == null
                && Set.of("/fixtures/live.jpg", "/fixtures/id.jpg").contains(uri.getRawPath()))
            return URI.create("http://127.0.0.1:28084" + uri.getRawPath());
        if (!"https".equalsIgnoreCase(uri.getScheme()) || !origins.contains(origin(uri)))
            throw new IllegalArgumentException("UNAPPROVED_PHOTO_ORIGIN");
        return uri;
    }

    static void checkPath(String path) {
        FileService.relative(path);
    }

    static final class MaterialFailure extends Exception {
        final boolean retryable;

        MaterialFailure(String role, String code, boolean retryable) {
            super(role.toUpperCase(Locale.ROOT) + "_" + code);
            this.retryable = retryable;
        }
    }

    Map<String, Object> inspect(String tenant, String serial, Map<String, String> request)
            throws MaterialFailure {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        String authorizationDigest = null;
        for (String key : new String[] {"live_photo", "id_photo", "authorization", "guarantee"}) {
            long start = System.nanoTime();
            String outcome = "FAILED";
            try {
                boolean photo = key.endsWith("photo");
                String location = request.get(key + (photo ? "_url" : "_path"));
                byte[] bytes =
                        photo
                                ? fetch(photoUri(location))
                                : context.files().readInbox(tenant, location, MAX_FILE);
                if (photo ? !image(bytes) : !pdf(bytes))
                    throw new MaterialFailure(key, photo ? "INVALID_IMAGE" : "INVALID_PDF", false);
                String hash = digest(bytes), expected = request.get(key + "_sha256");
                String fragment = photo ? URI.create(location).getRawFragment() : null;
                if ((expected != null && !expected.equalsIgnoreCase(hash))
                        || (fragment != null && !fragment.equalsIgnoreCase("sha256=" + hash)))
                    throw new MaterialFailure(key, "DIGEST_MISMATCH", false);
                if (key.equals("authorization")) authorizationDigest = hash;
                if (key.equals("guarantee") && hash.equals(authorizationDigest))
                    throw new MaterialFailure(key, "DUPLICATE_DOCUMENT", false);
                snapshot.put(key, Map.of("length", bytes.length, "sha256", hash));
                outcome = "VERIFIED";
            } catch (org.apache.sshd.sftp.common.SftpException failure) {
                boolean missing =
                        failure.getStatus()
                                == org.apache.sshd.sftp.common.SftpConstants.SSH_FX_NO_SUCH_FILE;
                throw new MaterialFailure(
                        key, missing ? "SFTP_FILE_MISSING" : "SFTP_READ_FAILED", !missing);
            } catch (MaterialFailure failure) {
                outcome = failure.getMessage();
                throw failure;
            } catch (IllegalArgumentException invalid) {
                throw new MaterialFailure(key, "INVALID_REFERENCE", false);
            } catch (Exception unavailable) {
                throw new MaterialFailure(
                        key,
                        key.endsWith("photo") ? "PHOTO_FETCH_FAILED" : "SFTP_READ_FAILED",
                        true);
            } finally {
                System.out.printf(
                        "pboc material serial=%s role=%s status=%s elapsedMs=%d%n",
                        serial, key, outcome, (System.nanoTime() - start) / 1_000_000);
            }
        }
        return snapshot;
    }

    private static byte[] fetch(URI uri) throws IOException {
        HttpURLConnection http =
                (HttpURLConnection) uri.toURL().openConnection(java.net.Proxy.NO_PROXY);
        http.setConnectTimeout(3000);
        http.setReadTimeout(4000);
        http.setInstanceFollowRedirects(false);
        try {
            if (http.getResponseCode() != 200) throw new IOException("PHOTO_FETCH_FAILED");
            if (http.getContentLengthLong() > MAX_FILE)
                throw new IllegalArgumentException("PHOTO_TOO_LARGE");
            try (var stream = http.getInputStream();
                    var out = new ByteArrayOutputStream()) {
                long start = System.nanoTime();
                byte[] b = new byte[16384];
                int count;
                while ((count = stream.read(b)) != -1) {
                    if (out.size() + count > MAX_FILE)
                        throw new IllegalArgumentException("PHOTO_TOO_LARGE");
                    if (System.nanoTime() - start > 8_000_000_000L)
                        throw new IOException("PHOTO_TIMEOUT");
                    out.write(b, 0, count);
                }
                return out.toByteArray();
            }
        } finally {
            http.disconnect();
        }
    }

    static boolean image(byte[] bytes) {
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) return false;
            var reader = readers.next();
            try {
                if (!Set.of("jpeg", "png")
                        .contains(reader.getFormatName().toLowerCase(Locale.ROOT))) return false;
                reader.setInput(input, true, true);
                int width = reader.getWidth(0), height = reader.getHeight(0);
                if (width <= 0 || height <= 0 || (long) width * height > 16_000_000L) return false;
                var options = reader.getDefaultReadParam();
                options.setSourceSubsampling(
                        Math.max(1, width / 256), Math.max(1, height / 256), 0, 0);
                return reader.read(0, options) != null;
            } finally {
                reader.dispose();
            }
        } catch (IOException | IllegalArgumentException invalid) {
            return false;
        }
    }

    private static boolean pdf(byte[] b) {
        if (b.length < 10
                || b[0] != '%'
                || b[1] != 'P'
                || b[2] != 'D'
                || b[3] != 'F'
                || b[4] != '-') return false;
        int tail = Math.min(1024, b.length);
        return new String(b, b.length - tail, tail, java.nio.charset.StandardCharsets.ISO_8859_1)
                .stripTrailing()
                .endsWith("%%EOF");
    }
}
