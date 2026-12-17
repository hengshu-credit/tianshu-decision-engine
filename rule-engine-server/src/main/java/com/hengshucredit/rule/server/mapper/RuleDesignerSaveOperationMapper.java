package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleDesignerSaveOperation;
import org.apache.ibatis.annotations.Mapper;

/** 记录设计器保存请求的摘要和首次响应，重复请求按规则与请求标识核对。 */
@Mapper
public interface RuleDesignerSaveOperationMapper extends BaseMapper<RuleDesignerSaveOperation> {
}
