package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleAuthInstitution;
import org.apache.ibatis.annotations.Mapper;

/** 管理调用机构的基本信息和启用状态，同一机构下的多项凭据共用机构主键。 */
@Mapper
public interface RuleAuthInstitutionMapper extends BaseMapper<RuleAuthInstitution> {}
