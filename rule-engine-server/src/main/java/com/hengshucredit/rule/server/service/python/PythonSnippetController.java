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

@RestController
@RequestMapping("/api/rule/python-snippets")
@RequirePermission("model:python-code")
public class PythonSnippetController {
    private final JdbcTemplate db;
    private final ConsoleProjectAccess access;
    private final RuleModelService models;
    private final SimpleJdbcInsert create;
    public PythonSnippetController(JdbcTemplate db, ConsoleProjectAccess access, RuleModelService models) {
        this.db = db;
        this.access = access;
        this.models = models;
        create = new SimpleJdbcInsert(db).withTableName("rule_python_snippet").usingGeneratedKeyColumns("id")
                .usingColumns("scope_type", "project_id", "owner_account_id", "name", "trigger_word", "body");
    }
    public record Snippet(long id, String scope, Long projectId, String name, String trigger, String body, int revision) {}
    public record Edit(String scope, Long projectId, String name, String trigger, String body, Integer revision) {}
    private long account() {
        models.requirePythonManagement();
        return access.current().userId();
    }
    private Long project(Long id) {
        if (id != null) {
            if (id <= 0) throw new IllegalArgumentException("请选择所属项目");
            access.requireProject(id);
            access.requirePermission("model:view", id);
        }
        return id;
    }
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
    private void validate(Edit edit) {
        if (edit.name() == null || edit.name().isBlank() || edit.name().length() > 100
                || edit.trigger() == null || edit.trigger().isBlank() || edit.trigger().length() > 80
                || edit.body() == null || edit.body().isBlank() || edit.body().length() > 16000)
            throw new IllegalArgumentException("请检查片段名称、触发词和正文长度");
    }
    private record Owner(String scope, long account, long project) {}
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
    @PatchMapping("/{id}")
    public ApiResponse<Snippet> update(@PathVariable long id, @RequestBody Edit edit) {
        Owner row = requireEdit(id);
        validate(edit);
        changed(db.update("UPDATE rule_python_snippet SET name=?,trigger_word=?,body=?,revision=revision+1 WHERE id=? AND revision=?",
                edit.name(),edit.trigger(),edit.body(),id,edit.revision()));
        return ApiResponse.ok(new Snippet(id,row.scope(),row.project() == 0 ? null : row.project(),
                edit.name(), edit.trigger(), edit.body(), edit.revision()+1));
    }
    @DeleteMapping("/{id}")
    public ApiResponse<Void> remove(@PathVariable long id, @RequestParam int revision) {
        requireEdit(id);
        changed(db.update("DELETE FROM rule_python_snippet WHERE id=? AND revision=?", id, revision));
        return ApiResponse.ok(null);
    }
    private void changed(int rows) {
        if (rows != 1) throw new RuleGovernanceException(409, "SNIPPET_CHANGED", "片段已被修改，请刷新后重试", List.of());
    }
}
