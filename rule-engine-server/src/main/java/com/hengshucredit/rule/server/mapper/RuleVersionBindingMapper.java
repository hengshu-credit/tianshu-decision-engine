package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleVersionBinding;
import org.apache.ibatis.annotations.Mapper;

/** 按规则和业务版本号维护当前发布快照指针，覆盖时校验并递增绑定代次。 */
@Mapper
public interface RuleVersionBindingMapper extends BaseMapper<RuleVersionBinding> { }
