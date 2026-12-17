package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.ConsoleUser;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import java.time.LocalDateTime;
import java.util.List;

/** 管理控制台账户身份。初始化、登录序号签发与超管恢复共用安全锁，权限版本用于识别过期会话。 */
@Mapper
public interface ConsoleUserMapper extends BaseMapper<ConsoleUser> {
    /**
     * 校验账户启用状态、归档状态及权限版本后读取密码校验值。
     *
     * @param id 控制台账户主键
     * @param version 登录流程先前读取的权限版本
     * @return 当前登录密码摘要，账户已变化或不可登录时为空
     */
    @Select("""
            SELECT password_hash FROM console_user WHERE id=#{id} AND status=1 AND merged_into_user_id IS NULL
              AND (registration_status IS NULL OR registration_status='ACTIVE')
              AND permission_version=#{version}
            """)
    String activeLoginHash(@Param("id") Long id, @Param("version") Long version);

    /**
     * 记录一次登录活动。并发回写取较晚时刻，避免旧请求覆盖最近登录时间。
     *
     * @param id 控制台账户主键
     * @param time 本次成功登录的时间
     */
    @Insert("""
            INSERT INTO console_user_login_activity(user_id,last_login_time) VALUES(#{id},#{time})
            ON DUPLICATE KEY UPDATE last_login_time=GREATEST(last_login_time,#{time})
            """)
    void recordLoginTime(@Param("id") Long id, @Param("time") LocalDateTime time);

    /**
     * 为登录流程读取系统访问设置。
     *
     * @return 访问设置的配置 JSON，未配置时可为空
     */
    @Select("SELECT config_json FROM rule_system_setting WHERE id=3")
    String accessSettingsJson();

    // 在登录事务的账户安全锁内递增序号，同一次成功登录只签发一个序号。
    /**
     * 在持有账户安全锁的事务内为本次登录递增序号，单会话模式同时提高有效序号下限。
     *
     * @param id 控制台账户主键
     * @param single 是否使先前签发的会话失效
     */
    @Insert("""
            INSERT INTO console_user_session_state(user_id, latest_sequence, minimum_sequence)
            VALUES(#{id}, 1, CASE WHEN #{single} THEN 1 ELSE 0 END)
            ON DUPLICATE KEY UPDATE
              minimum_sequence=CASE WHEN #{single} THEN latest_sequence+1 ELSE minimum_sequence END,
              latest_sequence=latest_sequence+1
            """)
    void advanceLoginSequence(@Param("id") Long id, @Param("single") boolean single);

    /**
     * 账户的登录序号范围。无历史状态的兼容调用可使用 LEGACY。
     *
     * @param latestSequence 最近一次成功登录签发的序号
     * @param minimumSequence 仍可接受的最小会话序号
     */
    record SessionRange(long latestSequence, long minimumSequence) {
        public static final SessionRange LEGACY = new SessionRange(0, 0);
    }

    /**
     * 校验登录会话时读取该账户允许的序号区间。
     *
     * @param id 控制台账户主键
     * @return 最新序号与下限，尚无状态行时为空
     */
    @Select("SELECT latest_sequence, minimum_sequence FROM console_user_session_state WHERE user_id=#{id}")
    SessionRange sessionRange(Long id);

    /**
     * 账户管理列表附加的登录和 SFTP 状态，关联记录缺失时对应属性可为空。
     *
     * @param userId 账户主键
     * @param lastLoginTime 最近成功登录的时刻
     * @param sftpAuthMode 已配置的 SFTP 认证方式
     */
    record AccountState(Long userId, LocalDateTime lastLoginTime, String sftpAuthMode) {}

    /**
     * 批量关联登录活动和 SFTP 账户，补充账户列表的运行状态。
     *
     * @param ids 当前页非空账户主键列表
     * @return 各已存在账户的登录时间及 SFTP 认证方式
     */
    @Select("""
            <script>SELECT u.id AS user_id, a.last_login_time, s.auth_mode AS sftp_auth_mode FROM console_user u
            LEFT JOIN console_user_login_activity a ON a.user_id=u.id
            LEFT JOIN engine_sftp_account s ON s.account_id=u.id WHERE u.id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach></script>
            """)
    List<AccountState> accountStates(@Param("ids") List<Long> ids);

    /**
     * 在调用方事务内锁定账户安全控制行，串行处理首次初始化和敏感账户变更。
     *
     * @return 锁定的控制行主键，控制行缺失时为空
     */
    @Select("SELECT id FROM console_security_lock WHERE id = 1 FOR UPDATE")
    Integer lockSecurity();

    /**
     * 检查控制台是否已完成首次初始化。
     *
     * @return 首次初始化时间，未完成时为空
     */
    @Select("SELECT initialized_at FROM console_security_lock WHERE id = 1")
    java.time.LocalDateTime initializedAt();

    /**
     * 查询安全控制行登记的唯一超管。
     *
     * @return 主账户 ID，初始化前可为空
     */
    @Select("SELECT administrator_user_id FROM console_security_lock WHERE id = 1")
    Long administratorUserId();

    /**
     * 仅在初始化时间为空时登记超管并写入数据库当前时间。
     *
     * @param userId 已创建的唯一超管账户主键
     * @return 首次登记返回 1，已初始化或控制行缺失时返回 0
     */
    @org.apache.ibatis.annotations.Update("UPDATE console_security_lock SET initialized_at=CURRENT_TIMESTAMP, administrator_user_id=#{userId} WHERE id=1 AND initialized_at IS NULL")
    int completeInitialization(@org.apache.ibatis.annotations.Param("userId") Long userId);

    /**
     * 以主账户的业务操作人标识查找本人及已合并账户的历史标识。
     *
     * @param actor 未归档主账户的操作人标识，旧数据可为登录名
     * @return 兼容历史申请人和操作人记录的名称列表
     */
    @Select("""
            SELECT COALESCE(related_user.operator_name,related_user.username) FROM console_user canonical_user
            JOIN console_user related_user ON related_user.id=canonical_user.id OR related_user.merged_into_user_id=canonical_user.id
            WHERE COALESCE(canonical_user.operator_name,canonical_user.username)=#{actor} AND canonical_user.merged_into_user_id IS NULL
            """)
    java.util.List<String> operatorNames(@org.apache.ibatis.annotations.Param("actor") String actor);
}
