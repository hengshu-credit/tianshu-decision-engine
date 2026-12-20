package com.hengshucredit.rule.server.ai;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.sftp.DefaultSftpClient;
import com.hengshucredit.rule.server.sftp.EngineSftpAccounts;
import com.hengshucredit.rule.server.sftp.SftpBrowser;
import com.hengshucredit.rule.server.upload.UploadSecurity;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.apache.poi.xslf.usermodel.XSLFTable;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** 只读取用户明确引用且当前仍有权下载的文件。写出始终限定在本人 /ai。 */
@Service
public final class AiFiles {
    static final int MAX_BYTES = 10 << 20;
    private static final int MAX_TEXT = 120000;
    private static final Set<String> TEXT = Set.of("md","txt","json","csv","tsv","xml","sql","yaml","yml","log","ql","html","htm");
    private static final Pattern GENERATED = Pattern.compile("(?m)^\\x60{3}file(-base64|-office)?:([^\\r\\n]+)\\r?\\n([\\s\\S]*?)\\r?\\n\\x60{3}[ \\t]*\\r?$");
    private static final Pattern UNSAFE_NAME = Pattern.compile("[%/\\\\:*?\"<>|\\p{Cc}\\p{Cf}]");
    private static final Pattern BINARY = Pattern.compile("(?i)\\.(xlsx|docx|pptx|pdf|png|jpe?g|exe|zip)$");
    public record Delivery(String name, String savedName, String status, String kind, long size, byte[] data) {
        public Delivery(String name, String savedName, String status, String kind, long size) {
            this(name, savedName, status, kind, size, null);
        }
        Delivery metadata() { return data == null ? this : new Delivery(name, savedName, status, kind, size); }
    }
    record Generated(String answer, List<Delivery> deliveries) {}
    record Collected(List<Attachment> attachments, List<Delivery> uploads) {}
    private final ConsoleProjectAccess access;
    private final EngineSftpAccounts accounts;
    private final DefaultSftpClient client;
    private final UploadSecurity scanner;
    private final SftpBrowser browser;

    public AiFiles(ConsoleProjectAccess access, EngineSftpAccounts accounts, DefaultSftpClient client,
                   UploadSecurity scanner, SftpBrowser browser) {
        this.access = access;
        this.accounts = accounts;
        this.client = client;
        this.scanner = scanner;
        this.browser = browser;
    }

    public record Attachment(String name, String mime, String content) {}

    /** 只允许指定数据源和相对路径，账户和根目录由 SftpBrowser 从会话及授权资源确定。 */
    public record Reference(String source, Long projectId, String path) {
        // 兼容旧对话中直接提交的文件名，仍严格限定为本人 /ai 下的单个文件。
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        public Reference(String name) {
            this("ENGINE", null, "ai/" + DefaultSftpClient.aiFilename(name));
        }

        String filename() {
            if (path == null) throw new IllegalArgumentException("请选择 SFTP 文件");
            return UploadSecurity.filename(path.substring(path.lastIndexOf('/') + 1));
        }
    }

    private byte[] read(Reference ref, int limit) {
        owner();
        if (ref == null || limit <= 0) throw new IllegalArgumentException("SFTP 引用无效或附件超过上限");
        byte[] bytes = browser.readLimited(ref.source(), ref.projectId(), ref.path(), limit);
        if (bytes.length == 0) throw new IllegalArgumentException("不能引用空文件");
        return bytes;
    }

    long owner() {
        var scope = access.current();
        if (scope == null || scope.userId() == null || scope.userId() <= 0 || !scope.globalCan(AiController.USE))
            throw new ConsoleAccessDeniedException("当前账户未获 AI 助手权限");
        return scope.userId();
    }

    private long fileOwner(boolean write) {
        long id = owner();
        access.requirePermission(write ? "builtin-sftp:upload" : "builtin-sftp:download", null);
        if (!accounts.permitsPersonalFiles(id, write))
            throw new ConsoleAccessDeniedException("当前账户的个人 SFTP 未开通、已暂停或没有所需读写权限");
        return id;
    }

