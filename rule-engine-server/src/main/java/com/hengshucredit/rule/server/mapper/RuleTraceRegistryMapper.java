package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleTraceRegistry;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** 按唯一追踪号登记资源及父调用关系，并提供事务内的加锁核验。 */
@Mapper
public interface RuleTraceRegistryMapper extends BaseMapper<RuleTraceRegistry> {
    /**
     * 读取并锁定指定追踪号的登记信息，供并发写入时确认资源归属。
     *
     * @param traceId 本次需要核验的唯一追踪号
     * @return 已登记的追踪信息，无记录时为空
     */
    @Select("SELECT * FROM rule_trace_registry WHERE trace_id = #{traceId} FOR UPDATE")
    RuleTraceRegistry selectForUpdate(@Param("traceId") String traceId);
}
