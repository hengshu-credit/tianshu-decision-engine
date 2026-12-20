package com.hengshucredit.rule.server.ai;

import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.server.security.RequirePermission;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.websocket.DeploymentException;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.ContentDisposition;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

/** 文档标识只在所属控制台登录态生效。所有浏览器入口统一走原有控制台鉴权。 */
@RestController
@RequestMapping("/api/rule/ai/office")
@RequirePermission(AiController.USE)
public class AiOfficeController {
    private static final String ROOT = "/api/rule/ai/office/";
    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(6)).followRedirects(HttpClient.Redirect.NEVER).build();
    private final AiOffice office;
    private final AiFiles files;

    public AiOfficeController(AiOffice office, AiFiles files) {
        this.office = office;
        this.files = files;
    }

    public record Opened(String id, String format, String title, String fileKey, AiFiles.Delivery delivery) {}

    public record Closed(int count) {}

    @PostMapping(value="/import", consumes="multipart/form-data")
    public ApiResponse<Opened> open(@RequestParam(required=false) MultipartFile file,
                                          @RequestParam(defaultValue="read-only") String permissionMode,
                                          @RequestParam(required=false) String sftp,
                                          @RequestPart(required=false) AiFiles.Reference reference,
                                          @RequestParam(required=false) Integer maxBytes,
                                          @RequestParam(required=false) Integer cleanupMinutes,
                                          HttpServletRequest request) throws IOException {
        var selected = selection(sftp, reference);
        int limit = OfficePolicy.maxBytes(maxBytes);
        int ttl = OfficePolicy.cleanupMinutes(cleanupMinutes);
        var input = files.officeSource(file, selected, limit);
        var name = file == null ? selected.filename() : file.getOriginalFilename();
        String format = OfficeDocument.format(name);
        var info = office.open(request, format, name.substring(0, name.lastIndexOf('.')), input, limit, ttl);
        var delivery = file == null ? null : files.retainUpload(name, input, permissionMode,
                () -> office.requireCurrent(request, info.id()));
        return ApiResponse.ok(new Opened(info.id(), info.format(), info.title(), office.fileKey(request, info.id()), delivery));
    }

    @PostMapping("/{id}/export")
    public void download(@PathVariable String id, HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        var d = office.get(request, id);
        var bytes = office.export(d);
        response.setHeader("Content-Disposition", ContentDisposition.attachment()
                .filename("document." + d.info.format()).build().toString());
        response.setHeader("Cache-Control", "no-store");
        response.setContentType("application/octet-stream");
        response.setContentLength(bytes.length);
        response.getOutputStream().write(bytes);
    }

    private static AiFiles.Reference selection(String name, AiFiles.Reference reference) {
        if (name == null) return reference;
        if (reference != null) throw new IllegalArgumentException("请只选择一个 SFTP 文件");
        return new AiFiles.Reference(name);
    }

    public record Pdf(String name, AiFiles.Reference reference, Integer maxBytes) {}
    @PostMapping("/pdf")
    public void pdf(@RequestBody Pdf target, HttpServletResponse response) throws IOException {
        byte[] data = files.pdf(selection(target.name(), target.reference()), OfficePolicy.maxBytes(target.maxBytes()));
        response.setContentType("application/pdf");
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Content-Disposition", "attachment; filename=document.pdf");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setContentLength(data.length);
        response.getOutputStream().write(data);
    }

    public record Save(String name) {}
    @PostMapping("/{id}/sftp")
    public ApiResponse<Void> save(@PathVariable String id, @RequestBody Save target, HttpServletRequest request) {
        var d = office.get(request, id);
        if (!files.canAccess(true)) throw new com.hengshucredit.rule.server.security.ConsoleAccessDeniedException("无权写入个人 SFTP");
        files.saveOffice(target.name(), d.info.format(), office.export(d), d.maxBytes);
        return ApiResponse.ok(null);
    }

    @DeleteMapping("/{id}")
    public ApiResponse<Void> close(@PathVariable String id, HttpServletRequest request) {
        office.release(office.get(request, id));
        return ApiResponse.ok(null);
    }

    @GetMapping("/sessions")
    public ApiResponse<List<AiOffice.Info>> sessions(HttpServletRequest request) {
        return ApiResponse.ok(office.active(request));
    }

    @DeleteMapping("/sessions")
    public ApiResponse<Closed> closeSessions(HttpServletRequest request) {
        return ApiResponse.ok(new Closed(office.closeAll(request)));
    }

    @GetMapping("/{id}/active")
    public ApiResponse<AiOffice.Info> active(@PathVariable String id, HttpServletRequest request) {
        return ApiResponse.ok(office.get(request, id).info);
    }

    @GetMapping("/{id}/socket/{channel}")
    public void socket(@PathVariable String id, @PathVariable String channel,
                       HttpServletRequest request, HttpServletResponse response) throws IOException, DeploymentException {
        OfficeSocket.upgrade(HTTP, office.get(request, id), channel, request, response);
    }

    @GetMapping("/{id}/viewer")
    public void viewer(@PathVariable String id, HttpServletRequest request, HttpServletResponse response)
            throws IOException, InterruptedException {
        var d = office.get(request, id);
        String prefix = ROOT + id;
        var result = HTTP.send(HttpRequest.newBuilder(URI.create(d.origin() + "/univer-viewer/"))
                .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
        if (result.statusCode() != 200) throw new IllegalArgumentException("无法加载 Univer 编辑器");
        String html = result.body().replace("/univer-viewer/assets/", prefix + "/assets/")
                .replace("<head>", "<head><script src=\"" + prefix + "/bridge.js\"></script>");
        response.setContentType("text/html;charset=UTF-8");
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("Content-Security-Policy", "default-src 'self'; frame-ancestors 'self'; object-src 'none'; "
                + "img-src 'self' data: blob:; font-src 'self' data:; style-src 'self' 'unsafe-inline'; "
                + "script-src 'self' 'wasm-unsafe-eval' blob:; connect-src 'self' data: blob:; worker-src 'self' blob:; "
                + "form-action 'none'; base-uri 'none'");
        response.getWriter().write(html);
    }

    @GetMapping("/{id}/bridge.js")
    public void bridge(@PathVariable String id, HttpServletRequest request, HttpServletResponse response) throws IOException {
        var draft = office.get(request, id);
        response.setContentType("text/javascript;charset=UTF-8");
        try (var input = new ClassPathResource("ai/office-viewer.js").getInputStream()) {
            String script = new String(input.readAllBytes(), StandardCharsets.UTF_8)
                    .replace("__TS_OFFICE_FILE_KEY__", draft.fileKey());
            response.getWriter().write(script);
        }
    }

    @GetMapping("/{id}/assets/{asset}")
    public void asset(@PathVariable String id, @PathVariable String asset, HttpServletRequest request,
                      HttpServletResponse response) throws IOException, InterruptedException {
        if (!asset.matches("[a-zA-Z0-9_.-]{1,180}") || asset.contains("..")) throw new IllegalArgumentException("无效的资源");
        relay(office.get(request, id), "/univer-viewer/assets/" + asset, request, response, true);
    }

    @RequestMapping(value={"/{id}/data", "/{id}/data/**"}, method={RequestMethod.GET, RequestMethod.POST, RequestMethod.PUT})
    public void data(@PathVariable String id, HttpServletRequest request, HttpServletResponse response)
            throws IOException, InterruptedException {
        var draft = office.get(request, id);
        String suffix = request.getRequestURI().substring((ROOT + id + "/data").length());
        if (!allowed(suffix, request.getMethod())) throw new IllegalArgumentException("不支持的文档操作");
        String query = request.getQueryString();
        if (query != null && (query.length() > 8192 || query.contains("#"))) throw new IllegalArgumentException("无效的查询条件");
        relay(draft, draft.prefix() + suffix + (query == null ? "" : "?" + query), request, response, false);
    }

    static boolean allowed(String suffix, String method) {
        if (suffix.contains("..") || suffix.contains("//") || !suffix.matches("[A-Za-z0-9_./~:@-]{0,1024}")) return false;
        if (suffix.startsWith("/universer-api/")) {
            return suffix.startsWith("/universer-api/snapshot/") || suffix.startsWith("/universer-api/comb/")
                    || suffix.equals("/universer-api/user/session-ticket") || suffix.startsWith("/universer-api/authz/")
                    || suffix.startsWith("/universer-api/history/") || suffix.startsWith("/universer-api/resource/");
        }
        return "GET".equals(method) && (suffix.isEmpty() || suffix.equals("/units") || suffix.equals("/worktrees")
                || suffix.startsWith("/units/") || suffix.startsWith("/assets/"));
    }

    private static void relay(AiOffice.Draft draft, String route, HttpServletRequest request,
                              HttpServletResponse response, boolean asset) throws IOException, InterruptedException {
        var target = HttpRequest.newBuilder(URI.create(draft.origin() + route)).timeout(Duration.ofSeconds(45));
        for (String header : List.of("Content-Type","Accept","Accept-Language","Range")) {
            if (request.getHeader(header) != null) target.header(header, request.getHeader(header));
        }
        if (!"GET".equals(request.getMethod())) {
            byte[] data = request.getInputStream().readNBytes(AiFiles.MAX_BYTES + 1);
            if (data.length > AiFiles.MAX_BYTES) throw new IllegalArgumentException("文档请求过大");
            target.method(request.getMethod(), HttpRequest.BodyPublishers.ofByteArray(data));
        }
        var result = HTTP.send(target.build(), HttpResponse.BodyHandlers.ofInputStream());
        try (var in = result.body()) {
            response.setStatus(result.statusCode());
            response.setHeader("Cache-Control", asset ? "private, max-age=86400" : "no-store");
            response.setHeader("X-Content-Type-Options", "nosniff");
            if (!asset) response.setHeader("Content-Security-Policy", "default-src 'none'; sandbox");
            for (String name : List.of("Content-Type","Content-Range","Accept-Ranges","Content-Length"))
                result.headers().firstValue(name).ifPresent(value -> response.setHeader(name, value));
            in.transferTo(response.getOutputStream());
        }
    }
}
