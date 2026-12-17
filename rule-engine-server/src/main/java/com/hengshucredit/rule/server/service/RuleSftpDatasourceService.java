package com.hengshucredit.rule.server.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hengshucredit.rule.model.entity.RuleSftpDatasource;
import com.hengshucredit.rule.server.mapper.RuleProjectMapper;
import com.hengshucredit.rule.server.mapper.RuleSftpDatasourceMapper;
import org.springframework.stereotype.Service;

import jakarta.annotation.Resource;
import java.util.List;
import java.util.Map;

/** 维护外部 SFTP 数据源、连接参数与测试，返回给控制台前隐藏凭据，配置变动后刷新连接池及文件缓存。 */
@Service
public class RuleSftpDatasourceService extends ServiceImpl<RuleSftpDatasourceMapper, RuleSftpDatasource> {
    @Resource private RuleProjectMapper projectMapper;
    @Resource private com.hengshucredit.rule.server.security.ConsoleResourceAccess resourceAccess;
    @Resource private com.hengshucredit.rule.server.governance.DatasourceDraftCredentials draftCredentials;
    @Resource private SftpConnectPools sftpConnectPools;
    @Resource private SftpFileCache sftpFileCache;
    @Resource private ProjectFilterService projectFilterService;

    /**
     * 按项目与数据源条件分页查询，为结果补充项目名称并移除凭据。
     *
     * @param pageNum 从1开始的页码
     * @param pageSize 每页记录数，最大100条
     * @param scope 全局或项目范围
     * @param projectId 项目主键筛选
     * @param projectCode 调用项目编码
     * @param projectName 项目展示名称
     * @param datasourceCode 数据源编码关键词
     * @param datasourceName 数据源名称关键词
     * @param status 待筛选的启用状态
     * @return 仅包含凭据配置状态的可见数据源页
     */
    public IPage<RuleSftpDatasource> pageList(int pageNum, int pageSize, String scope, Long projectId,
                                              String projectCode, String projectName,
                                              String datasourceCode, String datasourceName, Integer status) {
        ProjectFilterService.ProjectMatches matches = projectFilterService.resolve(projectCode, projectName);
        if (matches.isActive() && matches.isEmpty()) return new Page<>(pageNum, pageSize);
        LambdaQueryWrapper<RuleSftpDatasource> wrapper = new LambdaQueryWrapper<>();
        wrapper.ne(RuleSftpDatasource::getStatus, -1);
        if (hasText(scope)) wrapper.eq(RuleSftpDatasource::getScope, scope);
        if (projectId != null && projectId > 0) wrapper.eq(RuleSftpDatasource::getProjectId, projectId);
        if (matches.isActive()) wrapper.in(RuleSftpDatasource::getProjectId, matches.getProjectIds());
        if (hasText(datasourceCode)) wrapper.like(RuleSftpDatasource::getDatasourceCode, datasourceCode);
        if (hasText(datasourceName)) wrapper.like(RuleSftpDatasource::getDatasourceName, datasourceName);
        if (status != null) wrapper.eq(RuleSftpDatasource::getStatus, status);
        wrapper.orderByDesc(RuleSftpDatasource::getCreateTime);
        IPage<RuleSftpDatasource> page = page(new Page<>(pageNum, pageSize), wrapper);
        fillProjectName(page.getRecords());
        hideSecrets(page.getRecords());
        return page;
    }

    /**
     * 校验数据源并补齐连接及读取限制后新增。
     *
     * @param datasource 待处理的SFTP数据源配置
     */
    public void saveWithDefaults(RuleSftpDatasource datasource) { fillDefaults(datasource); save(datasource); }

    /**
     * 读取单个数据源配置，保留凭据是否已配置的信息。
     *
     * @param id SFTP数据源主键
     * @return 隐藏密码和密钥等内容的详情
     */
    public RuleSftpDatasource getDetail(Long id) {
        RuleSftpDatasource datasource = getById(id);
        if (datasource != null) {
            fillProjectName(List.of(datasource));
            hideSecrets(List.of(datasource));
        }
        return datasource;
    }

    /**
     * 更新后刷新对应连接池并使该数据源的文件缓存失效。
     *
     * @param datasource 待处理的SFTP数据源配置
     */
    public void updateWithDefaults(RuleSftpDatasource datasource) {
        fillDefaults(datasource);
        updateById(datasource);
        sftpConnectPools.refresh(datasource.getId());
        sftpFileCache.invalidateDatasource(datasource.getId());
    }

    /**
     * 删除配置后清理该数据源的连接和文件缓存。
     *
     * @param id SFTP数据源主键
     */
    public void deleteDatasource(Long id) { removeById(id); sftpConnectPools.refresh(id); sftpFileCache.invalidateDatasource(id); }

