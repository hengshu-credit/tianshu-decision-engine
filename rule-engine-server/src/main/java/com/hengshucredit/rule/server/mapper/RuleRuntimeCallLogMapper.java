package com.hengshucredit.rule.server.mapper;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Constants;
import com.hengshucredit.rule.server.search.ElasticLogClient.Ref;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hengshucredit.rule.model.entity.RuleRuntimeCallLog;
import org.apache.ibatis.annotations.Mapper;

/** 管理外数、数据库、模型等调用日志，列表检索可仅提取数据库和搜索索引之间的定位信息。 */
@Mapper
public interface RuleRuntimeCallLogMapper extends BaseMapper<RuleRuntimeCallLog> {
    /**
     * 对符合条件的运行调用日志分页提取搜索定位字段，避免加载大报文。
     *
     * @param page 分页请求，包含页码和每页条数
     * @param wrapper 由服务端构造的查询条件，含授权范围和业务筛选
     * @return 含日志主键、创建时间和搜索修订号的引用页
     */
    @Select("SELECT id,create_time AS time,es_revision AS revision FROM rule_runtime_call_log ${ew.customSqlSegment}")
    IPage<Ref> selectSearchPage(
            IPage<?> page,
            @Param(Constants.WRAPPER)
            Wrapper<RuleRuntimeCallLog> wrapper);
}
