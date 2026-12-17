package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleListRecord;
import org.apache.ibatis.annotations.Mapper;

/** 读写名单库中的当前记录，匹配时结合名单库主键、内容类型、有效期和启用状态筛选。 */
@Mapper
public interface RuleListRecordMapper extends BaseMapper<RuleListRecord> {
}
