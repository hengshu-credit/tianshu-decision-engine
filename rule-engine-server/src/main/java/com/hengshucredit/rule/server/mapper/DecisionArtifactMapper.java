package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.DecisionArtifact;
import org.apache.ibatis.annotations.Mapper;

/** 按制品主键或摘要检索冻结决策内容，下载时读取压缩包，核验时区分内容摘要和包摘要。 */
@Mapper
public interface DecisionArtifactMapper extends BaseMapper<DecisionArtifact> {
}
