package com.hengshucredit.rule.server.testdata;

import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.model.dto.RuleTestSchemaRequest;
import com.hengshucredit.rule.server.security.RequirePermission;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import java.util.List;
import java.util.Map;

/** 为测试数据页面提供生成规则维护、字段绑定、样例读取和固定用例编辑接口，沿用各业务资源的权限。 */
@RestController
@RequestMapping("/api/rule/test-data")
@RequiredArgsConstructor
public class TestDataController {
    private final TestDataCatalog catalog;
    private final SavedTestDirectory directory;
    private final TestInputDefaults defaults;
    private final MockFieldBindings bindings;
    private final TestMockService generator;

    /**
     * 打开规则目录时汇集当前用户可用的生成方法。
     *
     * @return 可见的内置和自定义规则
     */
    @GetMapping("/rules")
    @RequirePermission(value="mock:view",anyOf="builtin-mock:view")
    public ApiResponse<List<MockRule>> rules() { return ApiResponse.ok(catalog.rules()); }

    /**
     * 查看一个生成方法已关联的资源字段。
     *
     * @param id 生成规则主键
     * @return 可见的字段类型、主键和编码
     */
    @GetMapping("/rules/{id}/fields")
    @RequirePermission(value="mock:view",anyOf="builtin-mock:view")
    public ApiResponse<List<Map<String,Object>>> fields(@PathVariable long id) { return ApiResponse.ok(bindings.list(id)); }

    /**
     * 将指定方法关联到类型相容的输入字段。
     *
     * @param id 生成规则主键
     * @param type 目标字段类别
     * @param ref 变量或对象字段的稳定主键
     * @return 绑定成功的空响应
     */
    @PutMapping("/rules/{id}/fields/{type}/{ref}")
    @RequirePermission(value="mock:edit",anyOf="builtin-mock:edit")
    public ApiResponse<Void> bind(@PathVariable long id,@PathVariable MockFieldBindings.Target type,@PathVariable long ref) {
        bindings.bind(id,type,ref,false); return ApiResponse.ok();
    }
    /**
     * 解除指定字段对该方法的绑定，保留生成规则。
     *
     * @param id 生成规则主键
     * @param type 目标字段类别
     * @param ref 变量或对象字段的稳定主键
     * @return 解除成功的空响应
     */
    @DeleteMapping("/rules/{id}/fields/{type}/{ref}")
    @RequirePermission(value="mock:edit",anyOf="builtin-mock:edit")
    public ApiResponse<Void> unbind(@PathVariable long id,@PathVariable MockFieldBindings.Target type,@PathVariable long ref) {
        bindings.bind(id,type,ref,true); return ApiResponse.ok();
    }
    /**
     * 校验待编辑的生成规则并试生成一次，供保存前预览。
     *
     * @param rule 待校验或保存的生成规则
     * @return 包含序列化示例的 valueJson 字段
     */
    @PostMapping("/rules/preview")
    @RequirePermission(value="mock:view",anyOf="builtin-mock:view")
    public ApiResponse<Map<String,String>> preview(@RequestBody MockRule rule) {
        rule.validate(); return ApiResponse.ok(Map.of("valueJson",rule.sample().toString()));
    }

