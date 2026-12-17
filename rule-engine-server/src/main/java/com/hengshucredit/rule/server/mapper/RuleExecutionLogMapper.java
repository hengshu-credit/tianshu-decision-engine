package com.hengshucredit.rule.server.mapper;

import com.hengshucredit.rule.server.search.ElasticLogClient.Ref;
import java.io.Serializable;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Results;
import com.hengshucredit.rule.model.entity.RuleExecutionLog;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Constants;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.ConstructorArgs;
import org.apache.ibatis.annotations.Arg;

import java.time.LocalDateTime;

/** 通过追踪号和分区定位信息管理逻辑执行日志。列表走当前记录视图，审计回查可定位到历史物理记录。 */
@Mapper
public interface RuleExecutionLogMapper extends BaseMapper<RuleExecutionLog> {
    String RESTORED_TRACE = "COALESCE(trace_info,CONVERT(UNCOMPRESS(es_trace_archive) USING utf8mb4))";
    /**
     * 从逻辑追踪号到具体分区记录的指针，首次登记后可能尚未完成绑定。
     *
     * @param traceId 逻辑执行追踪号
     * @param logId 当前物理日志主键
     * @param logCreateTime 该物理日志在分区中的创建时间
     */
    record LogicalIdentity(String traceId, Long logId, LocalDateTime logCreateTime) { }

    // 必须在调用方事务内执行；唯一 trace 行的锁持续到日志和指针一起提交。
    /**
     * 在调用方事务中创建或锁定唯一追踪行，直到日志和指针共同提交才释放。
     *
     * @param traceId 逻辑执行的根追踪号
     * @return 数据库报告的插入或重复键更新影响行数
     */
    @Insert("INSERT INTO rule_execution_log_identity (trace_id) VALUES (#{traceId}) "
            + "ON DUPLICATE KEY UPDATE trace_id = rule_execution_log_identity.trace_id")
    int lockLogicalIdentity(@Param("traceId") String traceId);

    /**
     * 对追踪号的逻辑指针执行加锁读取，以便后续核对或绑定。
     *
     * @param traceId 逻辑执行的根追踪号
     * @return 追踪号对应的当前指针，不存在时为空
     */
    @Select("SELECT trace_id, log_id, log_create_time FROM rule_execution_log_identity WHERE trace_id = #{traceId} FOR UPDATE")
    @ConstructorArgs({@Arg(column = "trace_id", javaType = String.class), @Arg(column = "log_id", javaType = Long.class),
            @Arg(column = "log_create_time", javaType = LocalDateTime.class)})
    LogicalIdentity selectLogicalIdentity(@Param("traceId") String traceId);

    /**
     * 按物理主键和创建时间精确定位分区记录，并持有行锁。
     *
     * @param id 执行日志物理主键
     * @param createTime 日志实际入库的创建时间，参与分区定位
     * @return 当前锁定的日志，未命中时为空
     */
    @Select("SELECT * FROM rule_execution_log WHERE id = #{id} AND create_time = #{createTime} FOR UPDATE")
    RuleExecutionLog selectLogicalRecord(@Param("id") Long id, @Param("createTime") LocalDateTime createTime);

    /**
     * 旧日志缺少指针时按尝试序号、创建时间、主键依次倒序选择一条。
     *
     * @param traceId 逻辑执行的根追踪号
     * @return 当前追踪号下最新尝试的记录，无历史时为空
     */
    @Select("SELECT * FROM rule_execution_log WHERE trace_id = #{traceId} "
            + "ORDER BY COALESCE(attempt_no, 1) DESC, create_time DESC, id DESC LIMIT 1")
    RuleExecutionLog selectLegacyLogicalRecord(@Param("traceId") String traceId);

    /**
     * 写入日志后查询数据库实际保存的时间，供绑定逻辑指针。
     *
     * @param id 执行日志物理主键
     * @param traceId 逻辑执行的根追踪号
     * @return 同一主键和追踪号对应的最新创建时间，未找到时为空
     */
    @Select("SELECT create_time FROM rule_execution_log WHERE id = #{id} AND trace_id = #{traceId} "
            + "ORDER BY create_time DESC LIMIT 1")
    LocalDateTime selectInsertedCreateTime(@Param("id") Long id, @Param("traceId") String traceId);

    /**
     * 根据物理主键补查日志创建时间。
     *
     * @param id 执行日志物理主键
     * @return 匹配记录中最新的创建时间，未命中时为空
     */
    @Select("SELECT create_time FROM rule_execution_log WHERE id=#{id} ORDER BY create_time DESC LIMIT 1")
    LocalDateTime selectPhysicalCreateTime(@Param("id") Long id);

