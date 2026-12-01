package com.hengshucredit.rule.server.security;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public final class ConsolePermissionCodes {

    private static final List<PermissionDefinition> CATALOG = buildCatalog();

    private ConsolePermissionCodes() {
    }

    public static List<PermissionDefinition> catalog() {
        return CATALOG;
    }

    public static Set<String> allCodes() {
        LinkedHashSet<String> codes = new LinkedHashSet<>();
        for (PermissionDefinition definition : CATALOG) {
            codes.add(definition.code());
        }
        return Collections.unmodifiableSet(codes);
    }

    private static List<PermissionDefinition> buildCatalog() {
        List<PermissionDefinition> definitions = new ArrayList<>();
        definitions.add(new PermissionDefinition("ledger:view", "查看台账记录", "台账记录", "MENU", "/ledger", 80));
        definitions.add(new PermissionDefinition("ledger:edit", "编写文章及上传素材", "台账记录", "ACTION", null, 81));
        definitions.add(new PermissionDefinition("ledger:manage", "管理团队已发布台账及素材", "台账记录", "ACTION", null, 82));
        addGovernedResource(definitions, "system", "系统配置", "/system/settings", 1100);
        definitions.add(new PermissionDefinition("system:mail-test", "测试通知邮箱", "系统配置", "ACTION", null, 1103));
        definitions.add(new PermissionDefinition("system:audit", "查看系统配置变更记录", "系统配置", "ACTION", null, 1104));
        addGovernedResource(definitions, "field", "字段管理", "/variable", 100);
        addGovernedResource(definitions, "model", "模型管理", "/model", 200);
        addGovernedResource(definitions, "datasource", "外数管理", "/datasource", 300);
        addGovernedResource(definitions, "database", "数据库管理", "/database", 400);
        addGovernedResource(definitions, "sftp", "SFTP 数据源", "/sftp", 410);
        definitions.add(new PermissionDefinition("sftp:logs", "查看 SFTP 查询日志", "SFTP 数据源", "ACTION", null, 413));
        definitions.add(new PermissionDefinition("sftp:content", "读取和下载 SFTP 文件", "SFTP 数据源", "ACTION", null, 414));
        definitions.add(new PermissionDefinition("system:sftp-accounts", "管理上传账户与 SSH 公钥", "内置 SFTP", "ACTION", null, 415));
        definitions.add(new PermissionDefinition("system:sftp-policy", "管理 SFTP 防护策略", "内置 SFTP", "ACTION", null, 416));
        definitions.add(new PermissionDefinition("system:sftp-unblock", "查看和解除 SFTP 封禁", "内置 SFTP", "ACTION", null, 417));
        definitions.add(new PermissionDefinition("model:replace", "替换模型原文件", "模型管理", "ACTION", null, 203));
        definitions.add(new PermissionDefinition("model:download", "下载模型原文件（含制品和迁移包）", "模型管理", "ACTION", null, 204));
        addGovernedResource(definitions, "function", "函数管理", "/function", 500);
        definitions.add(new PermissionDefinition("function:native", "配置原生函数（需全局管理员）", "函数管理", "ACTION", null, 503));
        addGovernedResource(definitions, "rule", "规则管理", "/rule", 600);
        addGovernedResource(definitions, "experiment", "分流管理", "/experiment", 700);
        definitions.add(new PermissionDefinition("institution-auth:view", "查看全局项目鉴权配置", "全局项目鉴权", "ACTION", null, 710));
        definitions.add(new PermissionDefinition("institution-auth:manage", "管理全局项目鉴权及凭据", "全局项目鉴权", "ACTION", null, 711));
        addGovernedResource(definitions, "project", "项目管理", "/project", 800);
        addGovernedResource(definitions, "list", "名单管理", "/list", 820);
        definitions.add(new PermissionDefinition(
                "list:export", "导出名单内容", "名单管理", "ACTION", null, 823));
        addGovernedResource(definitions, "billing", "账单管理", "/billing", 840);
        definitions.add(new PermissionDefinition(
                "log:view", "查看执行日志", "日志管理", "MENU", "/log", 860));
        definitions.add(new PermissionDefinition(
                "lineage:view", "查看血缘分析", "血缘分析", "MENU", "/lineage", 870));
        definitions.add(new PermissionDefinition(
                "transfer:view", "查看迁移记录和资源", "离线迁移", "MENU", "/transfer", 880));
        definitions.add(new PermissionDefinition(
                "transfer:export", "导出迁移包", "离线迁移", "ACTION", null, 881));
        definitions.add(new PermissionDefinition(
                "transfer:import", "导入迁移包", "离线迁移", "ACTION", null, 882));
        definitions.add(new PermissionDefinition(
                "approval:view", "查看审批", "审批管理", "MENU", "/approval", 900));
        definitions.add(new PermissionDefinition(
                "approval:submit", "提交审批", "审批管理", "ACTION", null, 901));
        definitions.add(new PermissionDefinition(
                "approval:approve", "审批处理", "审批管理", "ACTION", null, 902));
        definitions.add(new PermissionDefinition(
                "account:view", "查看账户", "账户管理", "MENU", "/account", 1000));
        definitions.add(new PermissionDefinition(
                "account:manage", "管理账户", "账户管理", "ACTION", null, 1001));
        definitions.add(new PermissionDefinition(
                "account:cross-record-view", "跨账户查看记录（仍受模块及项目授权限制）", "账户管理", "ACTION", null, 1002));
        definitions.add(new PermissionDefinition(
                "account:role-assign", "分配账户权限", "账户管理", "ACTION", null, 1003));
        definitions.add(new PermissionDefinition(
                "account:password-reset", "重置账户密码", "账户管理", "ACTION", null, 1004));
        definitions.add(new PermissionDefinition(
                "role:view", "查看角色", "账户管理", "ACTION", null, 1005));
        definitions.add(new PermissionDefinition(
                "role:manage", "管理角色", "账户管理", "ACTION", null, 1006));
        definitions.add(new PermissionDefinition(
                "account:audit", "查看操作日志", "账户管理", "ACTION", null, 1007));
        definitions.add(new PermissionDefinition(
                "account:password-change", "修改本人密码（含邮件找回）", "账户管理", "ACTION", null, 1008));
        return Collections.unmodifiableList(definitions);
    }

    private static void addGovernedResource(List<PermissionDefinition> definitions,
                                            String code,
                                            String name,
                                            String menuPath,
                                            int order) {
        definitions.add(new PermissionDefinition(
                code + ":view", "查看" + name, name, "MENU", menuPath, order));
        definitions.add(new PermissionDefinition(
                code + ":edit", "编辑" + name, name, "ACTION", null, order + 1));
        definitions.add(new PermissionDefinition(
                code + ":submit", "提交" + name + "审批", name, "ACTION", null, order + 2));
    }

    public record PermissionDefinition(String code,
                                       String name,
                                       String group,
                                       String type,
                                       String menuPath,
                                       int sortOrder) {
    }
}
