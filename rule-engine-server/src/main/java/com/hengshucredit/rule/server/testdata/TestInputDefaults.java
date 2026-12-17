package com.hengshucredit.rule.server.testdata;

import com.hengshucredit.rule.server.security.ConsoleResourceAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 管理规则和变量的默认测试输入，其他类型继续从各自已有配置读取样例。 */
@Service
@RequiredArgsConstructor
public class TestInputDefaults {
    private final JdbcTemplate jdbc;
    private final ConsoleResourceAccess access;

    /**
     * 依据资源真实归属确定测试输入对应的项目。
     *
     * @param type 默认测试输入所属资源类别
     * @param owner 测试用例所属资源主键
     * @return 资源所属项目主键，全局资源可为空
     */
    public Long ownerProject(String type,long owner) {
        return access.projectForResource(type.toUpperCase(java.util.Locale.ROOT),owner);
    }

    /**
     * 校验查看权限后读取规则或变量的默认参数。
     *
     * @param type 默认测试输入所属资源类别
     * @param owner 测试用例所属资源主键
     * @return 原始 JSON 文本，其他类型返回空
     */
    public String read(String type,long owner) {
        if (!"RULE".equalsIgnoreCase(type) && !"VARIABLE".equalsIgnoreCase(type)) return null;
        var resource = TestResource.valueOf(type.toUpperCase(java.util.Locale.ROOT));
        access.require(resource.accessType,owner,"view");
        return jdbc.queryForObject("SELECT test_input_json FROM "+resource.table+" WHERE id=?",String.class,owner);
    }

    /**
     * 校验编辑权限和 JSON 对象结构后更新仍有效的资源，拒绝超过长度限制的参数。
     *
     * @param type 默认测试输入所属资源类别
     * @param owner 测试用例所属资源主键
     * @param json 最多1048576个字符的测试输入JSON
     */
    @Transactional
    public void save(TestResource type,long owner,String json) {
        if (type != TestResource.RULE && type != TestResource.VARIABLE) throw new IllegalArgumentException("该资源使用原配置保存样例");
        access.require(type.accessType,owner,"edit");
        if (json == null || json.length()>1048576 || !MockRule.parse(json).isObject()) throw new IllegalArgumentException("测试参数须为 JSON 对象且长度不能超过 1M");
        if (jdbc.update("UPDATE "+type.table+" SET test_input_json=? WHERE id=? AND status>=0",json,owner)==0)
            throw new IllegalArgumentException("资源已删除");
    }
}