    /**
     * 按已有主键读取并测试持久化连接，记录缺失时拒绝测试。
     *
     * @param id SFTP数据源主键
     * @throws Exception 建立SFTP测试连接失败
     */
    public void testConnection(Long id) throws Exception {
        RuleSftpDatasource datasource = getById(id);
        if (datasource == null) throw new IllegalArgumentException("SFTP数据源不存在");
        sftpConnectPools.testConnection(withDefaults(datasource));
    }

    /**
     * 试连草稿配置时区分保留、替换及清空凭据，连接目标或主机信任改变后要求重新提供凭据。
     *
     * @param datasource 待处理的SFTP数据源配置
     * @throws Exception 建立SFTP测试连接失败
     */
    public void testConnection(RuleSftpDatasource datasource) throws Exception {
        var cleared = com.hengshucredit.rule.server.governance.CredentialChanges.clearFields(
                datasource.getClearCredentials(), com.hengshucredit.rule.server.governance.CredentialChanges.SFTP_FIELDS,
                new org.springframework.beans.BeanWrapperImpl(datasource)::getPropertyValue);
        RuleSftpDatasource trial = new RuleSftpDatasource();
        org.springframework.beans.BeanUtils.copyProperties(datasource, trial);
        if (trial.getId() != null) {
            if (resourceAccess != null) resourceAccess.require("SFTP", trial.getId(), "edit");
            RuleSftpDatasource stored = getById(trial.getId());
            if (stored == null) throw new IllegalArgumentException("SFTP数据源不存在");
            // Only the approved connection identity may use unattended credentials in a trial.
            if (sameConnection(trial, stored, cleared)) {
                RuleSftpDatasource source = stored;
                if (draftCredentials != null) {
                    var draft = draftCredentials.load("SFTP", trial.getId());
                    if (!draft.isEmpty()) {
                        var savedDraft = new com.alibaba.fastjson.JSONObject(draft).toJavaObject(RuleSftpDatasource.class);
                        if (java.util.Objects.equals(stored.getKnownHosts(), savedDraft.getKnownHosts()) && sameConnection(trial, savedDraft, cleared))
                            source = savedDraft;
                    }
                }
                if (!hasText(trial.getPassword())) trial.setPassword(source.getPassword());
                if (!hasText(trial.getPrivateKey())) trial.setPrivateKey(source.getPrivateKey());
                if (!hasText(trial.getPassphrase()) && java.util.Objects.equals(trial.getPrivateKey(), source.getPrivateKey()))
                    trial.setPassphrase(source.getPassphrase());
                if (!hasText(trial.getKnownHosts())) trial.setKnownHosts(source.getKnownHosts());
            } else if (!hasText(trial.getPassword()) && !hasText(trial.getPrivateKey())) {
                throw new IllegalArgumentException("连接目标或主机信任设置已变化，请重新填写本次测试的密码或私钥");
            }
        }
        var trialProperties = new org.springframework.beans.BeanWrapperImpl(trial);
        cleared.forEach(field -> trialProperties.setPropertyValue(field, ""));
        sftpConnectPools.testConnection(withDefaults(trial));
    }

    /**
     * 为连接测试补齐缺少的运行参数。
     *
     * @param datasource 待处理的SFTP数据源配置
     * @return 原地填入默认值的配置
     */
    private RuleSftpDatasource withDefaults(RuleSftpDatasource datasource) { fillDefaults(datasource); return datasource; }

