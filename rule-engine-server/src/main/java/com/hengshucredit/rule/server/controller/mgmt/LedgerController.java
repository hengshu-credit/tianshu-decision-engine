package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.model.dto.LedgerRequests;
import com.hengshucredit.rule.server.ledger.LedgerArticleService;
import com.hengshucredit.rule.server.ledger.LedgerAssetService;
import com.hengshucredit.rule.server.ledger.LedgerQueryService;
import com.hengshucredit.rule.server.ledger.LedgerTypeService;
import com.hengshucredit.rule.server.security.RequirePermission;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;

/** 提供台账时间线、文章草稿和已发布修订查询，以及事件、分类和素材的维护。编辑已存内容时按锁版本检查冲突。需 {@code ledger:view} 权限。 */
@RestController
@RequestMapping("/api/rule/ledger")
@RequirePermission("ledger:view")
@RequiredArgsConstructor
public class LedgerController {
    @jakarta.annotation.Resource private com.hengshucredit.rule.server.sftp.EngineSftpFiles sftpFiles;
    private final LedgerArticleService articles;
    private final LedgerAssetService assets;
    private final LedgerQueryService queries;
    private final LedgerTypeService types;

    /**
     * 加载文章分类与事件类型选项。
     *
     * @return 可用的台账类型目录
     */
    @GetMapping("/types")
    public ApiResponse<?> types() { return ApiResponse.ok(types.list()); }
    /**
     * 新增台账分类或事件类型。需 {@code ledger:manage} 权限。
     *
     * @param request 唯一类型编码、名称与排序值
     * @return 新建的类型信息
     */
    @PostMapping("/types") @RequirePermission("ledger:manage")
    public ApiResponse<?> createType(@RequestBody LedgerRequests.EventType request) { return ApiResponse.ok(types.save(null,request)); }
    /**
     * 修改已有类型定义并核对版本。需 {@code ledger:manage} 权限。
     *
     * @param id 类型主键
     * @param request 类型属性和读取时的锁版本
     * @return 更新后的类型信息
     */
    @PutMapping("/types/{id}") @RequirePermission("ledger:manage")
    public ApiResponse<?> updateType(@PathVariable long id,@RequestBody LedgerRequests.EventType request) { return ApiResponse.ok(types.save(id,request)); }
    /**
     * 按锁版本删除选中的类型。需 {@code ledger:manage} 权限。
     *
     * @param id 类型主键
     * @param version 读取当前记录时取得的乐观锁版本
     * @return 删除成功的空响应
     */
    @DeleteMapping("/types/{id}") @RequirePermission("ledger:manage")
    public ApiResponse<?> deleteType(@PathVariable long id,@RequestParam Long version) { types.delete(id,version); return ApiResponse.ok(); }
    /**
     * 在事件管理页面按关键词和类型筛选。
     *
     * @param keyword 检索当前列表的文字条件
     * @param typeId 事件类型主键
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @return 当前可见的事件页
     */
    @GetMapping("/events/manage")
    public ApiResponse<?> manageEvents(@RequestParam(required=false) String keyword,@RequestParam(required=false) Long typeId,@RequestParam(defaultValue="1") int pageNum,@RequestParam(defaultValue="20") int pageSize) { return ApiResponse.ok(queries.manageEvents(keyword,typeId,pageNum,pageSize)); }

