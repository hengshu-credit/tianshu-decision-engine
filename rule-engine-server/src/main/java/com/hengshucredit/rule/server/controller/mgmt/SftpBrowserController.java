package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.server.security.RequirePermission;
import com.hengshucredit.rule.server.sftp.SftpBrowser;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;

/** 在管理会话内访问已授权目录，文件始终作为附件返回。 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/rule/sftp/files/{source}")
@RequirePermission(value = "builtin-sftp:download", anyOf = "sftp:download")
public class SftpBrowserController {
    private final SftpBrowser browser;

    @GetMapping("/list")
    public ApiResponse<SftpBrowser.Listing> list(@PathVariable String source, @RequestParam(required = false) Long projectId,
                                                 @RequestParam(defaultValue = "") String path) {
        return ApiResponse.ok(browser.list(source, projectId, path));
    }

    @GetMapping("/content")
    public ResponseEntity<byte[]> content(@PathVariable String source, @RequestParam(required = false) Long projectId,
                                          @RequestParam String path, @RequestParam(defaultValue = "false") boolean preview) {
        byte[] content = browser.read(source, projectId, path, preview);
        String name = path.substring(path.lastIndexOf('/') + 1);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(name, StandardCharsets.UTF_8).build().toString())
                .contentType(MediaType.APPLICATION_OCTET_STREAM).body(content);
    }

    @PostMapping("/upload")
    @RequirePermission(value = "builtin-sftp:upload", anyOf = "sftp:upload")
    public ApiResponse<Void> upload(@PathVariable String source, @RequestParam(required = false) Long projectId,
                                    @RequestParam(defaultValue = "") String path, @RequestParam MultipartFile file) {
        browser.upload(source, projectId, path, file);
        return ApiResponse.ok();
    }

    @PostMapping("/{action:mkdir|move|delete}")
    @RequirePermission(value = "builtin-sftp:upload", anyOf = "sftp:upload")
    public ApiResponse<Void> change(@PathVariable String source, @PathVariable String action,
                                    @RequestParam(required = false) Long projectId, @RequestParam String path,
                                    @RequestParam(required = false) String destination) {
        browser.change(source, projectId, action, path, destination);
        return ApiResponse.ok();
    }
}
