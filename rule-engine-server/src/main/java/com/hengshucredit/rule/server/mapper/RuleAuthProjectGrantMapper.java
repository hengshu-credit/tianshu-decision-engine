package com.hengshucredit.rule.server.mapper;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.Collection;
import java.util.List;

@Mapper
public interface RuleAuthProjectGrantMapper {
    record Grant(long authId, Long projectId) {}

    @Select("SELECT project_id FROM rule_auth_project_grant WHERE auth_id=#{id} ORDER BY project_id")
    List<Long> projects(long id);

    // A verified secret and the projects it authorizes must come from the same credential revision.
    // The left join distinguishes an empty selection after project deletion from a revoked/changed credential.
    @Select("SELECT a.id AS auth_id,g.project_id FROM rule_project_auth a "
            + "LEFT JOIN rule_auth_project_grant g ON g.auth_id=a.id WHERE a.id=#{id} AND a.sftp_revision=#{revision} "
            + "AND a.status=1 AND a.project_access_mode='SELECTED'")
    List<Grant> atRevision(@Param("id") long id, @Param("revision") long revision);

    @Select("<script>SELECT auth_id,project_id FROM rule_auth_project_grant WHERE auth_id IN "
            + "<foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach>"
            + " ORDER BY auth_id,project_id</script>")
    List<Grant> forCredentials(@Param("ids") Collection<Long> ids);

    @Delete("DELETE FROM rule_auth_project_grant WHERE auth_id=#{id}")
    void clear(long id);

    @Insert("<script>INSERT INTO rule_auth_project_grant (auth_id,project_id) VALUES "
            + "<foreach collection='projects' item='project' separator=','>(#{id},#{project})</foreach></script>")
    void add(@Param("id") long id, @Param("projects") Collection<Long> projects);
}
