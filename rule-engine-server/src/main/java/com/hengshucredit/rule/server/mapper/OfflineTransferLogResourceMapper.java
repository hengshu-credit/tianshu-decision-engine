package com.hengshucredit.rule.server.mapper;

import com.hengshucredit.rule.model.entity.OfflineTransferLog;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import java.util.List;

/** 为离线迁移日志建立资源索引，支持按日志核对导出内容及分批回填历史记录。 */
@Mapper
public interface OfflineTransferLogResourceMapper {
    /**
     * 批量登记本次迁移包含的资源，重复索引由数据库忽略。
     *
     * @param logId 离线迁移日志主键
     * @param refs 非空的资源类型和主键列表
     */
    @Insert("""
            <script>INSERT IGNORE INTO offline_transfer_log_resource(log_id,resource_type,resource_id) VALUES
            <foreach collection="refs" item="ref" separator=",">(#{logId},#{ref.type},#{ref.resourceId})</foreach></script>
            """)
    void index(@Param("logId") Long logId, @Param("refs") List<Reference> refs);
    /**
     * 按迁移日志读取已建立索引的资源。
     *
     * @param logId 离线迁移日志主键
     * @return 该日志对应的资源引用集合
     */
    @Select("SELECT resource_type AS type, resource_id AS resourceId FROM offline_transfer_log_resource WHERE log_id=#{logId}")
    List<Reference> exportedResources(@Param("logId") long logId);

    /**
     * 迁移索引中的一个源资源，按类型解释主键。
     *
     * @param type 资源类型编码
     * @param resourceId 对应业务表中的主键
     */
    record Reference(String type, Long resourceId) { }

    /**
     * 分批读取尚无任何资源索引的旧日志，供回填任务处理。
     *
     * @return 按主键升序选出的前 100 条未建索引日志
     */
    @Select("SELECT l.* FROM offline_transfer_log l WHERE NOT EXISTS (SELECT 1 FROM offline_transfer_log_resource r WHERE r.log_id=l.id) ORDER BY l.id LIMIT 100")
    List<OfflineTransferLog> unindexed();
}
