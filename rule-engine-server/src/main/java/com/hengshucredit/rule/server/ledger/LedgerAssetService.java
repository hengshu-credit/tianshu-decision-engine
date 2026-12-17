package com.hengshucredit.rule.server.ledger;

import com.hengshucredit.rule.server.upload.UploadSecurity;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.model.PlatformException;
import com.hengshucredit.rule.model.dto.LedgerRequests;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import static com.hengshucredit.rule.server.ledger.LedgerAccess.number;

/** 管理台账图片的上传、检测、隔离及共享。通过扫描的图片重新编码为 PNG，文章发布还要复核素材归属。 */
@Service
public class LedgerAssetService {
    static final int MAX_UPLOAD_BYTES = 5 * 1024 * 1024;
    private static final Semaphore PROCESSING = new Semaphore(2);
    private static final String TABLE = "rule_ledger_asset";
    private static final String COLUMNS = "item.id,item.name,item.content_type,item.size_bytes,item.source_size,item.width,item.height,item.scope,item.project_id,item.owner_user_id,item.owner_name,item.scan_status,item.scan_message,item.lock_version,item.create_time,item.update_time";
    private final LedgerRepository repository;
    private final LedgerAccess access;
    private final UploadSecurity antivirus;
    private final com.hengshucredit.rule.server.service.SharedFileStore files;
    /**
     * 绑定权限检查、病毒扫描与素材对象存储。
     *
     * @param repository 台账数据访问组件
     * @param access 账户与台账权限检查器
     * @param antivirus 上传内容扫描服务
     * @param files 图片及待检原件存储
     */
    public LedgerAssetService(LedgerRepository repository, LedgerAccess access, UploadSecurity antivirus, com.hengshucredit.rule.server.service.SharedFileStore files) { this.files = files; this.repository = repository; this.access = access; this.antivirus = antivirus; }

    /**
     * 在可见范围内按项目、检测状态和名称查找素材。
     *
     * @param scope 待筛选的可见范围
     * @param projectId 限定的所属项目主键
     * @param status 素材扫描状态
     * @param keyword 可选的检索词
     * @param page 从1开始的页码
     * @param size 每页记录数，最多100条
     * @return 包含管理能力和预览入口的分页结果
     */
    public Page<Map<String, Object>> list(String scope, Long projectId, String status, String keyword, int page, int size) {
        access.userId();
        String where = "FROM " + TABLE + " item WHERE " + repository.visible(TABLE, "item");
        var args = new ArrayList<Object>();
        if (scope != null && !scope.isBlank()) { where += " AND item.scope = ?"; args.add(scope); }
        if (projectId != null) { where += " AND item.project_id = ?"; args.add(projectId); }
        if (status != null && !status.isBlank()) { where += " AND item.scan_status = ?"; args.add(status); }
        if (keyword != null && !keyword.isBlank()) { where += " AND item.name LIKE ?"; args.add("%" + keyword + "%"); }
        var result = repository.page(COLUMNS, where, "item.update_time DESC,item.id DESC", args, page, size);
        result.setRecords(result.getRecords().stream().map(this::metadata).toList());
        return result;
    }

    /**
     * 核对原件大小、签名与扩展名，先以私有待检状态登记，再尝试扫描。
     *
     * @param file 待上传的图片文件
     * @return 当前素材元数据及检测结果
     * @throws IOException 读取或转换素材失败
     */
    @Transactional
    public Map<String, Object> upload(MultipartFile file) throws IOException {
        access.userId(); access.requireWrite();
        String name = filename(file.getOriginalFilename());
        byte[] bytes = UploadSecurity.read(file, MAX_UPLOAD_BYTES);
        String type = detect(bytes, name);
        long id = repository.insert("INSERT INTO rule_ledger_asset (name,content_type,size_bytes,source_size,sha256,scope,owner_user_id,owner_name,scan_status) VALUES (?,?,?,?,?,'PRIVATE',?,?,'PENDING')",
                name, type, bytes.length, bytes.length, digest(bytes), access.userId(), access.actor());
        return process(repository.one(TABLE, id, true), bytes);
    }

