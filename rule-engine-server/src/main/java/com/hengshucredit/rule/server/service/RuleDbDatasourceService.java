package com.hengshucredit.rule.server.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hengshucredit.rule.model.entity.RuleDbDatasource;
import com.hengshucredit.rule.server.mapper.RuleDbDatasourceMapper;
import com.hengshucredit.rule.server.mapper.RuleProjectMapper;
import org.springframework.stereotype.Service;

import jakarta.annotation.Resource;
import java.util.List;
import java.util.Map;

/** 维护外部数据库数据源设置和连接池。管理端只展示凭据是否已配置，试连时区分保留、替换与显式清除。 */
@Service
public class RuleDbDatasourceService extends ServiceImpl<RuleDbDatasourceMapper, RuleDbDatasource> {

    @Resource
    private RuleProjectMapper projectMapper;

    @Resource
    private DBConnectPools dbConnectPools;

    @Resource
    private ProjectFilterService projectFilterService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.hengshucredit.rule.server.governance.DatasourceDraftCredentials draftCredentials;

    /**
     * 分页检索数据库连接配置，补充项目名称并移除敏感原值。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录条数
     * @param scope 全局或项目作用域
     * @param projectId 当前业务所属项目主键
     * @param projectCode 项目编码
     * @param projectName 项目名称筛选值
     * @param datasourceCode 数据源编码筛选值
     * @param datasourceName 数据源名称筛选值
     * @param dbType 数据库类型
     * @param status 当前操作关注的状态
     * @return 带凭据状态标记的可见数据源页
     */
    public IPage<RuleDbDatasource> pageList(int pageNum, int pageSize, String scope, Long projectId,
                                            String projectCode, String projectName,
                                            String datasourceCode, String datasourceName, String dbType,
                                            Integer status) {
        ProjectFilterService.ProjectMatches projectMatches = projectFilterService.resolve(projectCode, projectName);
        if (projectMatches.isActive() && projectMatches.isEmpty()) {
            return new Page<>(pageNum, pageSize);
        }
        LambdaQueryWrapper<RuleDbDatasource> wrapper = new LambdaQueryWrapper<>();
        wrapper.ne(RuleDbDatasource::getStatus, -1);
        if (hasText(scope)) {
            wrapper.eq(RuleDbDatasource::getScope, scope);
        }
        if (projectId != null && projectId > 0) {
            wrapper.eq(RuleDbDatasource::getProjectId, projectId);
        }
        if (projectMatches.isActive()) {
            wrapper.in(RuleDbDatasource::getProjectId, projectMatches.getProjectIds());
        }
        if (hasText(datasourceCode)) {
            wrapper.like(RuleDbDatasource::getDatasourceCode, datasourceCode);
        }
        if (hasText(datasourceName)) {
            wrapper.like(RuleDbDatasource::getDatasourceName, datasourceName);
        }
        if (hasText(dbType)) {
            wrapper.eq(RuleDbDatasource::getDbType, dbType);
        }
        if (status != null) {
            wrapper.eq(RuleDbDatasource::getStatus, status);
        }
        wrapper.orderByDesc(RuleDbDatasource::getCreateTime);
        IPage<RuleDbDatasource> page = page(new Page<>(pageNum, pageSize), wrapper);
        fillProjectName(page.getRecords());
        hideSecrets(page.getRecords());
        return page;
    }

    /**
     * 在保存前校验连接配置并补齐默认驱动和连接池参数。
     *
     * @param datasource 本次操作所在的数据源配置
     */
    public void saveWithDefaults(RuleDbDatasource datasource) {
        fillDefaults(datasource);
        save(datasource);
    }

    /**
     * 读取单条数据源，补充项目名称并隐藏凭据。
     *
     * @param id 数据库数据源主键
     * @return 可供编辑的脱敏配置，未找到时为空
     */
    public RuleDbDatasource getDetail(Long id) {
        RuleDbDatasource datasource = getById(id);
        if (datasource != null) {
            fillProjectName(java.util.Collections.singletonList(datasource));
            hideSecrets(java.util.Collections.singletonList(datasource));
        }
        return datasource;
    }

    /**
     * 更新持久化配置后刷新对应的连接池，后续请求采用新参数。
     *
     * @param datasource 本次操作所在的数据源配置
     */
    public void updateWithDefaults(RuleDbDatasource datasource) {
        fillDefaults(datasource);
        updateById(datasource);
        dbConnectPools.refresh(datasource.getId());
    }

    /**
     * 删除数据源并刷新连接池，停止复用旧配置。
     *
     * @param id 数据库数据源主键
     */
    public void deleteDatasource(Long id) {
        removeById(id);
        dbConnectPools.refresh(id);
    }

    /**
     * 使用已保存的真实凭据测试连接，数据源不存在或连接失败时抛出异常。
     *
     * @param id 数据库数据源主键
     * @throws Exception 建立数据库测试连接失败
     */
    public void testConnection(Long id) throws Exception {
        RuleDbDatasource datasource = getById(id);
        if (datasource == null) {
            throw new IllegalArgumentException("数据库数据源不存在");
        }
        dbConnectPools.testConnection(datasource);
    }

