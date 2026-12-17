package com.hengshucredit.rule.server.testdata;

import com.hengshucredit.rule.server.security.ConsoleDataPermissionHandler;
import com.hengshucredit.rule.server.security.ConsoleResourceAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.*;

/** 管理生成方法与可见字段的稳定主键关联，检查字段有效性、值类型及所属项目。 */
@Service
@RequiredArgsConstructor
public class MockFieldBindings {
    /** 为每类可绑定资源固定表名、关联列和对应的权限类型。 */
    enum Target {
        VARIABLE("rule_variable","variable_id","VARIABLE","var_code","var_type"),
        DATA_OBJECT_ROOT("rule_data_object","object_id","DATA_OBJECT_ROOT","object_code",null),
        DATA_OBJECT("rule_data_object_field","field_id","DATA_OBJECT_FIELD","var_code","var_type");
        final String table, column, permissionType, code, type;
        /**
         * 登记允许使用的查询列，避免由外部请求拼接表名。
         *
         * @param table 资源表名
         * @param column 绑定表中的资源主键列
         * @param permissionType 权限目录对应的资源类型
         * @param code 用于展示的资源编码列
         * @param type 字段类型列，缺失时按对象处理
         */
        Target(String table,String column,String permissionType,String code,String type) {
            this.table=table; this.column=column; this.permissionType=permissionType; this.code=code; this.type=type;
        }
    }
    private final JdbcTemplate jdbc;
    private final ConsoleResourceAccess access;
    private final ConsoleDataPermissionHandler policy;
    private final TestDataCatalog catalog;

    /**
     * 为指定目标连接字段表与绑定表并加入行级可见条件。
     *
     * @param t 变量、对象或对象字段的目标类别
     * @return 附带权限谓词的查询片段
     */
    private String from(Target t) {
        return " FROM rule_mock_field_binding b JOIN "+t.table+" r ON r.id=b."+t.column+" WHERE ("+policy.predicate(t.table,"r")+")";
    }
    /**
     * 按方法主键汇集当前账户可见的字段绑定。
     *
     * @param method 绑定的生成规则主键
     * @return 含引用类型、主键和展示编码的列表
     */
    List<Map<String,Object>> list(long method) {
        catalog.requireRule(method,"view");
        List<Map<String,Object>> result = new ArrayList<>();
        for (var t : Target.values()) result.addAll(jdbc.queryForList("SELECT '"+t+"' AS refType,r.id AS refId,r."+t.code+" AS code"
                +from(t)+" AND b.rule_id=? ORDER BY r.id", method));
        return result;
    }
    /**
     * 批量读取指定字段已有的可见绑定，供测试数据生成选取方法。
     *
     * @param t 变量、对象或对象字段的目标类别
     * @param ids 目标字段主键集合
     * @return 字段主键到生成规则主键的映射
     */
    Map<Long,Long> matches(Target t, Collection<Long> ids) {
        Map<Long,Long> result = new HashMap<>();
        if (!ids.isEmpty()) jdbc.query("SELECT r.id,b.rule_id"+from(t)+" AND r.id IN ("+String.join(",",Collections.nCopies(ids.size(),"?"))+")",
                rs -> {result.put(rs.getLong(1),rs.getLong(2));},ids.toArray());
        return result;
    }
    /**
     * 先核验规则和字段编辑权限，再解除指定绑定或锁定有效字段建立唯一关联。
     *
     * @param method 绑定的生成规则主键
     * @param t 变量、对象或对象字段的目标类别
     * @param id 目标字段主键
     * @param remove 是否解除现有绑定
     */
    @Transactional
    public void bind(long method, Target t, long id, boolean remove) {
        catalog.requireRule(method,"edit");
        access.require(t.permissionType,id,"edit");
        if (remove) {
            jdbc.update("DELETE FROM rule_mock_field_binding WHERE rule_id=? AND "+t.column+"=?",method,id);
            return;
        }
        var rows=jdbc.queryForList("SELECT "+(t.type==null ? "'OBJECT'" : t.type)+" FROM "+t.table
                +" WHERE id=? AND status=1"+(t==Target.VARIABLE ? " AND var_source='INPUT'" : "")+" FOR UPDATE",String.class,id);
        if (rows.isEmpty() || !catalog.compatible(method,rows.get(0),access.projectForResource(t.permissionType,id))) throw new IllegalArgumentException("请选择与生成方法类型相同的有效输入字段");
        var existing=jdbc.queryForList("SELECT rule_id FROM rule_mock_field_binding WHERE "+t.column+"=?",Long.class,id);
        if (existing.contains(method)) return;
        if (!existing.isEmpty()) throw new IllegalArgumentException("该字段已关联其他方法，请先解除原关联");
        jdbc.update("INSERT INTO rule_mock_field_binding (rule_id,"+t.column+") VALUES (?,?)",method,id);
    }
}
