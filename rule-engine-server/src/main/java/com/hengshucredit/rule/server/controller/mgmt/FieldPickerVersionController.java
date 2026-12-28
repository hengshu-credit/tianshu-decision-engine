package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.model.ApiResponse;

import com.hengshucredit.rule.server.security.RequirePermission;
import com.hengshucredit.rule.server.service.ResourceVersionService;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** 字段选择器只列出业务版本。精确读取仍兼容历史配置中保存的版本来源及快照主键。 */
@RestController
@RequestMapping("/api/rule")
public class FieldPickerVersionController {
    @Resource private ResourceVersionService versions;

    /**
     * 读取变量及常量的可选版本。
     *
     * @param id 变量或常量主键
     * @return 可用于固定引用的版本目录
     */
    @GetMapping("/variable/picker-versions/{id}") @RequirePermission(value="variable:view",anyOf={"builtin-variable:view","constant:view","builtin-constant:view"})
    public ApiResponse<List<Map<String, Object>>> variables(@PathVariable Long id) { return ApiResponse.ok(versions.catalog("VARIABLE", id)); }
    /**
     * 列出指定数据对象的可用业务版本。
     *
     * @param id 数据对象主键
     * @return 对象版本选项
     */
    @GetMapping("/dataobject/picker-versions/{id}") @RequirePermission(value="object:view",anyOf="builtin-object:view")
    public ApiResponse<List<Map<String, Object>>> objects(@PathVariable Long id) { return ApiResponse.ok(versions.catalog("DATA_OBJECT", id)); }
    /**
     * 为模型及其输出选择业务版本。需 {@code model:view} 权限。
     *
     * @param id 模型主键
     * @return 模型的可选版本
     */
    @GetMapping("/model/picker-versions/{id}") @RequirePermission("model:view")
    public ApiResponse<List<Map<String, Object>>> models(@PathVariable Long id) { return ApiResponse.ok(versions.catalog("MODEL", id)); }
    /**
     * 查询函数调用可选择的业务版本。
     *
     * @param id 函数主键
     * @return 函数版本目录
     */
    @GetMapping("/function/picker-versions/{id}") @RequirePermission(value="function:view",anyOf="builtin-function:view")
    public ApiResponse<List<Map<String, Object>>> functions(@PathVariable Long id) { return ApiResponse.ok(versions.catalog("FUNCTION", id)); }
    /**
     * 查询可供来源绑定的外数接口版本。需 {@code datasource:view} 权限。
     *
     * @param id 外数接口配置主键
     * @return 接口版本目录
     */
    @GetMapping("/datasource/picker-versions/{id}") @RequirePermission("datasource:view")
    public ApiResponse<List<Map<String, Object>>> apis(@PathVariable Long id) { return ApiResponse.ok(versions.catalog("EXTERNAL_API", id)); }

