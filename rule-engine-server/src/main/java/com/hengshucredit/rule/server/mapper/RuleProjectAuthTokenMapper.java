package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleProjectAuthToken;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;

/** 管理临时令牌的签发、到期和撤销记录，按令牌主键单独更新最近使用时间。 */
@Mapper
public interface RuleProjectAuthTokenMapper extends BaseMapper<RuleProjectAuthToken> {
    /**
     * 认证通过后仅更新指定令牌的最近使用时间，保留原有效期和撤销状态。
     *
     * @param id 令牌记录主键
     * @param lastUsedTime 本次使用令牌的时间
     * @return 更新影响的行数
     */
    @Update("UPDATE rule_project_auth_token SET last_used_time = #{lastUsedTime} WHERE id = #{id}")
    int updateLastUsedTime(@Param("id") Long id, @Param("lastUsedTime") LocalDateTime lastUsedTime);
}
