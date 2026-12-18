package com.hengshucredit.rule.server.service;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.hengshucredit.rule.server.mapper.RuleModelMapper;
import com.hengshucredit.rule.server.sql.TestSchemaTables;
import org.junit.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.UUID;

import static org.junit.Assert.assertEquals;

public class PythonModelCategoryTest {
    @Test
    public void legacyPackagesBelongOnlyToPythonBeforePagination() throws Exception {
        var source = new DriverManagerDataSource(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        var db = new JdbcTemplate(source);
        TestSchemaTables.create(db, List.of("rule_model_input_field", "rule_model_output_field"));
        db.update("INSERT INTO rule_model(id,scope,model_code,model_name,model_type,model_format,status) VALUES "
                + "(1,'GLOBAL','legacy','旧包','ML','PYTHON_PACKAGE',1),"
                + "(2,'GLOBAL','pmml','通用','ML','PMML',1),"
                + "(3,'GLOBAL','custom','自选分类','LR','PYTHON_PACKAGE',1),"
                + "(4,'GLOBAL','new','新包','PYTHON','PYTHON_PACKAGE',1),"
                + "(5,'GLOBAL','deleted','已删除','PYTHON','PYTHON_PACKAGE',-1)");
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(source);
        var config = new MybatisConfiguration();
        var interceptor = new MybatisPlusInterceptor();
        interceptor.addInnerInterceptor(new PaginationInnerInterceptor(DbType.MYSQL));
        config.addInterceptor(interceptor);
        factory.setConfiguration(config);
        var sessions = new SqlSessionTemplate(factory.getObject());
        config.addMapper(RuleModelMapper.class);
        var service = new RuleModelService();
        ReflectionTestUtils.setField(service, "modelMapper", sessions.getMapper(RuleModelMapper.class));

        var python = service.pageList(2, 2, null, null, "PYTHON", null, null, null, null, null);
        assertEquals(3, python.getTotal());
        assertEquals("legacy", python.getRecords().get(0).getModelCode());
        assertEquals("PYTHON", python.getRecords().get(0).getModelType());
        var ml = service.pageList(1, 10, null, null, "ML", null, null, null, null, null);
        assertEquals(1, ml.getTotal());
        assertEquals("pmml", ml.getRecords().get(0).getModelCode());
        assertEquals(0, service.pageList(1, 10, null, null, "LR", null, null, null, null, null).getTotal());
        assertEquals(0, service.pageList(1, 10, null, null, "PYTHON", "ONNX", null, null, null, null).getTotal());
        assertEquals("ML", db.queryForObject("SELECT model_type FROM rule_model WHERE id=1", String.class));
    }
}
