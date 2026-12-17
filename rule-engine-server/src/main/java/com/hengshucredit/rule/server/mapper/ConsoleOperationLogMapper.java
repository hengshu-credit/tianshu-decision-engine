package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.ConsoleOperationLog;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.apache.ibatis.annotations.Param;
import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import java.time.LocalDateTime;

/** 管理控制台操作日志。连续操作合并使用账户行锁，列表和详情查询仍受常规数据权限约束。 */
@Mapper
public interface ConsoleOperationLogMapper extends BaseMapper<ConsoleOperationLog> {
    /**
     * 在追加事务中插入或锁定该账户的串行化记录，跨实例合并操作区间前先取得此锁。
     *
     * @param userId 控制台账户主键
     */
    @Insert("INSERT INTO console_operation_log_lock(user_id) VALUES(#{userId}) "
            + "ON DUPLICATE KEY UPDATE user_id=console_operation_log_lock.user_id")
    void lockAppend(@Param("userId") Long userId);

    // 仅供可信审计写入链路使用；必须显式约束账户。列表和详情仍使用正常权限过滤。
    /**
     * 可信审计写入链路持锁后读取该账户最新一条操作，以判断是否能合并。
     *
     * @param userId 控制台账户主键
     * @return 按主键倒序取出的首条记录，尚无操作时为空
     */
    @InterceptorIgnore(dataPermission = "true")
    @Select("""
            SELECT id,user_id,username,module,action,request_method,request_path,page_path,
                   target_type,target_id,target_name,target_version,outcome,result_code,
                   change_summary,client_ip,browser_headers_json,duration_ms,create_time,leave_time
            FROM console_operation_log WHERE user_id=#{userId} ORDER BY id DESC LIMIT 1
            """)
    ConsoleOperationLog latestForAppend(@Param("userId") Long userId);

    /**
     * 同时校验日志与账户主键，沿用最早进入时间、最晚完成时间并累加耗时。
     *
     * @param id 待合并的日志主键
     * @param userId 当前操作所属账户主键
     * @param enterTime 本次操作进入时间
     * @param leaveTime 本次操作完成时间
     * @param durationMs 本次增加的耗时，单位为毫秒
     * @return 实际受影响行数，归属不符时为 0
     */
    @InterceptorIgnore(dataPermission = "true")
    @Update("""
            UPDATE console_operation_log
            SET create_time=LEAST(create_time,#{enterTime}),
                leave_time=GREATEST(COALESCE(leave_time,create_time),#{leaveTime}),
                duration_ms=COALESCE(duration_ms,0)+#{durationMs}
            WHERE id=#{id} AND user_id=#{userId}
            """)
    int extendForAppend(@Param("id") Long id, @Param("userId") Long userId,
                        @Param("enterTime") LocalDateTime enterTime,
                        @Param("leaveTime") LocalDateTime leaveTime,
                        @Param("durationMs") Long durationMs);
}
