package com.hengshucredit.rule.server.mapper;

import com.hengshucredit.rule.model.entity.RuleModel;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/** 管理模型元数据和原件引用。恢复历史内容时同时核对模型与版本主键，防止跨模型写入。 */
@Mapper
public interface RuleModelMapper extends BaseMapper<RuleModel> {
    /**
     * 将属于当前模型的指定快照原件引用恢复到主记录，仅替换模型内容列。
     *
     * @param modelId 模型主键
     * @param versionId 属于目标模型的历史快照主键
     * @return 实际更新行数，模型与快照不匹配时为 0
     */
    @org.apache.ibatis.annotations.Update("UPDATE rule_model m JOIN rule_model_version v ON v.id=#{versionId} AND v.model_id=m.id SET m.model_content=v.model_content WHERE m.id=#{modelId}")
    int restoreVersionContent(@org.apache.ibatis.annotations.Param("modelId") Long modelId,
                              @org.apache.ibatis.annotations.Param("versionId") Long versionId);
}
