package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.ConsoleUserPreference;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** 按账户主键和偏好键维护单项配置。写入时由唯一键决定新增还是覆盖。 */
@Mapper
public interface ConsoleUserPreferenceMapper
        extends BaseMapper<ConsoleUserPreference> {

    /**
     * 加载指定账户的一项偏好。
     *
     * @param userId 控制台账户主键
     * @param preferenceKey 标识主题等偏好项的配置键
     * @return 保存的配置文本，未设置时为空
     */
    @Select("SELECT preference_value "
            + "FROM console_user_preference "
            + "WHERE user_id = #{userId} AND preference_key = #{preferenceKey} "
            + "LIMIT 1")
    String findValue(@Param("userId") Long userId,
                     @Param("preferenceKey") String preferenceKey);

    /**
     * 新增偏好或替换已有值，更新时保留原创建人。
     *
     * @param userId 控制台账户主键
     * @param preferenceKey 标识主题等偏好项的配置键
     * @param preferenceValue 待保存的配置 JSON
     * @param operator 本次写入的操作人
     * @return 数据库报告的插入或更新影响行数
     */
    @Insert("INSERT INTO console_user_preference "
            + "(user_id, preference_key, preference_value, create_by, update_by) "
            + "VALUES (#{userId}, #{preferenceKey}, #{preferenceValue}, "
            + "#{operator}, #{operator}) "
            + "ON DUPLICATE KEY UPDATE "
            + "preference_value = VALUES(preference_value), "
            + "update_by = VALUES(update_by), update_time = CURRENT_TIMESTAMP")
    int upsertValue(@Param("userId") Long userId,
                    @Param("preferenceKey") String preferenceKey,
                    @Param("preferenceValue") String preferenceValue,
                    @Param("operator") String operator);

    /**
     * 移除单项偏好，使后续读取可回到默认配置。
     *
     * @param userId 控制台账户主键
     * @param preferenceKey 标识主题等偏好项的配置键
     * @return 已删除记录数，没有该偏好时为 0
     */
    @Delete("DELETE FROM console_user_preference "
            + "WHERE user_id = #{userId} AND preference_key = #{preferenceKey}")
    int deleteValue(@Param("userId") Long userId,
                    @Param("preferenceKey") String preferenceKey);
}
