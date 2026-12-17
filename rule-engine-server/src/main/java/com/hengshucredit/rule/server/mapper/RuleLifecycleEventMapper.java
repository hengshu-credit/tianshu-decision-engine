package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleLifecycleEvent;
import org.apache.ibatis.annotations.Mapper;

/** 追加规则修订的状态变化事件，按修订主键回查操作人、请求来源与当时的内容摘要。 */
@Mapper
public interface RuleLifecycleEventMapper extends BaseMapper<RuleLifecycleEvent> {
}