    /** 内置读取含项目覆盖，写出只认个人全局授权。实际操作再次鉴权。 */
    boolean canAccess(boolean write) {
        long id = owner();
        return (write ? access.current().globalCan("builtin-sftp:upload") : access.current().can("builtin-sftp:download"))
                && accounts.permitsPersonalFiles(id, write);
    }

    public List<DefaultSftpClient.AiFile> list() {
        return client.listAiFiles(fileOwner(false));
    }

    byte[] officeSource(MultipartFile local, Reference selected) throws IOException {
        return officeSource(local, selected, AiFiles.MAX_BYTES);
    }

    byte[] officeSource(MultipartFile local, Reference selected, int maxBytes) throws IOException {
        owner();
        if ((local == null) == (selected == null)) throw new IllegalArgumentException("请选择一个 Office 文件");
        int limit = OfficePolicy.maxBytes(maxBytes);
        String format = OfficeDocument.format(local == null ? selected.filename() : local.getOriginalFilename());
        byte[] data = local == null ? read(selected, limit)
                : UploadSecurity.read(local, limit);
        scan(data);
        OfficeDocument.validate(format, data, limit);
        return data;
    }

    void saveOffice(String name, String format, byte[] data) {
        saveOffice(name, format, data, AiFiles.MAX_BYTES);
    }

    void saveOffice(String name, String format, byte[] data, int maxBytes) {
        long id = fileOwner(true);
        if (!format.equals(OfficeDocument.format(name))) throw new IllegalArgumentException("保存格式与文档类型不符");
        DefaultSftpClient.aiFilename(name);
        OfficeDocument.validate(format, data, maxBytes);
        scan(data);
        client.writeAiFile(id, name, data);
    }

    byte[] pdf(Reference selected) {
        return pdf(selected, AiFiles.MAX_BYTES);
    }

    byte[] pdf(Reference selected, int maxBytes) {
        if (selected == null || !selected.filename().toLowerCase(Locale.ROOT).endsWith(".pdf"))
            throw new IllegalArgumentException("请选择 PDF 文件");
        byte[] bytes = read(selected, OfficePolicy.maxBytes(maxBytes));
        scan(bytes);
        checkPdf(bytes);
        return bytes;
    }

    private static void checkPdf(byte[] bytes) {
        if (bytes.length < 5 || !new String(bytes, 0, 5, StandardCharsets.US_ASCII).equals("%PDF-"))
            throw new IllegalArgumentException("PDF 文件格式不正确");
    }

    /** PDF 只预览，不进入模型附件。留存时也要求校验格式和扫描原件。 */
    Delivery retainPdf(MultipartFile file, String mode, Runnable recheck) throws IOException {
        return retainPdf(file, mode, recheck, AiFiles.MAX_BYTES);
    }

    Delivery retainPdf(MultipartFile file, String mode, Runnable recheck, int maxBytes) throws IOException {
        int limit = OfficePolicy.maxBytes(maxBytes);
        byte[] bytes = UploadSecurity.read(file, limit);
        String name = UploadSecurity.filename(file.getOriginalFilename());
        if (!name.toLowerCase(Locale.ROOT).endsWith(".pdf")) throw new IllegalArgumentException("请选择 PDF 文件");
        checkPdf(bytes);
        scan(bytes);
        return retainUpload(name, bytes, mode, recheck);
    }

    /** 按次选择直接上传及 SFTP 附件，不持有跨账户文件缓存。 */
    public List<Attachment> collect(List<MultipartFile> uploaded, List<Reference> selected) throws IOException {
        return collectForTurn(uploaded, selected, "read-only", () -> {}).attachments();
    }

