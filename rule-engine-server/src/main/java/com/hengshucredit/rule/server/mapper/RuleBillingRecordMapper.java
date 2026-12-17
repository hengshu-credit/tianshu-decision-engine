package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleBillingRecord;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** 维护实际调用产生的计费明细。同一引擎计费幂等键仅允许当前或更新的尝试写回，复核时按数据库精度比较。 */
@Mapper
public interface RuleBillingRecordMapper extends BaseMapper<RuleBillingRecord> {
    /**
     * 一次根请求在单一币种下的费用合计，不跨币种相加。
     *
     * @param currency 明细币种
     * @param amount 同币种金额汇总的文本值
     */
    record TraceTotal(String currency, String amount) {}

    /**
     * 以根追踪号关联计费明细，按币种分别求和。
     *
     * @param traceId 逻辑执行的根追踪号
     * @param projectId 可选的执行项目限制，传 null 时不额外限定项目
     * @return 按币种排序的金额列表，无明细时为空列表
     */
    @Select("""
            <script>
            SELECT currency, SUM(amount) AS amount FROM rule_billing_record
            WHERE root_trace_id = #{traceId}
            <if test="projectId != null">AND project_id = #{projectId}</if>
            GROUP BY currency ORDER BY currency
            </script>
            """)
    java.util.List<TraceTotal> totalsByTrace(@Param("traceId") String traceId, @Param("projectId") Long projectId);

    /**
     * 同时匹配主键和幂等键，仅当库内尝试序号不大于本次时原子替换计费事实，空序号按 1 处理。
     *
     * @param record 包含主键、计费幂等键、尝试序号和完整执行事实的明细
     * @return 更新影响行数，为 0 时需区分旧尝试和相同内容重放
     */
    @Update("UPDATE rule_billing_record SET project_id=#{row.projectId}, project_code=#{row.projectCode}, "
            + "billing_config_id=#{row.billingConfigId}, billing_basis=#{row.billingBasis}, "
            + "billing_code=#{row.billingCode}, billing_name=#{row.billingName}, billing_target=#{row.billingTarget}, "
            + "target_ref_id=#{row.targetRefId}, root_trace_id=#{row.rootTraceId}, attempt_no=#{row.attemptNo}, "
            + "request_id=#{row.requestId}, rule_code=#{row.ruleCode}, rule_id=#{row.ruleId}, rule_version=#{row.ruleVersion}, revision_id=#{row.revisionId}, artifact_digest=#{row.artifactDigest}, api_code=#{row.apiCode}, datasource_code=#{row.datasourceCode}, "
            + "auth_id=#{row.authId}, auth_code=#{row.authCode}, auth_type=#{row.authType}, token_id=#{row.tokenId}, "
            + "token_code=#{row.tokenCode}, auth_phase=#{row.authPhase}, success=#{row.success}, "
            + "quantity=#{row.quantity}, unit_price=#{row.unitPrice}, amount=#{row.amount}, currency=#{row.currency}, "
            + "cost_time_ms=#{row.costTimeMs}, error_message=#{row.errorMessage}, occur_time=#{row.occurTime} "
            + "WHERE id=#{row.id} AND billing_dedup_key=#{row.billingDedupKey} "
            + "AND COALESCE(attempt_no,1) <= COALESCE(#{row.attemptNo},1)")
    int updateIfNoNewerAttempt(@Param("row") RuleBillingRecord record);

    /**
     * 更新未影响行时加锁读取当前行，避开旧事务快照。数值按列精度、字符串按字节比较，区分重放和旧尝试。
     *
     * @param record 待与数据库当前值逐字段核对的计费明细
     * @return 实际尝试序号及事实是否一致，找不到对应幂等记录时为空
     */
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    @Select("SELECT COALESCE(attempt_no,1) AS attemptNo, ("
            + "project_id <=> #{row.projectId} "
            + "AND CAST(project_code AS BINARY) <=> CAST(#{row.projectCode} AS BINARY) "
            + "AND billing_config_id <=> #{row.billingConfigId} "
            + "AND CAST(billing_basis AS BINARY) <=> CAST(#{row.billingBasis} AS BINARY) "
            + "AND CAST(billing_code AS BINARY) <=> CAST(#{row.billingCode} AS BINARY) "
            + "AND CAST(billing_name AS BINARY) <=> CAST(#{row.billingName} AS BINARY) "
            + "AND CAST(billing_target AS BINARY) <=> CAST(#{row.billingTarget} AS BINARY) "
            + "AND target_ref_id <=> #{row.targetRefId} "
            + "AND CAST(root_trace_id AS BINARY) <=> CAST(#{row.rootTraceId} AS BINARY) "
            + "AND CAST(request_id AS BINARY) <=> CAST(#{row.requestId} AS BINARY) "
            + "AND CAST(rule_code AS BINARY) <=> CAST(#{row.ruleCode} AS BINARY) "
            + "AND rule_id <=> #{row.ruleId} AND rule_version <=> #{row.ruleVersion} AND revision_id <=> #{row.revisionId} "
            + "AND CAST(artifact_digest AS BINARY) <=> CAST(#{row.artifactDigest} AS BINARY) "
            + "AND CAST(api_code AS BINARY) <=> CAST(#{row.apiCode} AS BINARY) "
            + "AND CAST(datasource_code AS BINARY) <=> CAST(#{row.datasourceCode} AS BINARY) "
            + "AND auth_id <=> #{row.authId} "
            + "AND CAST(auth_code AS BINARY) <=> CAST(#{row.authCode} AS BINARY) "
            + "AND CAST(auth_type AS BINARY) <=> CAST(#{row.authType} AS BINARY) "
            + "AND token_id <=> #{row.tokenId} "
            + "AND CAST(token_code AS BINARY) <=> CAST(#{row.tokenCode} AS BINARY) "
            + "AND CAST(auth_phase AS BINARY) <=> CAST(#{row.authPhase} AS BINARY) "
            + "AND success <=> #{row.success} "
            + "AND quantity <=> CAST(#{row.quantity} AS DECIMAL(18,6)) "
            + "AND unit_price <=> CAST(#{row.unitPrice} AS DECIMAL(18,6)) "
            + "AND amount <=> CAST(#{row.amount} AS DECIMAL(18,6)) "
            + "AND CAST(currency AS BINARY) <=> CAST(#{row.currency} AS BINARY) "
            + "AND cost_time_ms <=> #{row.costTimeMs} "
            + "AND CAST(error_message AS BINARY) <=> CAST(#{row.errorMessage} AS BINARY) "
            + "AND occur_time <=> CAST(#{row.occurTime} AS DATETIME)) AS matchesFacts "
            + "FROM rule_billing_record WHERE id=#{row.id} AND billing_dedup_key=#{row.billingDedupKey} FOR UPDATE")
    WriteState selectWriteState(@Param("row") RuleBillingRecord record);

    /**
     * 写入结果复核信息，供调用方判断是否接受本次重放。
     *
     * @param attemptNo 数据库记录的尝试序号，旧行默认 1
     * @param matchesFacts 持久化的执行与计费字段是否与提交值一致
     */
    record WriteState(int attemptNo, boolean matchesFacts) { }
}