    /**
     * 按原版本重试未通过的检测，已通过时直接读取元数据。
     *
     * @param id 素材主键
     * @param version 操作前读取的乐观锁版本
     * @return 重检后的素材状态
     */
    @Transactional
    public Map<String, Object> retry(long id, Long version) {
        var row = repository.one(TABLE, id, true);
        access.requireEdit(TABLE, row); LedgerAccess.version(row, version);
        if ("CLEAN".equals(row.get("scan_status"))) return metadata(row);
        return process(row, null);
    }

    /**
     * 限制并发检测数量，扫描通过后重新编码 PNG，处理失败时按状态保留原件供重试。
     *
     * @param row 已锁定的素材行
     * @param upload 新上传的原始字节，重试时为空
     * @return 处理后或等待处理的素材信息
     */
    private Map<String, Object> process(Map<String, Object> row, byte[] upload) {
        long id = number(row.get("id"));
        String hash = (String) row.get("sha256");
        String pending = "ledger/pending/" + id + "/" + hash;
        boolean stored = upload == null && row.get("raw_content") == null;
        if (!PROCESSING.tryAcquire()) {
            if (upload != null) storePending(id, hash, pending, upload, true);
            return metadata(row);
        }
        try {
            byte[] bytes = upload == null ? (byte[])row.get("raw_content") : upload;
            if (bytes == null) bytes = files.read(pending, hash, MAX_UPLOAD_BYTES);
            var result = antivirus.scan(bytes);
            byte[] png = null; Integer width = null, height = null;
            if ("CLEAN".equals(result.status())) {
                try {
                    var image = normalizeImage(bytes);
                    png = image.bytes(); width = image.width(); height = image.height();
                } catch (IOException | RuntimeException error) {
                    result = new UploadSecurity.Result("QUARANTINED", "图片格式或尺寸校验失败，素材已隔离");
                }
            }
            if (png != null) {
                String pngHash = digest(png);
                files.put("ledger/png/" + pngHash, pngHash, png);
                repository.update("INSERT INTO rule_ledger_asset_file(asset_id,png_digest) VALUES(?,?)", id, pngHash);
                if (stored) cleanupPending(id, hash, true);
            } else if (!stored) {
                storePending(id, hash, pending, bytes, upload != null);
            }
            repository.update("UPDATE rule_ledger_asset SET scan_status=?,scan_message=?,content=?,raw_content=?,content_type=?,size_bytes=?,width=?,height=?,lock_version=lock_version+1,update_time=CURRENT_TIMESTAMP WHERE id=?",
                    result.status(), result.message(), null, null, png == null ? row.get("content_type") : "image/png", png == null ? number(row.get("source_size")) : png.length,
                    width, height, row.get("id"));
            return metadata(repository.one(TABLE, number(row.get("id")), false));
        } finally { PROCESSING.release(); }
    }

    /**
     * 将原始图片保存至待检区，新素材所在事务回滚时清理临时原件。
     *
     * @param id 素材主键
     * @param hash 原始上传内容的SHA-256摘要
     * @param ref 待检对象的存储路径
     * @param bytes 原始图片字节
     * @param newAsset 是否为本次新登记素材
     */
    private void storePending(long id, String hash, String ref, byte[] bytes, boolean newAsset) {
        files.put(ref, hash, bytes);
        if (newAsset) cleanupPending(id, hash, false);
    }

