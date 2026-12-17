package com.hengshucredit.rule.server.mapper;

import com.hengshucredit.rule.model.entity.RuleDefinitionContent;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/** 维护规则工作区模型与最近编译结果，批量检查变化时可仅查询模型原文摘要。 */
@Mapper
public interface RuleDefinitionContentMapper extends BaseMapper<RuleDefinitionContent> {
    /**
     * 单份工作区模型的摘要，供比较设计内容是否变化。
     *
     * @param definitionId 所属规则定义主键
     * @param digest 模型 JSON 原文的 SHA-256 摘要
     */
    record ModelDigest(Long definitionId, String digest) {}

    /**
     * 在数据库按规则定义主键批量计算模型摘要，避免传输整份画布。
     *
     * @param ids 非空的规则定义主键列表
     * @return 查到的规则及其模型摘要
     */
    @Select("""
            <script>
            SELECT definition_id, SHA2(model_json,256) AS digest FROM rule_definition_content
            WHERE definition_id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    List<ModelDigest> modelDigests(@Param("ids") List<Long> ids);
}