    /**
     * 按项目、分类和关联事件查询指定时间范围内的台账动态。
     *
     * @param scope 资源作用域，GLOBAL 为全局，PROJECT 为项目级
     * @param projectId 所属项目主键
     * @param eventIds 用于筛选文章的关联事件主键
     * @param category 文章分类标识
     * @param keyword 检索当前列表的文字条件
     * @param start 时间窗口起点
     * @param end 时间窗口终点
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @return 按时间排列的台账记录页
     */
    @GetMapping("/timeline")
    public ApiResponse<?> timeline(@RequestParam(required=false) String scope, @RequestParam(required=false) Long projectId,
            @RequestParam(required=false) List<Long> eventIds, @RequestParam(required=false) String category, @RequestParam(required=false) String keyword,
            @RequestParam(required=false) @DateTimeFormat(iso=DateTimeFormat.ISO.DATE_TIME) LocalDateTime start,
            @RequestParam(required=false) @DateTimeFormat(iso=DateTimeFormat.ISO.DATE_TIME) LocalDateTime end,
            @RequestParam(defaultValue="1") int pageNum, @RequestParam(defaultValue="20") int pageSize) {
        return ApiResponse.ok(queries.timeline(new LedgerQueryService.Filter(scope,projectId,eventIds,category,keyword,start,end),pageNum,pageSize));
    }
    /**
     * 按所选月份和筛选条件汇总台账日历。
     *
     * @param month 日历查询月份
     * @param scope 资源作用域，GLOBAL 为全局，PROJECT 为项目级
     * @param projectId 所属项目主键
     * @param eventIds 用于筛选文章的关联事件主键
     * @param category 文章分类标识
     * @param keyword 检索当前列表的文字条件
     * @return 该月各日期的台账分布
     */
    @GetMapping("/calendar")
    public ApiResponse<?> calendar(@RequestParam String month, @RequestParam(required=false) String scope, @RequestParam(required=false) Long projectId,
            @RequestParam(required=false) List<Long> eventIds, @RequestParam(required=false) String category, @RequestParam(required=false) String keyword) {
        return ApiResponse.ok(queries.calendar(month,new LedgerQueryService.Filter(scope,projectId,eventIds,category,keyword,null,null)));
    }
    /**
     * 检索当前可见的文章及其工作区状态。
     *
     * @param status 要筛选的状态
     * @param scope 资源作用域，GLOBAL 为全局，PROJECT 为项目级
     * @param projectId 所属项目主键
     * @param keyword 检索当前列表的文字条件
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @return 文章管理页的记录与分页信息
     */
    @GetMapping("/articles")
    public ApiResponse<?> articles(@RequestParam(required=false) String status, @RequestParam(required=false) String scope, @RequestParam(required=false) Long projectId,
            @RequestParam(required=false) String keyword, @RequestParam(defaultValue="1") int pageNum, @RequestParam(defaultValue="20") int pageSize) {
        return ApiResponse.ok(articles.list(status,scope,projectId,keyword,pageNum,pageSize));
    }
    /**
     * 打开文章编辑页，优先加载本人可编辑的草稿。需 {@code ledger:edit} 权限。
     *
     * @param id 台账文章主键
     * @return 当前编辑内容和锁版本
     */
    @GetMapping("/articles/{id}/edit") @RequirePermission("ledger:edit")
    public ApiResponse<?> edit(@PathVariable long id) { return ApiResponse.ok(articles.edit(id)); }
    /**
     * 根据提交的文章内容建立新草稿。需 {@code ledger:edit} 权限。
     *
     * @param request 待暂存的文章内容及引用
     * @return 新增草稿及其主键和版本
     */
    @PostMapping("/articles") @RequirePermission("ledger:edit")
    public ApiResponse<?> create(@RequestBody LedgerRequests.SaveDraft request) { return ApiResponse.ok(articles.save(null,request)); }
    /**
     * 按锁版本保存已有文章草稿。需 {@code ledger:edit} 权限。
     *
     * @param id 台账文章主键
     * @param request 文章内容和读取时的并发版本
     * @return 写入后的工作区信息
     */
    @PutMapping("/articles/{id}/draft") @RequirePermission("ledger:edit")
    public ApiResponse<?> save(@PathVariable long id,@RequestBody LedgerRequests.SaveDraft request) { return ApiResponse.ok(articles.save(id,request)); }
    /**
     * 核对版本、文章内容和关联资源后发布当前草稿。需 {@code ledger:edit} 权限。
     *
     * @param id 台账文章主键
     * @param request 本次确认发布的锁版本
     * @return 新生成的发布修订信息
     */
    @PostMapping("/articles/{id}/publish") @RequirePermission("ledger:edit")
    public ApiResponse<?> publish(@PathVariable long id,@RequestBody LedgerRequests.PublishArticle request) { return ApiResponse.ok(articles.publish(id, request.version(), !Boolean.FALSE.equals(request.setLatest()))); }
    /**
     * 丢弃指定版本的草稿，保留已发布历史。需 {@code ledger:edit} 权限。
     *
     * @param id 台账文章主键
     * @param version 读取当前记录时取得的乐观锁版本
     * @return 丢弃完成的空响应
     */
    @DeleteMapping("/articles/{id}/draft") @RequirePermission("ledger:edit")
    public ApiResponse<?> discard(@PathVariable long id,@RequestParam Long version) { articles.discard(id,version); return ApiResponse.ok(); }
    /**
     * 从选定历史修订恢复文章内容，按当前文章锁版本防止覆盖其他编辑。需 {@code ledger:edit} 权限。
     *
     * @param id 台账文章主键
     * @param revisionId 要恢复的文章修订主键
     * @param request 当前文章锁版本
     * @return 恢复后的草稿信息
     */
    @PostMapping("/articles/{id}/restore/{revisionId}") @RequirePermission("ledger:edit")
    public ApiResponse<?> restore(@PathVariable long id,@PathVariable long revisionId,@RequestBody LedgerRequests.Publish request) { return ApiResponse.ok(articles.restore(id,revisionId,request.version())); }
    /**
     * 打开文章工作区的版本历史。
     *
     * @param id 台账文章主键
     * @return 可见的草稿与历史发布信息
     */
    @GetMapping("/articles/{id}/versions")
    public ApiResponse<?> versions(@PathVariable long id) { return ApiResponse.ok(articles.workspace(id)); }
    /**
     * 按文章查询各版本的事件关联。
     *
     * @param id 台账文章主键
     * @return 版本与所关联事件的记录
     */
    @GetMapping("/articles/{id}/version-events")
    public ApiResponse<?> versionEvents(@PathVariable long id) { return ApiResponse.ok(articles.versionEvents(id)); }
    /**
     * 查看一份已保存的文章修订。
     *
     * @param id 台账文章修订主键
     * @return 该修订的正文及引用信息
     */
    @GetMapping("/revisions/{id}")
    public ApiResponse<?> revision(@PathVariable long id) { return ApiResponse.ok(articles.revision(id)); }
    /**
     * 为文章关联事件提供当前范围的可选项。
     *
     * @param keyword 检索当前列表的文字条件
     * @param scope 资源作用域，GLOBAL 为全局，PROJECT 为项目级
     * @param projectId 所属项目主键
     * @return 符合条件的事件列表
     */
    @GetMapping("/events")
    public ApiResponse<?> events(@RequestParam(required=false) String keyword,@RequestParam(required=false) String scope,@RequestParam(required=false) Long projectId) { return ApiResponse.ok(queries.events(keyword,scope,projectId)); }
    /**
     * 创建台账事件，当前状态应属于提交的状态选项。需 {@code ledger:edit} 权限。
     *
     * @param request 事件编码、名称、作用域、类型及可选状态
     * @return 新建事件及其标识
     */
    @PostMapping("/events") @RequirePermission("ledger:edit")
    public ApiResponse<?> createEvent(@RequestBody LedgerRequests.Event request) { return ApiResponse.ok(queries.saveEvent(null,request)); }
    /**
     * 读取事件详情供查看关联或编辑。
     *
     * @param id 事件主键
     * @return 该事件的属性和状态选项
     */
    @GetMapping("/events/{id}")
    public ApiResponse<?> event(@PathVariable long id) { return ApiResponse.ok(queries.event(id)); }
    /**
     * 校验事件版本、范围与状态选项后保存。需 {@code ledger:edit} 权限。
     *
     * @param id 事件主键
     * @param request 修改内容和读取时的锁版本
     * @return 更新后的事件
     */
    @PutMapping("/events/{id}") @RequirePermission("ledger:edit")
    public ApiResponse<?> saveEvent(@PathVariable long id,@RequestBody LedgerRequests.Event request) { return ApiResponse.ok(queries.saveEvent(id,request)); }
    /**
     * 按版本删除台账事件并检查既有引用。需 {@code ledger:edit} 权限。
     *
     * @param id 事件主键
     * @param version 读取当前记录时取得的乐观锁版本
     * @return 删除成功的空响应
     */
    @DeleteMapping("/events/{id}") @RequirePermission("ledger:edit")
    public ApiResponse<?> deleteEvent(@PathVariable long id,@RequestParam Long version) { queries.deleteEvent(id,version); return ApiResponse.ok(); }
    /**
     * 按归属和处理状态查询素材。
     *
     * @param scope 资源作用域，GLOBAL 为全局，PROJECT 为项目级
     * @param projectId 所属项目主键
     * @param status 要筛选的状态
     * @param keyword 检索当前列表的文字条件
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录数
     * @return 素材记录及分页信息
     */
    @GetMapping("/assets")
    public ApiResponse<?> assets(@RequestParam(required=false) String scope,@RequestParam(required=false) Long projectId,@RequestParam(required=false) String status,@RequestParam(required=false) String keyword,
            @RequestParam(defaultValue="1") int pageNum,@RequestParam(defaultValue="20") int pageSize) { return ApiResponse.ok(assets.list(scope,projectId,status,keyword,pageNum,pageSize)); }
    /**
     * 从本地上传或指定 SFTP 文件创建台账素材。需 {@code ledger:edit} 权限。
     *
     * @param file 上传的素材文件
     * @param sftpPath 使用引擎 SFTP 时指定的文件路径
     * @return 接收后的素材记录及处理状态
     * @throws IOException 读取台账附件失败
     */
    @PostMapping("/assets") @RequirePermission("ledger:edit")
    public ApiResponse<?> upload(@RequestParam(required=false) MultipartFile file, @RequestParam(required=false) String sftpPath) throws IOException {
        return ApiResponse.ok(assets.upload(sftpFiles.input(file, sftpPath)));
    }
    /**
     * 修改素材名称和归属，已有引用时校验范围。需 {@code ledger:edit} 权限。
     *
     * @param id 素材主键
     * @param request 素材名称、范围及锁版本
     * @return 更新后的素材元信息
     */
    @PutMapping("/assets/{id}") @RequirePermission("ledger:edit")
    public ApiResponse<?> asset(@PathVariable long id,@RequestBody LedgerRequests.Asset request) { return ApiResponse.ok(assets.update(id,request)); }
    /**
     * 请求重新处理指定版本的素材。需 {@code ledger:edit} 权限。
     *
     * @param id 素材主键
     * @param request 上次读取的素材版本
     * @return 重新扫描后的任务或素材状态
     */
    @PostMapping("/assets/{id}/scan") @RequirePermission("ledger:edit")
    public ApiResponse<?> scan(@PathVariable long id,@RequestBody LedgerRequests.Publish request) { return ApiResponse.ok(assets.retry(id,request.version())); }
    /**
     * 删除指定的素材集合。需 {@code ledger:edit} 权限。
     *
     * @param ids 需要删除的素材主键列表
     * @return 处理成功的空响应
     */
    @DeleteMapping("/assets") @RequirePermission("ledger:edit")
    public ApiResponse<?> deleteAssets(@RequestBody List<Long> ids) { assets.delete(ids); return ApiResponse.ok(); }
    /**
     * 删除或调整素材范围前查看引用文章。
     *
     * @param id 素材主键
     * @return 仍使用本素材的台账引用列表
     */
    @GetMapping("/assets/{id}/references")
    public ApiResponse<?> references(@PathVariable long id) { return ApiResponse.ok(queries.assetReferences(id)); }
    /**
     * 按授权读取素材并设置禁止缓存与类型嗅探，使用 PNG 文件名返回。
     *
     * @param id 素材主键
     * @param download true 使用附件方式，否则内联展示
     * @return 浏览器内联展示或下载的 PNG 响应
     */
    @GetMapping("/assets/{id}/content")
    public ResponseEntity<byte[]> content(@PathVariable long id,@RequestParam(defaultValue="false") boolean download) {
        var metadata=assets.get(id); byte[] bytes=assets.content(id);
        String name=String.valueOf(metadata.get("name")).replaceFirst("\\.[^.]+$","")+".png";
        String disposition=(download?ContentDisposition.attachment():ContentDisposition.inline()).filename(name,StandardCharsets.UTF_8).build().toString();
        return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG).cacheControl(CacheControl.noStore()).header(HttpHeaders.CONTENT_DISPOSITION,disposition)
                .header("X-Content-Type-Options","nosniff").header("Content-Security-Policy","default-src 'none'; sandbox").body(bytes);
    }
}
