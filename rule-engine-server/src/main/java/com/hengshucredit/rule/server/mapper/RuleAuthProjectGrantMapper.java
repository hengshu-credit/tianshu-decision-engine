package com.hengshucredit.rule.server.mapper;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.Collection;
import java.util.List;

/** 管理指定项目模式下的凭据授权清单。鉴权时按已核验凭据的修订号读取同一版项目范围。 */
@Mapper
public interface RuleAuthProjectGrantMapper {
    /**
     * 一条凭据与项目的授权关系。按修订查询时，项目主键为空仍可表示凭据有效。
     *
     * @param authId 鉴权配置主键
     * @param projectId 获授权项目主键，左连接无匹配时为空
     */
    record Grant(long authId, Long projectId) {}

    /**
     * 读取单项凭据被显式授予的项目。
     *
     * @param id 长期鉴权配置主键
     * @return 按项目主键升序排列的授权清单
     */
    @Select("SELECT project_id FROM rule_auth_project_grant WHERE auth_id=#{id} ORDER BY project_id")
    List<Long> projects(long id);

    // A verified secret and the projects it authorizes must come from the same credential revision.
    // The left join distinguishes an empty selection after project deletion from a revoked/changed credential.
    /**
     * 只读取修订一致、启用且使用 SELECTED 模式的凭据，并左连接已授予的项目。
     *
     * @param id 长期鉴权配置主键
     * @param revision 验证凭据时取得的 SFTP 授权修订号
     * @return 无行表示凭据或修订不再匹配，项目主键为空表示清单为空
     */
    @Select("SELECT a.id AS auth_id,g.project_id FROM rule_project_auth a "
            + "LEFT JOIN rule_auth_project_grant g ON g.auth_id=a.id WHERE a.id=#{id} AND a.sftp_revision=#{revision} "
            + "AND a.status=1 AND a.project_access_mode='SELECTED'")
    List<Grant> atRevision(@Param("id") long id, @Param("revision") long revision);

    /**
     * 为凭据列表批量加载授权项目。
     *
     * @param ids 非空的鉴权配置主键集合
     * @return 按凭据及项目主键排序的授权关系
     */
    @Select("<script>SELECT auth_id,project_id FROM rule_auth_project_grant WHERE auth_id IN "
            + "<foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach>"
            + " ORDER BY auth_id,project_id</script>")
    List<Grant> forCredentials(@Param("ids") Collection<Long> ids);

    /**
     * 重设授权范围前删除该凭据的全部指定项目关联。
     *
     * @param id 长期鉴权配置主键
     */
    @Delete("DELETE FROM rule_auth_project_grant WHERE auth_id=#{id}")
    void clear(long id);

    /**
     * 批量插入指定项目授权，替换清单时应与清理操作处于同一事务。
     *
     * @param id 长期鉴权配置主键
     * @param projects 已核验的非空项目主键集合
     */
    @Insert("<script>INSERT INTO rule_auth_project_grant (auth_id,project_id) VALUES "
            + "<foreach collection='projects' item='project' separator=','>(#{id},#{project})</foreach></script>")
    void add(@Param("id") long id, @Param("projects") Collection<Long> projects);
}