    /**
     * 将尚未绑定的追踪行指向指定分区记录，已有指针保持不变。
     *
     * @param traceId 逻辑执行的根追踪号
     * @param id 执行日志物理主键
     * @param createTime 日志实际入库的创建时间，参与分区定位
     * @return 绑定成功时为 1，指针缺失或已有绑定时为 0
     */
    @Update("UPDATE rule_execution_log_identity SET log_id = #{id}, log_create_time = #{createTime} "
            + "WHERE trace_id = #{traceId} AND log_id IS NULL")
    int bindLogicalIdentity(@Param("traceId") String traceId, @Param("id") Long id,
                            @Param("createTime") LocalDateTime createTime);

    /**
     * 分页读取当前逻辑日志，追踪正文为空时尝试从压缩归档恢复。
     *
     * @param page 分页请求，包含页码和每页条数
     * @param wrapper 由服务端构造的查询条件，含授权范围和业务筛选
     * @return 带实际追踪内容的执行日志页
     */
    @Select("SELECT l.*," + RESTORED_TRACE + " AS stored_trace FROM rule_execution_log_current l ${ew.customSqlSegment}")
    @Results(id = "auditLog",value = @Result(column = "stored_trace",property = "traceInfo"))
    IPage<RuleExecutionLog> selectLogicalPage(IPage<RuleExecutionLog> page,
                                             @Param(Constants.WRAPPER) Wrapper<RuleExecutionLog> wrapper);

    /**
     * 为列表仅读取规则身份、执行结果和追踪可用标记，省去大报文。
     *
     * @param page 分页请求，包含页码和每页条数
     * @param wrapper 由服务端构造的查询条件，含授权范围和业务筛选
     * @return 当前逻辑执行的摘要页
     */
    @Select("SELECT id,create_time,trace_id,execution_project_id,root_rule_id,rule_code,project_code,rule_version,"
            + "revision_id,artifact_digest,attempt_no,model_type,source,auth_code,auth_type,token_code,success,"
            + "execute_time_ms,client_app_name,(trace_info IS NOT NULL OR es_trace_archive IS NOT NULL) AS trace_available "
            + "FROM rule_execution_log_current ${ew.customSqlSegment}")
    IPage<RuleExecutionLog> selectSummaryPage(IPage<RuleExecutionLog> page,
                                              @Param(Constants.WRAPPER) Wrapper<RuleExecutionLog> wrapper);

    /**
     * 为搜索服务分页提取当前日志的索引定位信息。
     *
     * @param page 分页请求，包含页码和每页条数
     * @param wrapper 由服务端构造的查询条件，含授权范围和业务筛选
     * @return 包含日志主键、创建时间和搜索修订号的引用页
     */
    @Select("SELECT id,create_time AS time,es_revision AS revision FROM rule_execution_log_current ${ew.customSqlSegment}")
    IPage<Ref> selectSearchPage(IPage<?> page,
                                             @Param(Constants.WRAPPER) Wrapper<RuleExecutionLog> wrapper);

    /**
     * 直接从物理表读取一条审计日志的索引定位信息。
     *
     * @param id 执行日志物理主键
     * @return 追踪检索用的记录引用，未找到时为空
     */
    @Select("SELECT id,create_time AS time,es_revision AS revision FROM rule_execution_log WHERE id=#{id}")
    Ref selectAuditIdentity(@Param("id") Serializable id);

    /**
     * 读取最近执行的展示字段，由查询条件指定排序和单条限制。
     *
     * @param wrapper 由服务端构造的查询条件，含授权范围和业务筛选
     * @return 一条执行概况，无可见记录时为空
     */
    @Select("SELECT trace_id,rule_code,rule_version,success,execute_time_ms,source,create_time "
            + "FROM rule_execution_log_current ${ew.customSqlSegment}")
    RuleExecutionLog selectRecentSummary(@Param(Constants.WRAPPER) Wrapper<RuleExecutionLog> wrapper);

    /**
     * 按物理主键查询完整审计记录，必要时解压归档轨迹。
     *
     * @param id 执行日志物理主键
     * @return 保留历史执行信息的日志，未找到时为空
     */
    @Select("SELECT l.*," + RESTORED_TRACE + " AS stored_trace FROM rule_execution_log l WHERE id=#{id}")
    @ResultMap("auditLog")
    RuleExecutionLog selectAuditLogById(@Param("id") Serializable id);

    /**
     * 在当前日志视图统计筛选后的逻辑执行数，同一追踪号不重复累计历史尝试。
     *
     * @param wrapper 由服务端构造的查询条件，含授权范围和业务筛选
     * @return 符合条件的逻辑请求数
     */
    @Select("SELECT COUNT(*) FROM rule_execution_log_current ${ew.customSqlSegment}")
    Long selectLogicalCount(@Param(Constants.WRAPPER) Wrapper<RuleExecutionLog> wrapper);
}