    /**
     * 在配置副本上结合草稿和已存凭据执行试连，显式清除的项不再从旧配置补回。
     *
     * @param datasource 本次操作所在的数据源配置
     * @throws Exception 建立数据库测试连接失败
     */
    public void testConnection(RuleDbDatasource datasource) throws Exception {
        var cleared = com.hengshucredit.rule.server.governance.CredentialChanges.clearFields(
                datasource.getClearCredentials(), com.hengshucredit.rule.server.governance.CredentialChanges.DATABASE_FIELDS,
                new org.springframework.beans.BeanWrapperImpl(datasource)::getPropertyValue);
        RuleDbDatasource trial = new RuleDbDatasource();
        org.springframework.beans.BeanUtils.copyProperties(datasource, trial);
        if (trial.getId() != null) {
            RuleDbDatasource stored = getById(trial.getId());
            if (stored == null) throw new IllegalArgumentException("数据库数据源不存在");
            Map<String, Object> draft = draftCredentials == null ? Map.of() : draftCredentials.load("DATABASE", trial.getId());
            if (!hasText(trial.getPassword())) trial.setPassword((String) draft.getOrDefault("password", stored.getPassword()));
            if (!hasText(trial.getSshPassword())) trial.setSshPassword((String) draft.getOrDefault("sshPassword", stored.getSshPassword()));
            if (!hasText(trial.getSshPrivateKey())) trial.setSshPrivateKey((String) draft.getOrDefault("sshPrivateKey", stored.getSshPrivateKey()));
            if (!hasText(trial.getSshPassphrase())) trial.setSshPassphrase((String) draft.getOrDefault("sshPassphrase", stored.getSshPassphrase()));
        }
        var trialProperties = new org.springframework.beans.BeanWrapperImpl(trial);
        cleared.forEach(field -> trialProperties.setPropertyValue(field, ""));
        fillDefaults(trial);
        dbConnectPools.testConnection(trial);
    }

    /**
     * 记录各凭据字段的配置状态并在返回前清除敏感原文。
     *
     * @param list 当前待展示的数据源记录
     */
    private void hideSecrets(List<RuleDbDatasource> list) {
        list.forEach(item -> {
            item.setConfiguredSecrets(Map.of("password", hasText(item.getPassword()),
                    "sshPassword", hasText(item.getSshPassword()), "sshPrivateKey", hasText(item.getSshPrivateKey()),
                    "sshPassphrase", hasText(item.getSshPassphrase())));
            item.setPassword(null);
            item.setSshPassword(null);
            item.setSshPrivateKey(null);
            item.setSshPassphrase(null);
        });
    }

    /**
     * 检查数据库类型和连接模式，补齐 JDBC 参数、驱动及连接池默认设置。
     *
     * @param datasource 本次操作所在的数据源配置
     */
    private void fillDefaults(RuleDbDatasource datasource) {
        if (!hasText(datasource.getScope())) {
            datasource.setScope(RuleVariableService.SCOPE_PROJECT);
        }
        if (RuleVariableService.SCOPE_GLOBAL.equals(datasource.getScope())) {
            datasource.setProjectId(0L);
        }
        if (datasource.getProjectId() == null) {
            datasource.setProjectId(0L);
        }
        if (!hasText(datasource.getDbType())) {
            datasource.setDbType("MYSQL");
        }
        if (!hasText(datasource.getConnectionMode())) {
            datasource.setConnectionMode("DIRECT");
        }
        if (!hasText(datasource.getDriverClassName())) {
            datasource.setDriverClassName(defaultDriver(datasource.getDbType()));
        }
        if (datasource.getPort() == null || datasource.getPort() <= 0) {
            datasource.setPort(DBConnectPools.defaultPort(datasource));
        }
        if (!hasText(datasource.getJdbcUrl())) {
            String jdbcUrl = DBConnectPools.buildJdbcUrl(datasource);
            if (hasText(jdbcUrl)) {
                datasource.setJdbcUrl(jdbcUrl);
            }
        }
        if (datasource.getMaxPoolSize() == null) {
            datasource.setMaxPoolSize(5);
        }
        if (datasource.getMinIdle() == null) {
            datasource.setMinIdle(1);
        }
        if (datasource.getConnectionTimeoutMs() == null) {
            datasource.setConnectionTimeoutMs(3000);
        }
        if (datasource.getIdleTimeoutMs() == null) {
            datasource.setIdleTimeoutMs(600000);
        }
        if (!hasText(datasource.getValidationQuery())) {
            datasource.setValidationQuery("SELECT 1");
        }
        if (datasource.getSshPort() == null || datasource.getSshPort() <= 0) {
            datasource.setSshPort(22);
        }
        if (datasource.getSshTimeoutMs() == null || datasource.getSshTimeoutMs() <= 0) {
            datasource.setSshTimeoutMs(10000);
        }
        if (datasource.getStatus() == null) {
            datasource.setStatus(1);
        }
    }

    /**
     * 根据数据库类型选择默认 JDBC 驱动。
     *
     * @param dbType 数据库类型
     * @return 相应的驱动类全限定名，未知类型按缺省配置处理
     */
    private String defaultDriver(String dbType) {
        if ("POSTGRESQL".equalsIgnoreCase(dbType)) {
            return "org.postgresql.Driver";
        }
        if ("ORACLE".equalsIgnoreCase(dbType)) {
            return "oracle.jdbc.OracleDriver";
        }
        if ("SQLSERVER".equalsIgnoreCase(dbType)) {
            return "com.microsoft.sqlserver.jdbc.SQLServerDriver";
        }
        return "com.mysql.cj.jdbc.Driver";
    }

    /**
     * 根据项目主键补充返回记录的所属项目名称。
     *
     * @param list 当前待展示的数据源记录
     */
    private void fillProjectName(List<RuleDbDatasource> list) {
        ProjectDisplaySupport.fill(list, RuleDbDatasource::getProjectId, projectMapper, (row, project) -> {
            row.setProjectName(project == null ? null : project.getProjectName());
        });
    }

    /**
     * 判断连接属性是否实际填写。
     *
     * @param value 连接参数或凭据文本
     * @return 文本包含非空白字符时为 true
     */
    private boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }
}
