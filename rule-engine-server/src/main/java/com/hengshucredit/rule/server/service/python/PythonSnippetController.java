package com.hengshucredit.rule.server.service.python;

import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.server.common.RuleGovernanceException;
import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.security.RequirePermission;
import com.hengshucredit.rule.server.service.RuleModelService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.SimpleJdbcInsert;
import org.springframework.web.bind.annotation.*;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 管理 Python 编辑器的个人与项目代码片段。读写按账户和项目授权，更新或删除还需核对原修订号。 */
@RestController
@RequestMapping("/api/rule/python-snippets")
@RequirePermission("model:python-code")
public class PythonSnippetController {
    private final JdbcTemplate db;
    private final ConsoleProjectAccess access;
    private final RuleModelService models;
    private final SimpleJdbcInsert create;
    /**
     * 初始化仅允许写入片段字段并返回自增主键的数据库操作。
     *
     * @param db 片段表读写模板
     * @param access 账户与项目授权检查器
     * @param models 模型配置和版本服务
     */
    public PythonSnippetController(JdbcTemplate db, ConsoleProjectAccess access, RuleModelService models) {
        this.db = db;
        this.access = access;
        this.models = models;
        create = new SimpleJdbcInsert(db).withTableName("rule_python_snippet").usingGeneratedKeyColumns("id")
                .usingColumns("scope_type", "project_id", "owner_account_id", "name", "trigger_word", "body");
    }
    /**
     * 返回编辑器可使用的片段内容及下次保存需要的修订号。
     *
     * @param id 代码片段主键
     * @param scope 个人或项目共享范围
     * @param projectId 共享项目主键，个人片段为空
     * @param name 片段显示名称
     * @param trigger 编辑器补全触发词
     * @param body 插入编辑器的代码正文
     * @param revision 用于并发检查的修订号
     */
    public record Snippet(long id, String scope, Long projectId, String name, String trigger, String body, int revision) {}
    /**
     * 描述创建或修改请求，修改时以数据库中的范围和归属为准。
     *
     * @param scope 个人或项目共享范围
     * @param projectId 共享项目主键，个人片段为空
     * @param name 片段显示名称
     * @param trigger 编辑器补全触发词
     * @param body 插入编辑器的代码正文
     * @param revision 用于并发检查的修订号
     */
    public record Edit(String scope, Long projectId, String name, String trigger, String body, Integer revision) {}
    /**
     * 管理操作前检查 Python 代码管理能力并取得当前账户。
     *
     * @return 用于隔离个人片段的账户主键
     */
    private long account() {
        models.requirePythonManagement();
        return access.current().userId();
    }
    /**
     * 查询或编辑项目片段前校验项目身份和模型查看权限。
     *
     * @param id 可选项目主键
     * @return 通过检查的项目主键，未指定时为空
     */
    private Long project(Long id) {
        if (id != null) {
            if (id <= 0) throw new IllegalArgumentException("请选择所属项目");
            access.requireProject(id);
            access.requirePermission("model:view", id);
        }
        return id;
    }
    /**
     * 合并本账户的个人片段与所选项目的共享片段。
     *
     * @param projectId 共享项目主键，个人片段为空
     * @return 按名称和主键排序的可用片段
     */
    @GetMapping
    public ApiResponse<List<Snippet>> list(@RequestParam(required = false) Long projectId) {
        long user = account();
        project(projectId);
        var items = db.query("SELECT id,scope_type,project_id,name,trigger_word,body,revision FROM rule_python_snippet "
                + "WHERE (scope_type='PERSONAL' AND owner_account_id=?) OR (scope_type='PROJECT' AND project_id=?) ORDER BY name,id",
                (rs,i) -> new Snippet(rs.getLong(1), rs.getString(2), rs.getLong(3) == 0 ? null : rs.getLong(3),
                        rs.getString(4), rs.getString(5), rs.getString(6), rs.getInt(7)), user, projectId == null ? -1L : projectId);
        return ApiResponse.ok(items);
    }
    /**
     * 校验片段范围与编辑权限，以当前账户为所有者创建片段。
     *
     * @param edit 待保存的片段内容
     * @return 带新主键和初始修订号的片段
     */
    @PostMapping
    public ApiResponse<Snippet> add(@RequestBody Edit edit) {
        long owner = account();
        validate(edit);
        if (edit.scope() == null || !Set.of("PERSONAL", "PROJECT").contains(edit.scope())) throw new IllegalArgumentException("片段范围无效");
        Long projectId = "PROJECT".equals(edit.scope()) ? project(edit.projectId()) : null;
        if ("PROJECT".equals(edit.scope()) && projectId == null) throw new IllegalArgumentException("项目片段需要明确项目");
        access.requirePermission("model:edit", projectId);
        long id = create.executeAndReturnKey(Map.of("scope_type",edit.scope(),"project_id",projectId == null ? 0L : projectId,
                "owner_account_id",owner,"name",edit.name(),"trigger_word",edit.trigger(),"body",edit.body())).longValue();
        return ApiResponse.ok(new Snippet(id,edit.scope(),projectId,edit.name(),edit.trigger(),edit.body(),1));
    }
    /**
     * 保存前检查名称、触发词和正文是否非空且未超过长度上限。
     *
     * @param edit 待保存的片段内容
     */
    private void validate(Edit edit) {
        if (edit.name() == null || edit.name().isBlank() || edit.name().length() > 100
                || edit.trigger() == null || edit.trigger().isBlank() || edit.trigger().length() > 80
                || edit.body() == null || edit.body().isBlank() || edit.body().length() > 16000)
            throw new IllegalArgumentException("请检查片段名称、触发词和正文长度");
    }
    /**
     * 记录片段实际归属，避免使用请求中的范围判定修改权限。
     *
     * @param scope 个人或项目共享范围
     * @param account 创建片段的账户主键
     * @param project 项目主键，零表示个人片段
     */
    private record Owner(String scope, long account, long project) {}
    /**
     * 写入前核验个人片段所有者或项目编辑权限。
     *
     * @param id 代码片段主键
     * @return 数据库记录的片段归属
     */
    private Owner requireEdit(long id) {
        long user = account();
        var rows = db.query("SELECT scope_type,owner_account_id,project_id FROM rule_python_snippet WHERE id=?",
                (rs,i) -> new Owner(rs.getString(1),rs.getLong(2),rs.getLong(3)), id);
        if (rows.isEmpty()) throw new IllegalArgumentException("未找到代码片段");
        Owner row = rows.get(0);
        if ("PERSONAL".equals(row.scope()) && row.account() != user) throw new ConsoleAccessDeniedException("无法修改其他账户的个人片段");
        access.requirePermission("model:edit", row.project() == 0 ? null : project(row.project()));
        return row;
    }
    /**
     * 按主键和原修订号更新内容，保留片段范围与所有者。
     *
     * @param id 代码片段主键
     * @param edit 待保存的片段内容
     * @return 修订号递增后的片段
     */
    @PatchMapping("/{id}")
    public ApiResponse<Snippet> update(@PathVariable long id, @RequestBody Edit edit) {
        Owner row = requireEdit(id);
        validate(edit);
        changed(db.update("UPDATE rule_python_snippet SET name=?,trigger_word=?,body=?,revision=revision+1 WHERE id=? AND revision=?",
                edit.name(),edit.trigger(),edit.body(),id,edit.revision()));
        return ApiResponse.ok(new Snippet(id,row.scope(),row.project() == 0 ? null : row.project(),
                edit.name(), edit.trigger(), edit.body(), edit.revision()+1));
    }
    /**
     * 对有编辑权限的片段按修订号执行删除。
     *
     * @param id 代码片段主键
     * @param revision 用于并发检查的修订号
     * @return 删除成功的空响应
     */
    @DeleteMapping("/{id}")
    public ApiResponse<Void> remove(@PathVariable long id, @RequestParam int revision) {
        requireEdit(id);
        changed(db.update("DELETE FROM rule_python_snippet WHERE id=? AND revision=?", id, revision));
        return ApiResponse.ok(null);
    }
    /**
     * 检查更新或删除是否恰好命中一条记录，未命中时报告并发修改冲突。
     *
     * @param rows 数据库实际影响的行数
     */
    private void changed(int rows) {
        if (rows != 1) throw new RuleGovernanceException(409, "SNIPPET_CHANGED", "片段已被修改，请刷新后重试", List.of());
    }
}
