package com.hengshucredit.rule.server.mapper;

import com.hengshucredit.rule.model.entity.RuleDefinitionContent;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface RuleDefinitionContentMapper extends BaseMapper<RuleDefinitionContent> {
    record ModelDigest(Long definitionId, String digest) {}

    @Select("""
            <script>
            SELECT definition_id, SHA2(model_json,256) AS digest FROM rule_definition_content
            WHERE definition_id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    List<ModelDigest> modelDigests(@Param("ids") List<Long> ids);
}
