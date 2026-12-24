package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleExecutionPersistenceOutbox;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;
import org.apache.ibatis.annotations.Select;

/** 调度执行日志与计费的补偿事件。批处理使用主键行锁，逐条处理以领取令牌和有效租约约束回写。 */
@Mapper
public interface RuleExecutionPersistenceOutboxMapper extends BaseMapper<RuleExecutionPersistenceOutbox> {
    // The candidate scan is non-locking. Lock actual events only by primary key, so two consumers never hold
    // each other's secondary-index entries while one of them is writing shared history/billing rows.
    /**
     * 先无锁扫描到期候选，再按主键加锁并跳过其他事务占用的事件，减少并发写入争锁。
     *
     * @param limit 本次最多锁定的条数
     * @param candidates 首轮扫描的候选数量
     * @return 已锁定的待补偿事件，数量可能小于批次上限
     */
    @Select("SELECT o.* FROM (SELECT id FROM rule_execution_persistence_outbox WHERE delivery_status='PENDING' "
            + "AND (next_retry_time IS NULL OR next_retry_time<=CURRENT_TIMESTAMP) ORDER BY id LIMIT #{candidates}) candidate "
            + "STRAIGHT_JOIN rule_execution_persistence_outbox o FORCE INDEX (PRIMARY) ON o.id=candidate.id "
            + "WHERE o.delivery_status='PENDING' AND (o.next_retry_time IS NULL OR o.next_retry_time<=CURRENT_TIMESTAMP) "
            + "ORDER BY o.id LIMIT #{limit} FOR UPDATE OF o SKIP LOCKED")
    java.util.List<RuleExecutionPersistenceOutbox> lockDueBatch(@Param("limit") int limit, @Param("candidates") int candidates);

    /**
     * 按主键顺序锁定给定集合中到期且仍待处理的事件。
     *
     * @param ids 需要处理的非空事件主键集合
     * @return 本事务成功锁定的待处理记录
     */
    @Select("<script>SELECT * FROM rule_execution_persistence_outbox FORCE INDEX (PRIMARY) WHERE delivery_status = 'PENDING' "
            + "AND (next_retry_time IS NULL OR next_retry_time &lt;= CURRENT_TIMESTAMP) AND id IN "
            + "<foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach> "
            + "ORDER BY id FOR UPDATE SKIP LOCKED</script>")
    java.util.List<RuleExecutionPersistenceOutbox> lockPendingBatch(@Param("ids") java.util.List<Long> ids);

    /**
     * 批量完成持锁的待处理事件，清除待写入快照、错误和租约，记录投递时间。
     *
     * @param ids 当前事务已锁定且补偿成功的非空主键列表
     * @return 实际完成的事件数
     */
    @Update("<script>UPDATE rule_execution_persistence_outbox FORCE INDEX (PRIMARY) SET log_pending = 0, billing_pending = 0, "
            + "log_json = NULL, definition_json = NULL, billing_snapshot_json = NULL, delivery_status = 'DELIVERED', "
            + "next_retry_time = NULL, last_error = NULL, delivered_time = CURRENT_TIMESTAMP, "
            + "claim_token = NULL, lease_until = NULL, update_time = CURRENT_TIMESTAMP "
            + "WHERE delivery_status = 'PENDING' AND id IN "
            + "<foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach></script>")
    int completeLockedBatch(@Param("ids") java.util.List<Long> ids);

    /**
     * 将已到期的待处理事件原子改为处理中，登记本次令牌和租约。
     *
     * @param id 持久化补偿事件主键
     * @param claimToken 本次领取的唯一令牌
     * @param leaseSeconds 本次租约的有效秒数
     * @return 成功领取为 1，否则为 0
     */
    @Update("UPDATE rule_execution_persistence_outbox "
            + "SET delivery_status = 'PROCESSING', claim_token = #{claimToken}, "
            + "lease_until = DATE_ADD(CURRENT_TIMESTAMP, INTERVAL #{leaseSeconds} SECOND), update_time = CURRENT_TIMESTAMP "
            + "WHERE id = #{id} AND delivery_status = 'PENDING' "
            + "AND (next_retry_time IS NULL OR next_retry_time <= CURRENT_TIMESTAMP)")
    int claimPending(@Param("id") Long id, @Param("claimToken") String claimToken,
                     @Param("leaseSeconds") int leaseSeconds);

    /**
     * 按主键和领取令牌复核处理中事件是否仍在租约内。
     *
     * @param id 持久化补偿事件主键
     * @param claimToken 本次领取的唯一令牌
     * @return 仍归当前执行者的事件，已失去租约时为空
     */
    @Select("SELECT * FROM rule_execution_persistence_outbox WHERE id = #{id} "
            + "AND delivery_status = 'PROCESSING' AND claim_token = #{claimToken} "
            + "AND lease_until > CURRENT_TIMESTAMP")
    RuleExecutionPersistenceOutbox selectClaimed(@Param("id") Long id, @Param("claimToken") String claimToken);

    /**
     * 将租约缺失或已过期的处理中事件退回待处理状态。
     *
     * @param leaseSeconds 保留的接口参数，实际过期判断使用已保存的 lease_until
     * @return 本次释放的事件数
     */
    @Update("UPDATE rule_execution_persistence_outbox "
            + "SET delivery_status = 'PENDING', claim_token = NULL, lease_until = NULL, update_time = CURRENT_TIMESTAMP "
            + "WHERE delivery_status = 'PROCESSING' "
            + "AND (lease_until IS NULL OR lease_until < CURRENT_TIMESTAMP)")
    int releaseExpiredClaims(@Param("leaseSeconds") int leaseSeconds);

    /**
     * 仅允许当前有效租约持有人回写队列状态及剩余补偿内容，回写后清除租约。
     *
     * @param row 携带原领取令牌、最新补偿状态及重试时间的事件
     * @return 成功回写为 1，租约已失效或被替换时为 0
     */
    @Update("UPDATE rule_execution_persistence_outbox "
            + "SET log_pending = #{logPending}, billing_pending = #{billingPending}, "
            + "log_json = #{logJson}, definition_json = #{definitionJson}, billing_snapshot_json = #{billingSnapshotJson}, "
            + "delivery_status = #{deliveryStatus}, retry_count = #{retryCount}, "
            // 到期判断和租约均使用数据库时钟，重试间隔不能因应用、数据库时区差异而偏移。
            + "next_retry_time = CASE WHEN #{nextRetryTime} IS NULL THEN NULL ELSE "
            + "TIMESTAMPADD(SECOND, CAST(POWER(2, LEAST(8, #{retryCount})) AS SIGNED), CURRENT_TIMESTAMP) END, last_error = #{lastError}, "
            + "delivered_time = #{deliveredTime}, claim_token = NULL, lease_until = NULL, "
            + "update_time = CURRENT_TIMESTAMP "
            + "WHERE id = #{id} AND delivery_status = 'PROCESSING' "
            + "AND claim_token = #{claimToken} AND lease_until > CURRENT_TIMESTAMP")
    int updateClaimed(RuleExecutionPersistenceOutbox row);
}
