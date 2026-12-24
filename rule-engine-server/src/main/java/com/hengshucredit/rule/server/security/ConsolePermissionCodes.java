package com.hengshucredit.rule.server.security;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** 声明控制台菜单和动作权限目录，供账户初始化、登录目录同步及授权页面按同一编码识别权限。 */
public final class ConsolePermissionCodes {

    private static final List<PermissionDefinition> CATALOG = buildCatalog();

    /** 通过静态目录查询权限，无需为每次请求重新创建实例。 */
    private ConsolePermissionCodes() {
    }

    /**
     * 读取已构建的菜单和操作定义。
     *
     * @return 按目录顺序保存的权限定义集合
     */
    public static List<PermissionDefinition> catalog() {
        return CATALOG;
    }

    /**
     * 从目录提取所有有效编码并去重。
     *
     * @return 保持声明顺序的只读权限编码集合
     */
    public static Set<String> allCodes() {
        LinkedHashSet<String> codes = new LinkedHashSet<>();
        for (PermissionDefinition definition : CATALOG) {
            codes.add(definition.code());
        }
        return Collections.unmodifiableSet(codes);
    }

    /**
     * 汇总通用业务模块、系统管理和内置资源权限。
     *
     * @return 用于同步数据库权限表的完整目录
     */
    private static List<PermissionDefinition> buildCatalog() {
        List<PermissionDefinition> definitions = new ArrayList<>();
        definitions.add(new PermissionDefinition("account:ai-use", "使用 AI 助手", "AI 助手", "MENU", "/ai", 85));
        definitions.add(new PermissionDefinition("ledger:view", "查看台账记录", "台账记录", "MENU", "/ledger", 80));
        definitions.add(new PermissionDefinition("ledger:edit", "编写文章及上传素材", "台账记录", "ACTION", null, 81));
        definitions.add(new PermissionDefinition("ledger:manage", "管理团队已发布台账及素材", "台账记录", "ACTION", null, 82));
        addGovernedResource(definitions, "system", "系统配置", "/system/settings", 1100);
        definitions.add(new PermissionDefinition("system:mail-test", "测试通知邮箱", "系统配置", "ACTION", null, 1103));
        definitions.add(new PermissionDefinition("system:audit", "查看系统配置变更记录", "系统配置", "ACTION", null, 1104));
        BuiltinPermissionCatalog.addTo(definitions);
        addAuth(definitions, "project-auth", "项目鉴权", 710);
        addAuth(definitions, "institution-auth", "全局项目鉴权", 730);
        addGovernedResource(definitions, "model", "模型管理", "/model", 200);
        addGovernedResource(definitions, "datasource", "外数管理", "/datasource", 300);
        addGovernedResource(definitions, "database", "数据库管理", "/database", 400);
        definitions.add(new PermissionDefinition("model:replace", "替换模型原文件", "模型管理", "ACTION", null, 203));
        definitions.add(new PermissionDefinition("model:download", "下载模型原文件（含制品和迁移包）", "模型管理", "ACTION", null, 204));
        addGovernedResource(definitions, "rule", "规则管理", "/rule", 600);
        addGovernedResource(definitions, "experiment", "分流管理", "/experiment", 700);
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
                "transfer:overwrite", "允许迁移后切换生产版本", "离线迁移", "ACTION", null, 883));
        definitions.add(new PermissionDefinition(
                "transfer:export-credentials", "加密导出连接凭据", "离线迁移", "ACTION", null, 884));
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
        definitions.add(new PermissionDefinition("rule:deploy", "部署决策制品", "规则管理", "ACTION", null, 610));
        definitions.add(new PermissionDefinition("billing:fund", "登记及复核充值", "账单管理", "ACTION", null, 852));
        definitions.add(new PermissionDefinition("billing:send", "发送账单", "账单管理", "ACTION", null, 851));
        definitions.add(new PermissionDefinition("database:test", "测试连接与查询", "数据库管理", "ACTION", null, 408));
        definitions.add(new PermissionDefinition("datasource:test", "试调外部接口与鉴权", "外数管理", "ACTION", null, 308));
        return Collections.unmodifiableList(definitions);
    }

    /**
     * 为治理资源添加查看、编辑、送审等动作，上传和下载能力按模块区分。
     *
     * @param definitions 接收权限元数据的有序目录
     * @param code 业务模块前缀
     * @param name 资源展示名称
     * @param menuPath 查看权限对应的控制台路径
     * @param order 该组权限的排序起点
     */
    private static void addGovernedResource(List<PermissionDefinition> definitions,
                                            String code,
                                            String name,
                                            String menuPath,
                                            int order) {
        definitions.add(new PermissionDefinition(
                code + ":view", "查看" + name, name, "MENU", menuPath, order));
        definitions.add(new PermissionDefinition(
                code + ":edit", "修改" + name, name, "ACTION", null, order + 1));
        definitions.add(new PermissionDefinition(
                code + ":submit", "提交发布 · " + name + "审批", name, "ACTION", null, order + 2));
        if (!"system".equals(code)) {
            String upload = switch (code) {
                case "model" -> "上传模型原文件或迁移配置";
                case "rule" -> "上传决策制品或迁移配置";
                case "list" -> "上传名单记录或迁移配置";
                default -> "从迁移包导入配置";
            };
            definitions.add(new PermissionDefinition(code + ":upload", upload, name, "ACTION", null, order + 8));
            if (!"model".equals(code)) {
                String download = "rule".equals(code) ? "下载决策制品或迁移配置" : "将配置导出到迁移包";
                definitions.add(new PermissionDefinition(code + ":download", download, name, "ACTION", null, order + 9));
            }
            definitions.add(new PermissionDefinition(code + ":create", "新增" + name, name, "ACTION", null, order + 5));
            definitions.add(new PermissionDefinition(code + ":delete", "删除" + name, name, "ACTION", null, order + 6));
        }
        definitions.add(new PermissionDefinition(code + ":approve", "审批管理", name, "ACTION", null, order + 7));
    }

    /**
     * 分开登记查看脱敏凭据、查看原文、轮换及其他操作，项目凭据额外登记令牌和机构授权能力。
     *
     * @param definitions 接收权限元数据的有序目录
     * @param module 项目或机构鉴权模块前缀
     * @param group 权限分组名称
     * @param order 该组权限的排序起点
     */
    private static void addAuth(List<PermissionDefinition> definitions, String module, String group, int order) {
        String[][] actions = {{"view", "查看脱敏配置"}, {"create", "新增鉴权"}, {"edit", "修改鉴权"},
                {"delete", "删除鉴权"}, {"reveal", "查看完整凭据"}, {"rotate", "更换密钥"}, {"status", "启用或停用鉴权"}};
        for (var action : actions) {
            definitions.add(new PermissionDefinition(module + ":" + action[0], action[1], group, "ACTION", null, order++));
        }
        if ("project-auth".equals(module)) {
            String[][] projectActions = {{"issue", "签发临时令牌"}, {"revoke", "撤销临时令牌"},
                    {"logs", "查看鉴权日志"}, {"grant", "授权机构凭据访问项目"}};
            for (var action : projectActions) {
                definitions.add(new PermissionDefinition(module + ":" + action[0], action[1], group, "ACTION", null, order++));
            }
        }
    }

    /**
     * 一项可同步至控制台权限表的目录定义。
     *
     * @param code 唯一权限编码
     * @param name 面向授权人的权限名称
     * @param group 展示分组
     * @param type MENU 为菜单，ACTION 为动作
     * @param menuPath 菜单路由，操作权限可为空
     * @param sortOrder 目录内的展示次序
     */
    public record PermissionDefinition(String code,
                                       String name,
                                       String group,
                                       String type,
                                       String menuPath,
                                       int sortOrder) {
    }
}
