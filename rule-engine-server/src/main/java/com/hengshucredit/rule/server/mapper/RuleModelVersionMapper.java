package com.hengshucredit.rule.server.mapper;

import com.hengshucredit.rule.model.entity.RuleModelVersion;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Param;

/** 保存模型原件与依赖的冻结快照，按业务号和不可变版本序号区分历史内容。 */
@Mapper
public interface RuleModelVersionMapper extends BaseMapper<RuleModelVersion> {
    /**
     * 分配新业务号前查询模型使用过的最高版本，历史空值按快照版本计算。
     *
     * @param modelId 模型主键
     * @return 最高业务版本号，没有快照时为空
     */
    @Select("SELECT MAX(COALESCE(business_version, version)) FROM rule_model_version WHERE model_id=#{modelId}")
    Integer maxBusinessVersion(@Param("modelId") Long modelId);
}
