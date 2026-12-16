package com.hengshucredit.rule.server.transfer;

import java.util.List;
import java.util.Set;

/** 离线导出选项；默认递归带出上游，关闭后只保留用户选中的根资源。 */
public record TransferExportRequest(List<TransferRootRequest> roots, Boolean includeDependencies,
                                    boolean includeSftpFiles, Set<String> sftpBaseline) {
    public TransferExportRequest(List<TransferRootRequest> roots, Boolean includeDependencies) {
        this(roots, includeDependencies, false, Set.of());
    }

    public TransferExportRequest {
        sftpBaseline = sftpBaseline == null ? Set.of() : Set.copyOf(sftpBaseline);
        if (!sftpBaseline.isEmpty() && (!includeSftpFiles || sftpBaseline.size() > 10000
                || sftpBaseline.stream().anyMatch(value -> !value.matches("[a-f0-9]{64}"))))
            throw new IllegalArgumentException("请提供有效的 SFTP 增量摘要清单");
    }

    public boolean recursive() {
        return includeDependencies == null || includeDependencies;
    }
}
