package com.hengshucredit.rule.server.governance;

import java.util.List;

/**
 * 当前范围可选的取值来源目录，按类别提供经过权限和启用状态检查的候选。
 *
 * @param apiOptions 外数 API 候选
 * @param databaseOptions 数据库连接候选
 * @param listOptions 名单库候选
 * @param sftpOptions SFTP 来源候选
 */
public record VariableSourceCatalog(
        List<VariableSourceOption> apiOptions,
        List<VariableSourceOption> databaseOptions,
        List<VariableSourceOption> listOptions,
        List<VariableSourceOption> sftpOptions) {
    /**
     * 为旧版目录调用补入空的 SFTP 候选列表。
     *
     * @param apiOptions 可用外数接口
     * @param databaseOptions 可用数据库来源
     * @param listOptions 可用名单库
     */
    public VariableSourceCatalog(List<VariableSourceOption> apiOptions,
                                 List<VariableSourceOption> databaseOptions,
                                 List<VariableSourceOption> listOptions) {
        this(apiOptions, databaseOptions, listOptions, List.of());
    }
}