    /**
     * 按提交的配置创建自定义生成规则。
     *
     * @param rule 待校验或保存的生成规则
     * @return 新建生成规则的实际主键
     */
    @PostMapping("/rules")
    @RequirePermission("mock:create")
    public ApiResponse<Map<String,String>> createRule(@RequestBody MockRule rule) {
        return ApiResponse.ok(Map.of("id",Long.toString(catalog.saveRule(null,rule))));
    }
    /**
     * 更新指定生成规则的配置和匹配名称。
     *
     * @param id 生成规则主键
     * @param rule 待校验或保存的生成规则
     * @return 保存成功的空响应
     */
    @PutMapping("/rules/{id}")
    @RequirePermission(value="mock:edit",anyOf="builtin-mock:edit")
    public ApiResponse<Void> updateRule(@PathVariable long id,@RequestBody MockRule rule) {
        catalog.saveRule(id,rule); return ApiResponse.ok();
    }
    /**
     * 删除不再使用且未绑定字段的自定义生成规则。
     *
     * @param id 生成规则主键
     * @return 删除成功的空响应
     */
    @DeleteMapping("/rules/{id}")
    @RequirePermission("mock:delete")
    public ApiResponse<Void> deleteRule(@PathVariable long id) {
        catalog.removeRule(id); return ApiResponse.ok();
    }
    /**
     * 按规则当前选择的执行来源构建测试输入。
     *
     * @param id 目标规则定义主键
     * @param request 执行来源与项目选择
     * @return 生成的参数及其对应的执行身份
     */
    @PostMapping("/generate/{id}")
    @RequirePermission("rule:view")
    public ApiResponse<TestMockService.Sample> generate(@PathVariable long id,@RequestBody RuleTestSchemaRequest request) {
        return ApiResponse.ok(generator.generate(id,request));
    }
    /**
     * 选中目录项后取回原模块保存的样例参数。
     *
     * @param type 测试目录中的资源类型
     * @param owner 测试用例所属资源主键
     * @param source 样例来源类型
     * @param id 来源内的样例标识
     * @return 包含 paramsJson 的响应
     */
    @GetMapping("/samples/{type}/{owner}")
    @RequirePermission(value="rule:view",anyOf={"variable:view","builtin-variable:view","model:view","datasource:view","function:view","builtin-function:view"})
    public ApiResponse<Map<String,String>> sample(@PathVariable TestResource type,@PathVariable long owner,
            @RequestParam String source,@RequestParam String id) {
        return ApiResponse.ok(Map.of("paramsJson",directory.sample(type,source,owner,id)));
    }
    /**
     * 保存规则或变量下次测试使用的默认输入。
     *
     * @param type 测试目录中的资源类型
     * @param owner 测试用例所属资源主键
     * @param body 包含paramsJson的请求内容
     * @return 保存成功的空响应
     */
    @PutMapping("/defaults/{type}/{owner}")
    @RequirePermission(value="rule:edit",anyOf={"variable:edit","builtin-variable:edit","function:edit","builtin-function:edit","model:edit","datasource:edit"})
    public ApiResponse<Void> saveDefault(@PathVariable TestResource type,@PathVariable long owner,@RequestBody Map<String,String> body) {
        defaults.save(type,owner,body.get("paramsJson")); return ApiResponse.ok();
    }

    /**
     * 为字段示例选择器查找可访问的固定用例。
     *
     * @param projectId 所属项目主键，全局资源为空
     * @param keyword 资源或用例检索词
     * @param page 从1开始的页码
     * @return 跨模块用例候选及总数
     */
    @GetMapping("/example-cases")
    @RequirePermission(value="variable:view",anyOf={"builtin-variable:view","object:view","builtin-object:view","constant:view","builtin-constant:view"})
    public ApiResponse<Map<String,Object>> exampleCases(@RequestParam(defaultValue="0") Long projectId,
            @RequestParam(defaultValue="") String keyword,@RequestParam(defaultValue="1") int page) {
        return ApiResponse.ok(catalog.exampleCases(projectId,keyword,page));
    }

    /**
     * 读取候选用例输入供用户进一步选择绑定字段。
     *
     * @param type 测试目录中的资源类型
     * @param id 固定测试用例主键
     * @param projectId 所属项目主键，全局资源为空
     * @return 选定用例的原始参数与名称
     */
    @GetMapping("/example-cases/{type}/{id}")
    @RequirePermission(value="variable:view",anyOf={"builtin-variable:view","object:view","builtin-object:view","constant:view","builtin-constant:view"})
    public ApiResponse<Map<String,Object>> exampleCase(@PathVariable TestResource type,@PathVariable long id,
            @RequestParam(defaultValue="0") Long projectId) {
        return ApiResponse.ok(catalog.exampleCase(type,id,projectId));
    }

