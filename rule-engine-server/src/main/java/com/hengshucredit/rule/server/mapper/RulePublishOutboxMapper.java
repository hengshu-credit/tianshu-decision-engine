package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RulePublishOutbox;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Update;
import org.apache.ibatis.annotations.Select;

/** 管理发布通知队列。投递实例凭令牌和租约领取、续期和回写，过期通知可重新领取。 */
@Mapper
public interface RulePublishOutboxMapper extends BaseMapper<RulePublishOutbox> {

    /**
     * 抢占已到期的待投递消息。只有成功改为 DELIVERING 的实例可继续发送，避免并发投递。
     *
     * @param id 待投递消息的记录主键
     * @param claimToken 本次领取的唯一令牌
     * @param leaseSeconds 本次租约的有效秒数
     * @return 成功领取为 1，状态或时间条件不符为 0
     */
    @Update("UPDATE rule_publish_outbox " +
            "SET delivery_status = 'DELIVERING', claim_token = #{claimToken}, " +
            "lease_until = DATE_ADD(CURRENT_TIMESTAMP, INTERVAL #{leaseSeconds} SECOND), " +
            "update_time = CURRENT_TIMESTAMP " +
            "WHERE id = #{id} AND delivery_status = 'PENDING' " +
            "AND (next_retry_time IS NULL OR next_retry_time <= CURRENT_TIMESTAMP)")
    int claimPending(@Param("id") Long id, @Param("claimToken") String claimToken,
                     @Param("leaseSeconds") int leaseSeconds);

    /**
     * 发送进程异常退出后，将租约已过期或丢失的消息退回待投递状态。
     *
     * @param leaseSeconds 兼容保留参数，实际按记录中的 lease_until 与数据库时间比较
     * @return 本轮恢复的消息条数
     */
    @Update("UPDATE rule_publish_outbox " +
            "SET delivery_status = 'PENDING', claim_token = NULL, lease_until = NULL, " +
            "update_time = CURRENT_TIMESTAMP " +
            "WHERE delivery_status = 'DELIVERING' " +
            "AND (lease_until IS NULL OR lease_until < CURRENT_TIMESTAMP)")
    int releaseExpiredClaims(@Param("leaseSeconds") int leaseSeconds);

    /**
     * 在旧租约仍有效且令牌一致时，从数据库当前时间起延长投递租约。
     *
     * @param id 待投递消息的记录主键
     * @param claimToken 本次领取的唯一令牌
     * @param leaseSeconds 本次租约的有效秒数
     * @return 成功续租为 1，失去投递资格时为 0
     */
    @Update("UPDATE rule_publish_outbox " +
            "SET lease_until = DATE_ADD(CURRENT_TIMESTAMP, INTERVAL #{leaseSeconds} SECOND), " +
            "update_time = CURRENT_TIMESTAMP " +
            "WHERE id = #{id} AND delivery_status = 'DELIVERING' AND claim_token = #{claimToken} " +
            "AND lease_until > CURRENT_TIMESTAMP")
    int renewClaim(@Param("id") Long id, @Param("claimToken") String claimToken,
                   @Param("leaseSeconds") int leaseSeconds);

    /**
     * 核对 DELIVERING 状态及有效令牌后写入投递、重试或死信结果，并释放租约。
     *
     * @param outbox 携带领取令牌、本次处理结论及后续重试信息的消息
     * @return 回写成功为 1，旧实例失去租约时为 0
     */
    @Update("UPDATE rule_publish_outbox " +
            "SET delivery_status = #{deliveryStatus}, retry_count = #{retryCount}, " +
            "next_retry_time = #{nextRetryTime}, last_error = #{lastError}, " +
            "delivered_time = #{deliveredTime}, dead_letter_time = #{deadLetterTime}, " +
            "claim_token = NULL, lease_until = NULL, update_time = CURRENT_TIMESTAMP " +
            "WHERE id = #{id} AND delivery_status = 'DELIVERING' AND claim_token = #{claimToken} " +
            "AND lease_until > CURRENT_TIMESTAMP")
    int updateClaimed(RulePublishOutbox outbox);

    /**
     * 汇总指定投递状态下的发布通知。
     *
     * @param status 要统计的投递状态
     * @return 该状态的通知数
     */
    @Select("SELECT COUNT(*) FROM rule_publish_outbox WHERE delivery_status = #{status}")
    long countByStatus(@Param("status") String status);

    /**
     * 统计等待下一次重试的通知，排除还未尝试发送的待投递记录。
     *
     * @return 重试次数大于零的待投递消息数
     */
    @Select("SELECT COUNT(*) FROM rule_publish_outbox WHERE delivery_status = 'PENDING' AND retry_count > 0")
    long countPendingRetries();

    /**
     * 读取仍待投递或正在发送的最早通知，供计算队列积压时间。
     *
     * @return 最早创建时刻，没有活动消息时为空
     */
    @Select("SELECT MIN(create_time) FROM rule_publish_outbox WHERE delivery_status IN ('PENDING','DELIVERING')")
    java.time.LocalDateTime oldestActiveTime();
}
