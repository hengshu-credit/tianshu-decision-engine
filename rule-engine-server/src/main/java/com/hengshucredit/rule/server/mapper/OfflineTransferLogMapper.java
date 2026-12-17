package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.OfflineTransferLog;
import org.apache.ibatis.annotations.Mapper;

/** 读写资源离线迁移日志，支持按已保存血缘节点修正历史导出统计。 */
@Mapper
public interface OfflineTransferLogMapper extends BaseMapper<OfflineTransferLog> {
    /**
     * 仅修复成功导出且存在有效节点数组的日志，将不同的资源数改为实际数组长度。
     *
     * @return 本次修正的日志行数
     */
    @org.apache.ibatis.annotations.Update("""
            UPDATE offline_transfer_log SET resource_count=JSON_LENGTH(content_json,'$.lineage.nodes')
            WHERE operation_type='EXPORT' AND status='SUCCESS'
              AND JSON_TYPE(JSON_EXTRACT(IF(JSON_VALID(content_json),content_json,NULL),'$.lineage.nodes'))='ARRAY'
              AND resource_count <> JSON_LENGTH(IF(JSON_VALID(content_json),content_json,NULL),'$.lineage.nodes')
            """)
    int repairExportResourceCounts();
}