    /**
     * 校验范围和文件大小上限，并设置端口、连接超时、连接池容量与文件名编码等缺省值。
     *
     * @param datasource 待处理的SFTP数据源配置
     */
    private void fillDefaults(RuleSftpDatasource datasource) {
        if (datasource == null) throw new IllegalArgumentException("SFTP数据源不能为空");
        Map<String, String> issues = SftpConfigurationValidator.issues(datasource);
        if (!issues.isEmpty()) throw new IllegalArgumentException(issues.values().iterator().next());
        if (!hasText(datasource.getScope())) datasource.setScope(RuleVariableService.SCOPE_PROJECT);
        if (RuleVariableService.SCOPE_GLOBAL.equals(datasource.getScope())) datasource.setProjectId(0L);
        if (datasource.getProjectId() == null) datasource.setProjectId(0L);
        if (!hasText(datasource.getConnectionMode())) datasource.setConnectionMode("DIRECT");
        if (datasource.getPort() == null || datasource.getPort() <= 0) datasource.setPort(22);
        if (datasource.getConnectTimeoutMs() == null || datasource.getConnectTimeoutMs() <= 0) datasource.setConnectTimeoutMs(10000);
        if (datasource.getSessionTimeoutMs() == null || datasource.getSessionTimeoutMs() <= 0) datasource.setSessionTimeoutMs(30000);
        if (datasource.getSocketTimeoutMs() == null || datasource.getSocketTimeoutMs() <= 0) datasource.setSocketTimeoutMs(30000);
        if (datasource.getMaxPoolSize() == null || datasource.getMaxPoolSize() <= 0) datasource.setMaxPoolSize(8);
        if (datasource.getMinIdle() == null || datasource.getMinIdle() < 0) datasource.setMinIdle(1);
        if (datasource.getMinIdle() > datasource.getMaxPoolSize()) datasource.setMinIdle(datasource.getMaxPoolSize());
        if (datasource.getBorrowTimeoutMs() == null || datasource.getBorrowTimeoutMs() <= 0) datasource.setBorrowTimeoutMs(5000);
        if (datasource.getIdleTimeoutMs() == null || datasource.getIdleTimeoutMs() <= 0) datasource.setIdleTimeoutMs(600000);
        if (datasource.getMaxFileSizeBytes() == null || datasource.getMaxFileSizeBytes() <= 0) datasource.setMaxFileSizeBytes(10 * 1024 * 1024);
        if (datasource.getMaxFileSizeBytes() > SftpConnectPools.MAX_SAFE_FILE_SIZE_BYTES) {
            throw new IllegalArgumentException("SFTP单文件读取上限不能超过 " + SftpConnectPools.MAX_SAFE_FILE_SIZE_BYTES + " 字节");
        }
        if (!hasText(datasource.getFileNameEncoding())) datasource.setFileNameEncoding("UTF-8");
        if (datasource.getStrictHostKeyChecking() == null) datasource.setStrictHostKeyChecking(false);
        if (datasource.getStatus() == null) datasource.setStatus(1);
    }

    /**
     * 批量加载项目资料并回填数据源列表中的项目名称。
     *
     * @param list 本次返回的数据源列表
     */
    private void fillProjectName(List<RuleSftpDatasource> list) {
        ProjectDisplaySupport.fill(list, RuleSftpDatasource::getProjectId, projectMapper, (row, project) -> {
            row.setProjectName(project == null ? null : project.getProjectName());
        });
    }

    /**
     * 返回控制台前仅保留敏感项配置状态，清除原密码、私钥、口令和主机信任内容。
     *
     * @param list 待就地隐藏敏感字段的数据源
     */
    private void hideSecrets(List<RuleSftpDatasource> list) {
        if (list == null) return;
        list.forEach(item -> {
            item.setConfiguredSecrets(Map.of("password", hasText(item.getPassword()),
                    "privateKey", hasText(item.getPrivateKey()), "passphrase", hasText(item.getPassphrase()),
                    "knownHosts", hasText(item.getKnownHosts())));
            item.setPassword(null);
            item.setPrivateKey(null);
            item.setPassphrase(null);
            item.setKnownHosts(null);
        });
    }

    /**
     * 判断测试连接能否沿用原凭据，主机、端口、账户或信任配置变化均阻止复用。
     *
     * @param trial 待测试的连接
     * @param source 原授权配置
     * @param cleared 显式要求清空的敏感字段名集合
     * @return 目标与信任条件是否仍匹配
     */
    private boolean sameConnection(RuleSftpDatasource trial, RuleSftpDatasource source, java.util.Set<String> cleared) {
        return java.util.Objects.equals(trial.getHost(), source.getHost()) && port(trial) == port(source)
                && java.util.Objects.equals(trial.getUsername(), source.getUsername())
                && Boolean.TRUE.equals(trial.getStrictHostKeyChecking()) == Boolean.TRUE.equals(source.getStrictHostKeyChecking())
                && clean(trial.getExtraConfig()).equals(clean(source.getExtraConfig()))
                && !cleared.contains("knownHosts")
                && (!hasText(trial.getKnownHosts()) || trial.getKnownHosts().equals(source.getKnownHosts()));
    }

    /**
     * 比较两个连接目标时统一处理缺省端口。
     *
     * @param value 待核对的连接配置
     * @return 指定端口，缺失时使用 22
     */
    private static int port(RuleSftpDatasource value) { return value.getPort() == null ? 22 : value.getPort(); }
    /**
     * 比较附加连接参数前去除首尾空白。
     *
     * @param value 附加配置原文
     * @return 整理后的文本，缺失时返回空串
     */
    private static String clean(String value) { return value == null ? "" : value.strip(); }

    /**
     * 检查可选连接参数或凭据是否已填写。
     *
     * @param value 待判断的配置值
     * @return 是否包含非空白字符
     */
    private boolean hasText(String value) { return value != null && !value.trim().isEmpty(); }
}