    /**
     * 核对变量或常量引用类型后读取冻结定义。
     *
     * @param versionId 从版本目录选中的快照主键
     * @param refId 被选中的变量或常量主键
     * @param refType 仅接受 VARIABLE 或 CONSTANT
     * @param versionSource 版本目录返回的快照来源，决定按哪类版本记录读取
     * @return 指定版本中的字段元信息
     */
    @GetMapping("/variable/picker-version/{versionId}") @RequirePermission(value="variable:view",anyOf={"builtin-variable:view","constant:view","builtin-constant:view"})
    public ApiResponse<Map<String, Object>> variable(@PathVariable Long versionId, @RequestParam Long refId, @RequestParam String refType, @RequestParam(required = false) String versionSource) {
        if (!Set.of("VARIABLE", "CONSTANT").contains(refType)) throw new IllegalArgumentException("字段类型不匹配");
        return ApiResponse.ok(versions.field(refType, refId, versionId, versionSource));
    }
    /**
     * 按模型与版本主键读取该版本的字段集合。需 {@code model:view} 权限。
     *
     * @param versionId 从版本目录选中的快照主键
     * @param ownerId 字段所属模型主键
     * @param versionSource 版本目录返回的快照来源，决定按哪类版本记录读取
     * @return 版本对应的模型字段目录
     */
    @GetMapping("/model/picker-version-fields/{versionId}") @RequirePermission("model:view")
    public ApiResponse<Map<String, Object>> modelFields(@PathVariable Long versionId, @RequestParam Long ownerId, @RequestParam(required = false) String versionSource) { return ApiResponse.ok(versions.fields("MODEL", ownerId, versionId, versionSource)); }
    /**
     * 展开所选对象版本下的字段结构。
     *
     * @param versionId 从版本目录选中的快照主键
     * @param ownerId 所属数据对象主键
     * @param versionSource 版本目录返回的快照来源，决定按哪类版本记录读取
     * @return 冻结对象字段与嵌套信息
     */
    @GetMapping("/dataobject/picker-version-fields/{versionId}") @RequirePermission(value="object:view",anyOf="builtin-object:view")
    public ApiResponse<Map<String, Object>> objectFields(@PathVariable Long versionId, @RequestParam Long ownerId, @RequestParam(required = false) String versionSource) { return ApiResponse.ok(versions.fields("DATA_OBJECT", ownerId, versionId, versionSource)); }
    /**
     * 解析指定版本中的数据对象引用。
     *
     * @param versionId 从版本目录选中的快照主键
     * @param refId 对象或对象字段主键，两个主键空间可能重号
     * @param refType DATA_OBJECT_ROOT 为整对象，旧调用省略时仍按 DATA_OBJECT 子字段解析
     * @param versionSource 版本目录返回的快照来源，决定按哪类版本记录读取
     * @return 所选对象字段的版本定义
     */
    @GetMapping("/dataobject/picker-version/{versionId}") @RequirePermission(value="object:view",anyOf="builtin-object:view")
    public ApiResponse<Map<String, Object>> object(@PathVariable Long versionId, @RequestParam Long refId,
            @RequestParam(defaultValue = "DATA_OBJECT") String refType, @RequestParam(required = false) String versionSource) {
        if (!Set.of("DATA_OBJECT", "DATA_OBJECT_ROOT").contains(refType)) throw new IllegalArgumentException("字段类型不匹配");
        return ApiResponse.ok(versions.field(refType, refId, versionId, versionSource));
    }
    /**
     * 区分模型整体和单个模型输出，拒绝其他资源类型。需 {@code model:view} 权限。
     *
     * @param versionId 从版本目录选中的快照主键
     * @param refId 按引用类型解释的模型或输出字段主键
     * @param refType MODEL 或 MODEL_OUTPUT
     * @param versionSource 版本目录返回的快照来源，决定按哪类版本记录读取
     * @return 所选版本中匹配的模型引用定义
     */
    @GetMapping("/model/picker-version/{versionId}") @RequirePermission("model:view")
    public ApiResponse<Map<String, Object>> model(@PathVariable Long versionId, @RequestParam Long refId, @RequestParam String refType, @RequestParam(required = false) String versionSource) {
        if (!Set.of("MODEL", "MODEL_OUTPUT").contains(refType)) throw new IllegalArgumentException("字段类型不匹配");
        return ApiResponse.ok(versions.field(refType, refId, versionId, versionSource));
    }
    /**
     * 读取已选函数版本的调用元信息。
     *
     * @param versionId 从版本目录选中的快照主键
     * @param refId 目标函数主键
     * @param versionSource 版本目录返回的快照来源，决定按哪类版本记录读取
     * @return 对应函数的版本化引用信息
     */
    @GetMapping("/function/picker-version/{versionId}") @RequirePermission(value="function:view",anyOf="builtin-function:view")
    public ApiResponse<Map<String, Object>> function(@PathVariable Long versionId, @RequestParam Long refId, @RequestParam(required = false) String versionSource) { return ApiResponse.ok(versions.field("FUNCTION", refId, versionId, versionSource)); }
    /**
     * 读取已选外数接口版本的来源信息。需 {@code datasource:view} 权限。
     *
     * @param versionId 从版本目录选中的快照主键
     * @param refId 目标外数接口主键
     * @param versionSource 版本目录返回的快照来源，决定按哪类版本记录读取
     * @return 对应接口的版本化引用信息
     */
    @GetMapping("/datasource/picker-version/{versionId}") @RequirePermission("datasource:view")
    public ApiResponse<Map<String, Object>> api(@PathVariable Long versionId, @RequestParam Long refId, @RequestParam(required = false) String versionSource) { return ApiResponse.ok(versions.field("EXTERNAL_API", refId, versionId, versionSource)); }
}
