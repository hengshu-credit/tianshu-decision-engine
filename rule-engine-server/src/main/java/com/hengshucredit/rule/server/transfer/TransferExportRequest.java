package com.hengshucredit.rule.server.transfer;

import java.util.List;
import java.util.Set;

/**
 * 离线导出选项，默认递归带出上游，关闭递归时仅打包选定的根资源。
 *
 * @param roots 各导出起点及版本选择
 * @param includeDependencies 是否递归导出上游，未指定时开启
 * @param includeSftpFiles 是否采集关联的固定路径 SFTP 文件
 * @param sftpBaseline 增量导出时目标已有的文件摘要集合
 */
public record TransferExportRequest(List<TransferRootRequest> roots, Boolean includeDependencies,
                                    boolean includeSftpFiles, Set<String> sftpBaseline,
                                    TransferEnvironment.Export environment) {
    public TransferExportRequest(List<TransferRootRequest> roots, Boolean includeDependencies,
                                 boolean includeSftpFiles, Set<String> sftpBaseline) {
        this(roots, includeDependencies, includeSftpFiles, sftpBaseline, null);
    }
    /**
     * 以不包含 SFTP 文件的方式构造普通导出请求。
     *
     * @param roots 导出起点
     * @param includeDependencies 是否递归包含上游配置
     */
    public TransferExportRequest(List<TransferRootRequest> roots, Boolean includeDependencies) {
        this(roots, includeDependencies, false, Set.of());
    }

    /**
     * 固化并验证 SFTP 增量基准，仅在启用文件导出时允许提供摘要。
     *
     * @param roots 导出起点
     * @param includeDependencies 是否递归包含上游配置
     * @param includeSftpFiles 是否携带内置 SFTP 文件
     * @param sftpBaseline 目标端已有文件的 SHA-256 摘要集合，最多一万条
     */
    public TransferExportRequest {
        sftpBaseline = sftpBaseline == null ? Set.of() : Set.copyOf(sftpBaseline);
        if (!sftpBaseline.isEmpty() && (!includeSftpFiles || sftpBaseline.size() > 10000
                || sftpBaseline.stream().anyMatch(value -> !value.matches("[a-f0-9]{64}"))))
            throw new IllegalArgumentException("请提供有效的 SFTP 增量摘要清单");
    }

    /**
     * 确认是否需要从起点继续遍历上游。
     *
     * @return 未指定或显式开启依赖导出时为 true
     */
    public boolean recursive() {
        return includeDependencies == null || includeDependencies;
    }
}
