package com.hengshucredit.rule.server.testdata;

import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.security.ConsoleDataPermissionHandler;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.security.ConsoleResourceAccess;
import org.junit.Before;
import org.junit.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.Set;
import java.util.UUID;

import static com.hengshucredit.rule.server.testdata.TestResource.VARIABLE;
import static org.junit.Assert.*;

/** 使用真实行级权限判断验证资源、用例、历史规则三者的归属。 */
public class TestDataCatalogTest {
    private JdbcTemplate jdbc;
    private TestDataCatalog catalog;
    private Set<String> permissions;

    @Before public void prepareCases() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:cases_"+UUID.randomUUID()
                +";MODE=MySQL;DB_CLOSE_DELAY=-1","sa",""));
        jdbc.execute("CREATE TABLE rule_project(id BIGINT,project_name VARCHAR(64))");
        jdbc.execute("CREATE TABLE rule_variable(id BIGINT PRIMARY KEY,scope VARCHAR(16),project_id BIGINT,status INT,"
                +"var_label VARCHAR(64),var_code VARCHAR(64),var_source VARCHAR(32),built_in INT,system_constant INT)");
        jdbc.update("INSERT INTO rule_variable VALUES (1,'PROJECT',22,1,'金额','Amount','INPUT',0,0),"
                +"(2,'PROJECT',23,1,'金额','Amount','DB',0,0),(3,'GLOBAL',0,1,'全局金额','Global','API',1,0),"
                +"(4,'PROJECT',22,-1,'已删金额','Deleted','DB',0,0),(5,'GLOBAL',0,1,'系统金额','System','INPUT',1,1)");
        jdbc.execute("CREATE TABLE rule_definition(id BIGINT PRIMARY KEY,scope VARCHAR(16),project_id BIGINT,status INT,"
                +"rule_name VARCHAR(64),rule_code VARCHAR(64),published_version INT,current_version INT)");
        jdbc.update("INSERT INTO rule_definition VALUES(11,'PROJECT',22,1,'主流程','Main',3,5),"
                +"(12,'PROJECT',23,1,'其他流程','Other',1,1),(13,'PROJECT',22,-1,'已删流程','Deleted',1,1)");
        jdbc.execute("CREATE TABLE rule_variable_test_case(id BIGINT AUTO_INCREMENT PRIMARY KEY,variable_id BIGINT,"
                +"case_name VARCHAR(128),case_code VARCHAR(64),params_json VARCHAR,expected_json VARCHAR,context_definition_id BIGINT)");
        jdbc.update("INSERT INTO rule_variable_test_case VALUES(8,1,'金额场景','Exact-Amount','{}',?,11)",
                "[{\"path\":[\"output\"],\"op\":\"eq\",\"value\":0}]");
        permissions = Set.of("variable:view","variable:edit","builtin-variable:view","builtin-variable:edit","rule:view");
        var projects = new ConsoleProjectAccess() {
            @Override public Scope current() { return new Scope(7L,Set.of(22L,23L),permissions); }
        };
        var policy = new ConsoleDataPermissionHandler(projects);
        catalog = new TestDataCatalog(jdbc,policy,new ConsoleResourceAccess(projects,policy,jdbc),projects);
    }

    @Test public void catalogScopesOwnersAndSearchesCaseCodesWithoutMixingResourceCodes() {
        assertEquals(1L,catalog.page(VARIABLE,false,"金额",1,"PROJECT",22L).get("total"));
        assertEquals(1L,catalog.page(VARIABLE,false,"金额",1,"GLOBAL",null).get("total"));
        assertEquals(1L,catalog.page(VARIABLE,true,"Exact-",1,null,22L).get("total"));
        assertEquals(0L,catalog.page(VARIABLE,true,"Exact-",1,null,23L).get("total"));
        assertEquals(1L,catalog.page(TestResource.RULE,false,"",1,"PROJECT",22L).get("total"));
        permissions = Set.of("variable:view");
        assertEquals(0L,catalog.page(VARIABLE,false,"",1,"GLOBAL",null).get("total"));
        assertEquals(0L,catalog.page(TestResource.RULE,false,"",1,"PROJECT",22L).get("total"));
    }

    @Test public void detailUsesBothKeysAndShowsContextLabelOnlyWithRuleAccess() {
        var row = catalog.detail(VARIABLE,1,8);
        assertEquals("主流程",row.contextRuleName());
        assertEquals("Main",row.contextRuleCode());
        assertThrows(IllegalArgumentException.class,()->catalog.detail(VARIABLE,2,8));
        permissions = Set.of("variable:view");
        assertNull(catalog.detail(VARIABLE,1,8).contextRuleName());
        assertThrows(ConsoleAccessDeniedException.class,()->catalog.removeCase(VARIABLE,1,8,row.versionToken()));
        assertThrows(ConsoleAccessDeniedException.class,()->catalog.detail(VARIABLE,3,8));
    }

    @Test public void historyBindingRejectsCrossProjectDeletedAndGlobalOwnersEvenWithBothProjectsVisible() {
        var row = catalog.detail(VARIABLE,1,8);
        assertThrows(IllegalArgumentException.class,()->catalog.saveCase(VARIABLE,2,null,row));
        assertThrows(IllegalArgumentException.class,()->catalog.saveCase(VARIABLE,3,null,row));
        assertThrows(IllegalArgumentException.class,()->catalog.saveCase(VARIABLE,4,null,row));
        jdbc.update("UPDATE rule_definition SET status=-1 WHERE id=11");
        assertThrows(IllegalArgumentException.class,()->catalog.saveCase(VARIABLE,1,8L,row));
        assertEquals(Integer.valueOf(1),jdbc.queryForObject("SELECT COUNT(*) FROM rule_variable_test_case",Integer.class));
    }

    @Test public void staleUpdateOrDeleteCannotOverwriteAnotherEditorsChanges() {
        var row = catalog.detail(VARIABLE,1,8);
        jdbc.update("UPDATE rule_variable_test_case SET case_name='新场景' WHERE id=8");
        assertThrows(IllegalArgumentException.class,()->catalog.saveCase(VARIABLE,1,8L,row));
        assertThrows(IllegalArgumentException.class,()->catalog.removeCase(VARIABLE,1,8,row.versionToken()));
        assertEquals("新场景",catalog.detail(VARIABLE,1,8).name());
    }
}