    Collected collectForTurn(List<MultipartFile> uploaded, List<Reference> selected, String mode,
                             Runnable recheck) throws IOException {
        owner();
        if (uploaded.size() + selected.size() > 6) throw new IllegalArgumentException("每次最多选择 6 个附件");
        int remaining = MAX_BYTES;
        var attachments = new ArrayList<Attachment>();
        var originals = new ArrayList<byte[]>();
        Set<String> names = new HashSet<>();
        for (var file : uploaded) {
            byte[] bytes = UploadSecurity.read(file, remaining);
            remaining -= bytes.length;
            String name = uniqueName(file.getOriginalFilename(), names);
            attachments.add(parse(name, bytes));
            originals.add(bytes);
        }
        for (var ref : selected) {
            byte[] bytes = read(ref, remaining);
            remaining -= bytes.length;
            String name = ref.filename();
            if (!names.add(name)) throw new IllegalArgumentException("本次附件存在重名文件，请重新选择");
            attachments.add(parse(name, bytes));
        }
        // 全批校验通过后留存原字节，避免把解析出的表格文本或图片 Base64 当作原件。
        var uploads = new ArrayList<Delivery>();
        for (int i = 0; i < originals.size(); i++) {
            uploads.add(retainUpload(attachments.get(i).name(), originals.get(i), mode, recheck));
        }
        return new Collected(attachments, List.copyOf(uploads));
    }

    /** 同名附件保留各自内容，并在传给模型前用稳定后缀区分文件名。 */
    private static String uniqueName(String name, Set<String> used) {
        if (used.add(name)) return name;
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String suffix = dot > 0 ? name.substring(dot) : "";
        for (int index = 2; ; index++) {
            String indexSuffix = "-" + index;
            String candidate = base + indexSuffix + suffix;
            if (candidate.length() > 255) {
                int maxBase = 255 - indexSuffix.length() - suffix.length();
                if (maxBase <= 0) throw new IllegalArgumentException("附件文件名过长");
                base = base.substring(0, Math.min(base.length(), maxBase));
                candidate = base + indexSuffix + suffix;
            }
            if (used.add(candidate)) return candidate;
        }
    }