    /**
     * 根据事务最终结果延迟清理待检原件，避免回滚后丢失可重试内容。
     *
     * @param id 素材主键
     * @param hash 原始上传内容的SHA-256摘要
     * @param onCommit 为真时提交后删除，否则回滚后删除
     */
    private void cleanupPending(long id, String hash, boolean onCommit) {
        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                new org.springframework.transaction.support.TransactionSynchronization() {
                    /**
                     * 在事务回调中只按预定的提交或回滚状态移除相应原件。
                     *
                     * @param status 事务管理器报告的最终状态
                     */
                    @Override public void afterCompletion(int status) {
                        if (status == (onCommit ? STATUS_COMMITTED : STATUS_ROLLED_BACK)) files.removePending(id, hash);
                    }
                });
    }

    /**
     * 按版本更新名称和归属范围，变更共享范围前检查检测状态、引用及目标权限。
     *
     * @param id 素材主键
     * @param input 名称与共享范围及旧版本号
     * @return 更新后的素材信息
     */
    @Transactional
    public Map<String, Object> update(long id, LedgerRequests.Asset input) {
        var row = repository.one(TABLE, id, true);
        access.requireEdit(TABLE, row); LedgerAccess.version(row, input.version());
        String name = filename(input.name());
        String scope = input.scope(); Long projectId = input.projectId();
        boolean moving = !java.util.Objects.equals(scope, row.get("scope")) || ("PROJECT".equals(scope) && number(row.get("project_id")) != (projectId == null ? 0 : projectId));
        if (moving) {
            if (!"CLEAN".equals(row.get("scan_status"))) throw new IllegalArgumentException("检测通过后才可调整素材共享范围");
            if (repository.referenced("ASSET", id) && !canSharePrivate(row)) throw new IllegalArgumentException("已共享素材被文章或历史版本引用，不能改变访问范围");
            if (!"PRIVATE".equals(scope)) access.requireTarget(scope, projectId);
            else if (number(row.get("owner_user_id")) != access.userId()) throw new IllegalArgumentException("不能将他人的素材变更为私有");
        }
        if (!Set.of("PRIVATE", "GLOBAL", "PROJECT").contains(scope)) throw new IllegalArgumentException("无效素材范围");
        repository.update("UPDATE rule_ledger_asset SET name=?,scope=?,project_id=?,lock_version=lock_version+1,update_time=CURRENT_TIMESTAMP WHERE id=?", name, scope, "PROJECT".equals(scope) ? projectId : null, id);
        return metadata(repository.one(TABLE, id, false));
    }

    /**
     * 先按主键顺序锁定并校验所有素材，确认均未被引用后再批量删除。
     *
     * @param ids 1至100个有效素材主键
     */
    @Transactional
    public void delete(List<Long> ids) {
        if (ids == null || ids.isEmpty() || ids.size() > 100 || ids.stream().anyMatch(id -> id == null || id <= 0)) throw new IllegalArgumentException("请选择 1 至 100 个有效素材");
        for (long id : ids.stream().distinct().sorted().toList()) {
            var row = repository.one(TABLE, id, true); access.requireEdit(TABLE, row);
            if (repository.referenced("ASSET", id)) throw new IllegalArgumentException("素材已被草稿或历史版本引用，不能删除");
            if (!"CLEAN".equals(row.get("scan_status")) && row.get("raw_content") == null) cleanupPending(id, (String)row.get("sha256"), true);
        }
        for (long id : ids.stream().distinct().toList()) repository.update("DELETE FROM rule_ledger_asset WHERE id=?", id);
    }

    /**
     * 仅允许读取检测通过的素材，旧库内嵌内容首次读取时迁移到文件存储。
     *
     * @param id 素材主键
     * @return 可供预览或下载的安全图片字节
     */
    @Transactional
    public byte[] content(long id) {
        var row = repository.one(TABLE, id, false);
        if (!"CLEAN".equals(row.get("scan_status"))) throw new PlatformException(PlatformCode.RESOURCE_CONFLICT, "素材尚未通过安全检测，不能预览或下载");
        if (row.get("content") instanceof byte[] legacy) {
            row = repository.one(TABLE, id, true);
            if (row.get("content") instanceof byte[]) {
                String hash = digest(legacy);
                files.put("ledger/png/" + hash, hash, legacy);
                repository.update("INSERT INTO rule_ledger_asset_file(asset_id,png_digest) VALUES(?,?)", id, hash);
                repository.update("UPDATE rule_ledger_asset SET content=NULL WHERE id=?", id);
            }
            return legacy;
        }
        String hash = repository.queryForObject("SELECT png_digest FROM rule_ledger_asset_file WHERE asset_id=?", String.class, id);
        return files.read("ledger/png/" + hash, hash, 16L * 1024 * 1024);
    }
    /**
     * 按可见范围读取素材状态与引用情况。
     *
     * @param id 素材主键
     * @return 不含图片字节的素材信息
     */
    public Map<String, Object> get(long id) { return metadata(repository.one(TABLE, id, false)); }

    /**
     * 调用方先锁定文章，再锁定素材检查引用。发布时要求检测通过且范围兼容，符合条件的本人私有素材随文章共享。
     *
     * @param id 素材主键
     * @param targetScope 文章拟发布范围
     * @param projectId 限定的所属项目主键
     * @param publishing 是否正在正式发布
     * @param articleId 台账文章主键
     */
    public void requireReference(long id, String targetScope, Long projectId, boolean publishing, long articleId) {
        var asset = repository.one(TABLE, id, true);
        if (!publishing) return;
        if (!"CLEAN".equals(asset.get("scan_status"))) throw new IllegalArgumentException("文章含待检或隔离素材，不能发布");
        if ("PRIVATE".equals(asset.get("scope"))) {
            if (number(asset.get("owner_user_id")) != access.userId()) throw new IllegalArgumentException("不能发布他人的私有素材");
            Long count = repository.queryForObject("SELECT (SELECT COUNT(*) FROM rule_ledger_revision_reference WHERE ref_type='ASSET' AND ref_id=?) + (SELECT COUNT(*) FROM rule_ledger_draft_reference WHERE ref_type='ASSET' AND ref_id=? AND article_id<>?)", Long.class, id, id, articleId);
            if (count != null && count > 0) throw new IllegalArgumentException("私有素材被其他草稿引用，请先在素材库明确共享范围");
            access.requireTarget(targetScope, projectId);
            repository.update("UPDATE rule_ledger_asset SET scope=?,project_id=?,lock_version=lock_version+1,update_time=CURRENT_TIMESTAMP WHERE id=?", targetScope, "PROJECT".equals(targetScope) ? projectId : null, id);
        } else if (!"GLOBAL".equals(asset.get("scope")) && !("PROJECT".equals(targetScope) && number(asset.get("project_id")) == (projectId == null ? 0 : projectId))) {
            throw new IllegalArgumentException("项目素材不能在其他项目或全局文章中发布，请使用同范围或全局素材");
        }
    }

    /**
     * 为列表与详情计算可编辑性、共享条件及内容地址，未通过检测的记录没有下载地址。
     *
     * @param row 素材存储记录
     * @return 供控制台使用的素材元数据
     */
    Map<String, Object> metadata(Map<String, Object> row) {
        var result = new LinkedHashMap<String, Object>();
        String[] source = {"id","name","content_type","size_bytes","source_size","width","height","scope","project_id","owner_user_id","owner_name","scan_status","scan_message","lock_version","create_time","update_time"};
        String[] target = {"id","name","contentType","sizeBytes","sourceSize","width","height","scope","projectId","ownerUserId","ownerName","scanStatus","scanMessage","version","createTime","updateTime"};
        for (int i = 0; i < source.length; i++) result.put(target[i], row.get(source[i]));
        result.put("projectName", repository.projectName(row.get("project_id")));
        boolean canManage = access.canEdit(row);
        boolean referenced = repository.referenced("ASSET", number(row.get("id")));
        result.put("canManage", canManage);
        result.put("canChangeScope", canManage && "CLEAN".equals(row.get("scan_status")) && (!referenced || canSharePrivate(row)));
        result.put("contentUrl", "CLEAN".equals(row.get("scan_status")) ? "/api/rule/ledger/assets/" + row.get("id") + "/content" : null);
        result.put("referenced", referenced);
        return result;
    }
    /**
     * 已引用素材变更范围时检查是否属于本人且尚未进入任何发布版本。
     *
     * @param row 素材存储记录
     * @return 是否允许显式共享该私有素材
     */
    private boolean canSharePrivate(Map<String, Object> row) {
        if (!"PRIVATE".equals(row.get("scope")) || number(row.get("owner_user_id")) != access.userId()) return false;
        Long published = repository.queryForObject("SELECT COUNT(*) FROM rule_ledger_revision_reference WHERE ref_type='ASSET' AND ref_id=?", Long.class, row.get("id"));
        return published != null && published == 0;
    }
    /**
     * 上传或改名时执行统一的文件名安全检查。
     *
     * @param name 上传或编辑时指定的名称
     * @return 校验通过的文件名
     */
    static String filename(String name) {
        return UploadSecurity.filename(name);
    }
    /**
     * 同时检查文件头和扩展名，拒绝伪装成图片的文件。
     *
     * @param bytes 原始图片字节
     * @param filename 经检查的文件名
     * @return 匹配的 PNG、JPEG 或 WebP 媒体类型
     */
    static String detect(byte[] bytes, String filename) {
        String name = filename.toLowerCase(Locale.ROOT);
        boolean png = bytes.length >= 8 && bytes[0] == (byte) 137 && bytes[1] == 80 && bytes[2] == 78 && bytes[3] == 71 && bytes[4] == 13 && bytes[5] == 10 && bytes[6] == 26 && bytes[7] == 10;
        boolean jpeg = bytes.length >= 3 && bytes[0] == (byte) 255 && bytes[1] == (byte) 216 && bytes[2] == (byte) 255;
        boolean webp = bytes.length >= 12 && new String(bytes, 0, 4, java.nio.charset.StandardCharsets.US_ASCII).equals("RIFF") && new String(bytes, 8, 4, java.nio.charset.StandardCharsets.US_ASCII).equals("WEBP");
        if (png && name.endsWith(".png")) return "image/png";
        if (jpeg && (name.endsWith(".jpg") || name.endsWith(".jpeg"))) return "image/jpeg";
        if (webp && name.endsWith(".webp")) return "image/webp";
        throw new IllegalArgumentException("只接受内容与扩展名一致的 PNG、JPEG、WebP 图片");
    }
    /**
     * 保存重编码结果及真实图像尺寸，供写入存储和元数据。
     *
     * @param bytes PNG内容
     * @param width 像素宽度
     * @param height 像素高度
     */
    record NormalizedImage(byte[] bytes, int width, int height) { }
    /**
     * 先限制边长及总像素数，再读取首帧并重编码为 PNG，结果超过 16 MiB 时拒绝。
     *
     * @param bytes 原始图片字节
     * @return 可保存的 PNG 图片及其尺寸
     * @throws IOException 读取或转换素材失败
     */
    static NormalizedImage normalizeImage(byte[] bytes) throws IOException {
        try (var stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) throw new IllegalArgumentException("无效图片");
            var reader = readers.next();
            try {
                if (!Set.of("png", "jpeg", "jpg", "webp").contains(reader.getFormatName().toLowerCase(Locale.ROOT))) throw new IllegalArgumentException("不支持此图片格式");
                reader.setInput(stream, true, true);
                int width = reader.getWidth(0), height = reader.getHeight(0);
                if (width < 1 || height < 1 || width > 4096 || height > 4096 || (long) width * height > 16000000) throw new IllegalArgumentException("图片尺寸超过限制");
                var output = new ByteArrayOutputStream();
                if (!ImageIO.write(reader.read(0), "png", output)) throw new IllegalArgumentException("图片不能转换为安全格式");
                if (output.size() > 16 * 1024 * 1024) throw new IllegalArgumentException("图片解码后过大");
                return new NormalizedImage(output.toByteArray(), width, height);
            } finally { reader.dispose(); }
        }
    }
    /**
     * 为原件、重编码内容或文章快照计算内容标识。
     *
     * @param bytes 参与摘要计算的原始内容
     * @return 小写十六进制 SHA-256 摘要
     */
    static String digest(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
