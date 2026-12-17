package com.hengshucredit.rule.server.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hengshucredit.rule.model.entity.RuleExternalDatasource;
import com.hengshucredit.rule.server.mapper.RuleExternalDatasourceMapper;
import com.hengshucredit.rule.server.mapper.RuleProjectMapper;
import org.springframework.stereotype.Service;

import jakarta.annotation.Resource;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 维护供应商的外数数据源和连接信息。具体请求与响应映射由数据源下的接口配置提供。 */
@Service
public class RuleExternalDatasourceService extends ServiceImpl<RuleExternalDatasourceMapper, RuleExternalDatasource> {

    @Resource
    private RuleProjectMapper projectMapper;

    @Resource
    private ProjectFilterService projectFilterService;

    /**
     * 按项目、协议授权与数据源属性过滤供应商目录，补齐项目名。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录条数
     * @param scope 全局或项目作用域
     * @param projectId 当前业务所属项目主键
     * @param projectCode 项目编码
     * @param projectName 项目名称筛选值
     * @param datasourceCode 数据源编码筛选值
     * @param datasourceName 数据源名称筛选值
     * @param authType 鉴权方式编码
     * @param status 当前操作关注的状态
     * @return 符合条件的外数数据源页
     */
    public IPage<RuleExternalDatasource> pageList(int pageNum, int pageSize, String scope, Long projectId,
                                                  String projectCode, String projectName,
                                                  String datasourceCode, String datasourceName, String authType,
                                                  Integer status) {
        ProjectFilterService.ProjectMatches projectMatches = projectFilterService.resolve(projectCode, projectName);
        if (projectMatches.isActive() && projectMatches.isEmpty()) {
            return new Page<>(pageNum, pageSize);
        }
        LambdaQueryWrapper<RuleExternalDatasource> wrapper = new LambdaQueryWrapper<>();
        wrapper.ne(RuleExternalDatasource::getStatus, -1);
        if (hasText(scope)) {
            wrapper.eq(RuleExternalDatasource::getScope, scope);
        }
        if (projectId != null && projectId > 0) {
            wrapper.eq(RuleExternalDatasource::getProjectId, projectId);
        }
        if (projectMatches.isActive()) {
            wrapper.in(RuleExternalDatasource::getProjectId, projectMatches.getProjectIds());
        }
        if (hasText(datasourceCode)) {
            wrapper.like(RuleExternalDatasource::getDatasourceCode, datasourceCode);
        }
        if (hasText(datasourceName)) {
            wrapper.like(RuleExternalDatasource::getDatasourceName, datasourceName);
        }
        if (hasText(authType)) {
            wrapper.eq(RuleExternalDatasource::getAuthType, authType);
        }
        if (status != null) {
            wrapper.eq(RuleExternalDatasource::getStatus, status);
        }
        wrapper.orderByDesc(RuleExternalDatasource::getCreateTime);
        IPage<RuleExternalDatasource> page = page(new Page<>(pageNum, pageSize), wrapper);
        fillProjectName(page.getRecords());
        return page;
    }

    /**
     * 核对作用范围和连接策略后新增外数数据源。
     *
     * @param datasource 本次操作所在的数据源配置
     */
    public void saveWithDefaults(RuleExternalDatasource datasource) {
        fillDefaults(datasource);
        save(datasource);
    }

    /**
     * 规范化当前数据源的协议及鉴权设置后按主键更新。
     *
     * @param datasource 本次操作所在的数据源配置
     */
    public void updateWithDefaults(RuleExternalDatasource datasource) {
        fillDefaults(datasource);
        updateById(datasource);
    }

    /**
     * 结合项目归属确定作用域，补齐协议、地址及认证默认项并检查配置合法性。
     *
     * @param datasource 本次操作所在的数据源配置
     */
    private void fillDefaults(RuleExternalDatasource datasource) {
        if (!hasText(datasource.getScope())) {
            datasource.setScope(datasource.getProjectId() != null && datasource.getProjectId() > 0
                    ? RuleVariableService.SCOPE_PROJECT : RuleVariableService.SCOPE_GLOBAL);
        }
        String scope = datasource.getScope().trim().toUpperCase(Locale.ROOT);
        if (!RuleVariableService.SCOPE_GLOBAL.equals(scope)
                && !RuleVariableService.SCOPE_PROJECT.equals(scope)) {
            throw new IllegalArgumentException("数据源作用域只能是GLOBAL或PROJECT");
        }
        datasource.setScope(scope);
        if (RuleVariableService.SCOPE_GLOBAL.equals(scope)) {
            datasource.setProjectId(0L);
        } else if (datasource.getProjectId() == null || datasource.getProjectId() <= 0) {
            throw new IllegalArgumentException("项目级数据源必须选择所属项目");
        }
        if (!hasText(datasource.getProtocol())) {
            datasource.setProtocol("HTTP");
        }
        if ("RULE_ENGINE".equalsIgnoreCase(datasource.getProtocol()) && !hasText(datasource.getBaseUrl())) {
            datasource.setBaseUrl("rule-engine://local");
        }
        String authType = hasText(datasource.getAuthType())
                ? datasource.getAuthType().trim().toUpperCase(Locale.ROOT) : "NONE";
        if (!Set.of("NONE", "BASIC", "BEARER", "API_KEY", "OAUTH2",
                "TOKEN_API", "CUSTOM").contains(authType)) {
            throw new IllegalArgumentException("数据源鉴权方式不受支持: " + datasource.getAuthType());
        }
        datasource.setAuthType(authType);
        datasource.setAuthConfig(nullIfBlank(datasource.getAuthConfig()));
        ExternalApiAuthConfig.validate(datasource.getAuthConfig(), null);
        if (datasource.getTokenCacheSeconds() == null) {
            datasource.setTokenCacheSeconds(0);
        }
        if (datasource.getStatus() == null) {
            datasource.setStatus(1);
        }
    }

    /**
     * 为数据源列表批量补充实际项目名称。
     *
     * @param list 待展示的数据源集合
     */
    private void fillProjectName(List<RuleExternalDatasource> list) {
        ProjectDisplaySupport.fill(list, RuleExternalDatasource::getProjectId, projectMapper, (row, project) -> {
            row.setProjectName(project == null ? null : project.getProjectName());
        });
    }

    /**
     * 判断供应商属性是否已填写有效文本。
     *
     * @param value 待检查的原始字段值
     * @return 含非空白字符时为 true
     */
    private boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    /**
     * 将未填写的可选文本处理为缺省状态。
     *
     * @param value 待检查的原始字段值
     * @return 原始有效文本，空白时为 null
     */
    private String nullIfBlank(String value) {
        return hasText(value) ? value : null;
    }
}