    private static boolean validName(String name) {
        if (name == null || name.length() > 104 || UNSAFE_NAME.matcher(name).find()
                || name.getBytes(StandardCharsets.UTF_8).length > 255) return false;
        try {
            DefaultSftpClient.aiFilename(name);
            return true;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    /** 仅传入已通过格式校验和安全扫描的上传原件。 */
    Delivery retainUpload(String name, byte[] bytes, String mode, Runnable recheck) {
        return retain(name, bytes, "UPLOAD", mode, recheck);
    }

    private Delivery retain(String name, byte[] bytes, String kind, String mode, Runnable recheck) {
        if (!"workspace-write".equals(mode) && !"danger-full-access".equals(mode))
            return new Delivery(name, null, "READ_ONLY", kind, bytes.length);
        try {
            long id = fileOwner(true);
            DefaultSftpClient.aiFilename(name);
            recheck.run();
            if (id != fileOwner(true)) throw new ConsoleAccessDeniedException("账户已切换");
            String stored = client.retainAiFile(id, name, bytes);
            return new Delivery(name, stored, "SAVED", kind, bytes.length);
        } catch (ConsoleAccessDeniedException denied) {
            return new Delivery(name, null, "NO_ACCESS", kind, bytes.length);
        } catch (RuntimeException unavailable) {
            // 不让独立文件写入失败触发模型或工具重试，也不向客户端泄露内部路径和凭据。
            return new Delivery(name, null, "FAILED", kind, bytes.length);
        }
    }

    /** 输出格式与上传解析器独立。二进制原件仅在当前回执传输，不能写入历史。 */
    List<Delivery> deliverGenerated(String answer, String mode, Runnable recheck) {
        return generate(answer, mode, recheck).deliveries();
    }

    Generated generate(String answer, String mode, Runnable recheck) {
        if (answer == null || !answer.contains("```file")) return new Generated(answer, List.of());
        var receipts = new ArrayList<Delivery>();
        var match = GENERATED.matcher(answer);
        var visible = new StringBuilder();
        int remaining = MAX_BYTES;
        while (match.find()) {
            String encoding = match.group(1);
            String name = match.group(2).strip();
            String content = match.group(3);
            String replacement = "（文件名、格式或数量无效，未生成文件）";
            if (receipts.size() < 6 && validName(name) && !content.isEmpty()
                    && (encoding != null || !BINARY.matcher(name).find())) {
                try {
                    byte[] bytes = encode(name, encoding, content);
                    if (bytes.length == 0 || bytes.length > remaining) throw new IllegalArgumentException();
                    remaining -= bytes.length;
                    var delivery = deliverBytes(name, bytes, encoding != null, mode, recheck);
                    receipts.add(delivery);
                    replacement = encoding == null ? match.group() : "（已生成二进制文件，见会话文件）";
                } catch (ScanFailure blocked) {
                    receipts.add(new Delivery(name, null, "FAILED", "GENERATED", 0));
                    replacement = "（文件未通过安全扫描，未交付）";
                } catch (IOException | IllegalArgumentException invalid) {
                    receipts.add(new Delivery(name, null, "INVALID_CONTENT", "GENERATED", 0));
                    replacement = "（文件格式无效、过大或未通过扫描，未生成文件）";
                }
            }
            match.appendReplacement(visible, java.util.regex.Matcher.quoteReplacement(replacement));
        }
        return new Generated(match.appendTail(visible).toString(), List.copyOf(receipts));
    }

    private static byte[] encode(String name, String encoding, String body) throws IOException {
        if ("-base64".equals(encoding)) {
            String data = body.replace("\r","").replace("\n","");
            byte[] bytes = Base64.getDecoder().decode(data);
            if (!Base64.getEncoder().encodeToString(bytes).equals(data)) throw new IllegalArgumentException();
            return bytes;
        }
        if (body.length() > MAX_TEXT || body.indexOf(0) >= 0) throw new IllegalArgumentException();
        if ("-office".equals(encoding)) {
            String format = OfficeDocument.format(name);
            var blocks = new com.fasterxml.jackson.databind.ObjectMapper()
                    .readerForArrayOf(OfficeDocument.Block.class)
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .<OfficeDocument.Block[]>readValue(body);
            if (blocks == null || blocks.length == 0) throw new IllegalArgumentException();
            return OfficeDocument.create(new OfficeDocument.Draft(name.substring(0, name.lastIndexOf('.')),
                    format, java.util.Arrays.asList(blocks)));
        }
        return body.getBytes(StandardCharsets.UTF_8);
    }

    private void validateGenerated(String name, byte[] bytes) {
        if (!validName(name) || bytes.length == 0 || bytes.length > MAX_BYTES)
            throw new IllegalArgumentException("生成文件名无效、内容为空或超过 10 MiB");
        String ext = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        if (name.contains(".") && Set.of("xlsx", "docx", "pptx").contains(ext)) OfficeDocument.validate(ext, bytes);
        if (name.toLowerCase(Locale.ROOT).endsWith(".pdf")) checkPdf(bytes);
        scan(bytes);
    }

    Delivery deliverBytes(String name, byte[] bytes, boolean binary, String mode, Runnable recheck) {
        validateGenerated(name, bytes);
        var receipt = retain(name, bytes, binary ? "BINARY" : "GENERATED", mode, recheck);
        return !binary ? receipt : new Delivery(name, receipt.savedName(), receipt.status(), receipt.kind(), bytes.length, bytes);
    }

    /** 文件卡片上的另存副本，已有文件不覆盖。 */
    public void save(String name, String text) {
        long id = fileOwner(true);
        if (text == null || text.isEmpty() || text.length() > MAX_TEXT || text.indexOf(0)>=0) throw new IllegalArgumentException("保存内容为空或过长");
        if (!validName(name) || BINARY.matcher(name).find()) throw new IllegalArgumentException("请使用有效的文本文件名，二进制文件请提交原件");
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        scan(bytes);
        client.writeAiFile(id, name, bytes);
    }

    void saveBinary(MultipartFile file) throws IOException {
        long id = fileOwner(true);
        String name = file.getOriginalFilename();
        byte[] bytes = UploadSecurity.read(file, MAX_BYTES);
        validateGenerated(name, bytes);
        client.writeAiFile(id, name, bytes);
    }

    private static final class ScanFailure extends IllegalArgumentException {
        ScanFailure(String message) { super(message); }
    }

    void scan(byte[] bytes) {
        var result = scanner.scan(bytes);
        if (!"CLEAN".equals(result.status())) throw new ScanFailure("文件未通过安全扫描：" + result.message());
    }

    private Attachment parse(String name, byte[] bytes) throws IOException {
        UploadSecurity.filename(name);
        scan(bytes);
        var suffix = name.substring(name.lastIndexOf('.')+1).toLowerCase(Locale.ROOT);
        if (Set.of("xlsx", "docx", "pptx").contains(suffix)) OfficeDocument.validate(suffix, bytes);
        var out = new StringBuilder();
        if ("png".equals(suffix) || "jpg".equals(suffix) || "jpeg".equals(suffix)) {
            boolean png = "png".equals(suffix);
            if (bytes.length < 12 || (png ? ByteBuffer.wrap(bytes).getLong() != 0x89504e470d0a1a0aL
                    : (bytes[0] & 255) != 255 || (bytes[1] & 255) != 216))
                throw new IllegalArgumentException("请检查图片格式");
            return new Attachment(name, png ? "image/png" : "image/jpeg", Base64.getEncoder().encodeToString(bytes));
        }
        if (TEXT.contains(suffix)) {
            out.append(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)));
        } else if ("xlsx".equals(suffix)) {
            try (var book = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
                var formatter = new DataFormatter(Locale.ROOT);
                for (var sheet : book) {
                    out.append('[').append(sheet.getSheetName()).append("]\n");
                    for (var row : sheet) {
                        for (var cell : row) {
                            out.append(cell.getAddress()).append('=').append(formatter.formatCellValue(cell)).append('\t');
                            checkSize(out);
                        }
                        out.append('\n');
                    }
                }
            }
        } else if ("docx".equals(suffix)) {
            try (var doc = new XWPFDocument(new ByteArrayInputStream(bytes))) {
                for (var p : doc.getParagraphs()) { out.append(p.getText()).append('\n'); checkSize(out); }
                for (var table : doc.getTables()) { out.append(table.getText()).append('\n'); checkSize(out); }
            }
        } else if ("pptx".equals(suffix)) {
            try (var deck = new XMLSlideShow(new ByteArrayInputStream(bytes))) {
                for (var slide : deck.getSlides()) {
                    out.append("第 ").append(slide.getSlideNumber()).append(" 页\n");
                    for (var shape : slide.getShapes()) {
                        if (shape instanceof XSLFTextShape text) out.append(text.getText()).append('\n');
                        if (shape instanceof XSLFTable table) for (var row : table.getRows()) {
                            for (var cell : row.getCells()) out.append(cell.getText()).append('\t');
                            out.append('\n');
                        }
                        checkSize(out);
                    }
                }
            }
        } else throw new IllegalArgumentException("附件支持 UTF-8 文本、XLSX、DOCX、PPTX、PNG 和 JPEG");
        checkSize(out);
        if (out.isEmpty() || out.indexOf("\0") >= 0) throw new IllegalArgumentException("附件未包含可用文本");
        return new Attachment(name, "text/plain", out.toString());
    }

    private static void checkSize(StringBuilder text) {
        if (text.length() > MAX_TEXT) throw new IllegalArgumentException("单份附件解析后不能超过 12 万字符，请拆分后上传");
    }
}
