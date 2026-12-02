package com.hengshucredit.rule.server.controller.mgmt;

import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.model.dto.ProjectAuthDTO;
import com.hengshucredit.rule.model.dto.ProjectAuthSaveRequest;
import com.hengshucredit.rule.server.auth.ProjectAccessPolicy;
import com.hengshucredit.rule.server.auth.ProjectAuthContext;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.security.RequirePermission;
import com.hengshucredit.rule.server.service.ProjectAuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/rule/institution-auth")
public class InstitutionAuthController {
    private final ProjectAuthService auth;
    private final ConsoleProjectAccess access;

    public InstitutionAuthController(ProjectAuthService auth, ConsoleProjectAccess access) {
        this.auth = auth;
        this.access = access;
    }

    @GetMapping
    @RequirePermission("institution-auth:view")
    public ApiResponse<List<ProjectAuthDTO>> list() {
        return ApiResponse.ok(auth.listInstitutionAuths());
    }

    @PostMapping
    @RequirePermission("institution-auth:create")
    public ApiResponse<ProjectAuthDTO> create(@RequestBody ProjectAuthSaveRequest body, HttpServletRequest request) {
        access.requireGlobalEditable();
        if (body.getManagementProjectId() != null) access.requireProject(body.getManagementProjectId());
        return audited(auth.createInstitutionAuth(body), request);
    }

    @PutMapping("/{id:\\d+}")
    @RequirePermission("institution-auth:edit")
    public ApiResponse<ProjectAuthDTO> update(@PathVariable Long id, @RequestBody ProjectAuthSaveRequest body,
                                               HttpServletRequest request) {
        access.requireGlobalEditable();
        return audited(auth.updateAuth(null, id, body), request);
    }

    @PutMapping("/{id:\\d+}/status")
    @RequirePermission("institution-auth:status")
    public ApiResponse<ProjectAuthDTO> status(@PathVariable Long id, @RequestParam Integer status, HttpServletRequest request) {
        access.requireGlobalEditable();
        return audited(auth.setAuthStatus(null, id, status), request);
    }

    @GetMapping("/{id:\\d+}/full")
    @RequirePermission("institution-auth:reveal")
    public ApiResponse<ProjectAuthDTO> full(@PathVariable Long id, HttpServletRequest request, HttpServletResponse response) {
        access.requireGlobalEditable();
        response.setHeader("Cache-Control", "no-store");
        return audited(auth.getFullAuth(null, id), request);
    }

    @PostMapping("/{id:\\d+}/regenerate")
    @RequirePermission("institution-auth:rotate")
    public ApiResponse<ProjectAuthDTO> regenerate(@PathVariable Long id, HttpServletRequest request, HttpServletResponse response) {
        access.requireGlobalEditable();
        response.setHeader("Cache-Control", "no-store");
        return audited(auth.regenerateAuthSecret(null, id), request);
    }

    @DeleteMapping("/{id:\\d+}")
    @RequirePermission("institution-auth:delete")
    public ApiResponse<Void> delete(@PathVariable Long id, HttpServletRequest request) {
        access.requireGlobalEditable();
        auth.deleteAuth(null, id, request);
        return ApiResponse.ok();
    }

    private ApiResponse<ProjectAuthDTO> audited(ProjectAuthDTO dto, HttpServletRequest request) {
        ProjectAuthContext subject = ProjectAuthContext.institution(dto.getInstitutionId(), dto.getId(),
                dto.getAuthCode(), dto.getAuthType(), new ProjectAccessPolicy(), false);
        auth.recordAccess(request, subject.withToken(null, null, "MANAGEMENT"), true, null);
        return ApiResponse.ok(dto);
    }
}