    /**
     * 在各模块保存的原始记录中按范围和关键字搜索。
     *
     * @param type 可选资源类型
     * @param keyword 资源或用例检索词
     * @param page 从1开始的页码
     * @param scope 全局或项目范围
     * @param projectId 所属项目主键，全局资源为空
     * @param pageSize 每页记录数，最多500项
     * @return 可见样例的当前页与总数
     */
    @GetMapping("/cases")
    @RequirePermission(value="rule:view",anyOf={"variable:view","builtin-variable:view","model:view","datasource:view","function:view","builtin-function:view"})
    public ApiResponse<Map<String,Object>> cases(@RequestParam(required=false) TestResource type,
            @RequestParam(defaultValue="") String keyword,@RequestParam(defaultValue="1") int page,
            @RequestParam(required=false) String scope,@RequestParam(required=false) Long projectId,
            @RequestParam(defaultValue="20") int pageSize) {
        return ApiResponse.ok(directory.list(type,keyword,page,pageSize,scope,projectId));
    }
    /**
     * 在指定资源类别内查询资源或固定测试用例。
     *
     * @param type 测试目录中的资源类型
     * @param cases 是否按独立用例分页
     * @param keyword 资源或用例检索词
     * @param page 从1开始的页码
     * @param scope 可选的全局或项目范围
     * @param projectId 可选的所属项目主键
     * @return 当前页记录及总数
     */
    @GetMapping("/{type}/catalog")
    @RequirePermission(value="rule:view",anyOf={"variable:view","builtin-variable:view","model:view","datasource:view","function:view","builtin-function:view"})
    public ApiResponse<Map<String,Object>> page(@PathVariable TestResource type,@RequestParam(defaultValue="true") boolean cases,
            @RequestParam(defaultValue="") String keyword,@RequestParam(defaultValue="1") int page,
            @RequestParam(required=false) String scope,@RequestParam(required=false) Long projectId) {
        return ApiResponse.ok(catalog.page(type,cases,keyword,page,scope,projectId));
    }
    /**
     * 打开所属资源下的固定测试用例。
     *
     * @param type 测试目录中的资源类型
     * @param owner 测试用例所属资源主键
     * @param id 固定测试用例主键
     * @return 用例配置及预期断言
     */
    @GetMapping("/{type}/{owner}/cases/{id}")
    @RequirePermission(value="variable:view",anyOf={"builtin-variable:view","model:view","datasource:view"})
    public ApiResponse<TestDataCatalog.ResourceCase> detail(@PathVariable TestResource type,@PathVariable long owner,@PathVariable long id) {
        return ApiResponse.ok(catalog.detail(type,owner,id));
    }
    /**
     * 为变量、模型或接口新增固定测试用例。
     *
     * @param type 测试目录中的资源类型
     * @param owner 测试用例所属资源主键
     * @param row 用例名称编码输入及预期断言
     * @return 新建用例的主键，以字符串保留精度
     */
    @PostMapping("/{type}/{owner}/cases")
    @RequirePermission(value="variable:edit",anyOf={"builtin-variable:edit","model:edit","datasource:edit"})
    public ApiResponse<Map<String,String>> create(@PathVariable TestResource type,@PathVariable long owner,@RequestBody TestDataCatalog.ResourceCase row) {
        return ApiResponse.ok(Map.of("id",Long.toString(catalog.saveCase(type,owner,null,row))));
    }
    /**
     * 按所属资源覆盖现有用例的输入与断言。
     *
     * @param type 测试目录中的资源类型
     * @param owner 测试用例所属资源主键
     * @param id 固定测试用例主键
     * @param row 用例名称编码输入及预期断言
     * @return 更新成功的空响应
     */
    @PutMapping("/{type}/{owner}/cases/{id}")
    @RequirePermission(value="variable:edit",anyOf={"builtin-variable:edit","model:edit","datasource:edit"})
    public ApiResponse<Void> update(@PathVariable TestResource type,@PathVariable long owner,@PathVariable long id,@RequestBody TestDataCatalog.ResourceCase row) {
        catalog.saveCase(type,owner,id,row); return ApiResponse.ok();
    }
    /**
     * 携带原输入做并发核验，仅修改用例输入参数。
     *
     * @param type 测试目录中的资源类型
     * @param owner 测试用例所属资源主键
     * @param id 固定测试用例主键
     * @param input 含新旧参数JSON的请求
     * @return 保存成功的空响应
     */
    @PutMapping("/{type}/{owner}/cases/{id}/input")
    @RequirePermission(value="variable:edit",anyOf={"builtin-variable:edit","model:edit","datasource:edit"})
    public ApiResponse<Void> updateCaseInput(@PathVariable TestResource type,@PathVariable long owner,@PathVariable long id,
            @RequestBody Map<String,String> input) {
        catalog.saveCaseInput(type,owner,id,input.get("paramsJson"),input.get("originalJson")); return ApiResponse.ok();
    }

    /**
     * 删除目标资源下指定的固定用例。
     *
     * @param type 测试目录中的资源类型
     * @param owner 测试用例所属资源主键
     * @param id 固定测试用例主键
     * @param versionToken 编辑时取得的内容版本，旧客户端可不传
     * @return 删除成功的空响应
     */
    @DeleteMapping("/{type}/{owner}/cases/{id}")
    @RequirePermission(value="variable:edit",anyOf={"builtin-variable:edit","model:edit","datasource:edit"})
    public ApiResponse<Void> remove(@PathVariable TestResource type,@PathVariable long owner,@PathVariable long id,
            @RequestParam(required=false) String versionToken) {
        catalog.removeCase(type,owner,id,versionToken); return ApiResponse.ok();
    }
}
