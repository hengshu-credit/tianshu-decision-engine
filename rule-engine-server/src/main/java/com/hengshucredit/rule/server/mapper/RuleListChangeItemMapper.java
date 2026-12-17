package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleListChangeItem;
import org.apache.ibatis.annotations.Mapper;

/** 按批次保存名单变更行，记录来源行号、目标记录基线及校验结论，供审批通过后复核。 */
@Mapper
public interface RuleListChangeItemMapper
        extends BaseMapper<RuleListChangeItem> {
}
