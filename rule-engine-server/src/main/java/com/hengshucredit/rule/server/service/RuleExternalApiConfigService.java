package com.hengshucredit.rule.server.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hengshucredit.rule.model.entity.RuleExternalApiConfig;
import com.hengshucredit.rule.model.entity.RuleExternalDatasource;
import com.hengshucredit.rule.model.entity.RuleDataObject;
import com.hengshucredit.rule.server.mapper.RuleDataObjectMapper;
import com.hengshucredit.rule.server.mapper.RuleExternalApiConfigMapper;
import com.hengshucredit.rule.server.mapper.RuleExternalDatasourceMapper;
import org.springframework.stereotype.Service;

import jakarta.annotation.Resource;
import java.util.List;
import java.util.Map;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.stream.Collectors;

/** 管理外数接口配置，区分请求映射、调用流程和响应字段，供变量、动作与接口试算引用。 */
@Service
public class RuleExternalApiConfigService extends ServiceImpl<RuleExternalApiConfigMapper, RuleExternalApiConfig> {

    @Resource
    private RuleExternalDatasourceMapper datasourceMapper;

    @Resource
    private RuleDataObjectMapper dataObjectMapper;

    @Resource
    private ProjectFilterService projectFilterService;

    @Resource
    private ApiHttpClientRegistry apiHttpClientRegistry;

    @Resource
    private ExternalApiGuardRegistry externalApiGuardRegistry;

    @Resource
    private ExternalApiCircuitBreakerRegistry circuitBreakerRegistry;

    @Resource
    private ExternalApiResponseCache externalApiResponseCache;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private EngineFieldValidationService fieldValidationService;

    /**
     * 按数据源归属和接口属性查询配置并批量补充上级信息。
     *
     * @param pageNum 页码，从 1 开始
     * @param pageSize 每页记录条数
     * @param datasourceId 当前接口所属的数据源主键
     * @param projectId 当前业务所属项目主键
     * @param projectCode 项目编码
     * @param projectName 项目名称筛选值
     * @param datasourceCode 数据源编码筛选值
     * @param apiCode 外数接口编码
     * @param apiName 接口名称筛选值
     * @param requestMode 同步或异步请求模式
     * @param status 当前操作关注的状态
     * @return 可见的接口列表页
     */
    public IPage<RuleExternalApiConfig> pageList(int pageNum, int pageSize, Long datasourceId, Long projectId,
                                                 String projectCode, String projectName, String datasourceCode,
                                                 String apiCode, String apiName, String requestMode, Integer status) {
        ProjectFilterService.ProjectMatches projectMatches = projectFilterService.resolve(projectCode, projectName);
        if (projectMatches.isActive() && projectMatches.isEmpty()) {
            return new Page<>(pageNum, pageSize);
        }
        LambdaQueryWrapper<RuleExternalApiConfig> wrapper = new LambdaQueryWrapper<>();
        wrapper.ne(RuleExternalApiConfig::getStatus, -1);
        if (datasourceId != null && datasourceId > 0) {
            wrapper.eq(RuleExternalApiConfig::getDatasourceId, datasourceId);
        }
        boolean exactProject = projectId != null && projectId > 0;
        if (exactProject || projectMatches.isActive() || hasText(datasourceCode)) {
            LambdaQueryWrapper<RuleExternalDatasource> datasourceWrapper = new LambdaQueryWrapper<>();
            if (exactProject) {
                datasourceWrapper.eq(RuleExternalDatasource::getProjectId, projectId);
            }
            if (projectMatches.isActive()) {
                datasourceWrapper.in(RuleExternalDatasource::getProjectId, projectMatches.getProjectIds());
            }
            if (hasText(datasourceCode)) {
                datasourceWrapper.like(RuleExternalDatasource::getDatasourceCode, datasourceCode);
            }
            List<Long> ids = datasourceMapper.selectList(datasourceWrapper)
                    .stream().map(RuleExternalDatasource::getId).collect(Collectors.toList());
            if (ids.isEmpty()) {
                return new Page<>(pageNum, pageSize);
            }
            wrapper.in(RuleExternalApiConfig::getDatasourceId, ids);
        }
        if (hasText(apiCode)) {
            wrapper.like(RuleExternalApiConfig::getApiCode, apiCode);
        }
        if (hasText(apiName)) {
            wrapper.like(RuleExternalApiConfig::getApiName, apiName);
        }
        if (hasText(requestMode)) {
            wrapper.eq(RuleExternalApiConfig::getRequestMode, requestMode);
        }
        if (status != null) {
            wrapper.eq(RuleExternalApiConfig::getStatus, status);
        }
        wrapper.orderByDesc(RuleExternalApiConfig::getCreateTime);
        IPage<RuleExternalApiConfig> page = page(new Page<>(pageNum, pageSize), wrapper);
        fillDatasourceInfo(page.getRecords());
        return page;
    }

    /**
     * 补齐默认值，核对引用和字段绑定后新增配置。
     *
     * @param config 外数接口的请求协议和执行配置
     * @return 保存后重新读取的接口定义
     */
    public RuleExternalApiConfig saveWithDefaults(RuleExternalApiConfig config) {
        fillDefaults(config);
        validateReferences(config);
        validateFieldBindings(config);
        save(config);
        return getById(config.getId());
    }

    /**
     * 复制编辑中的配置，清理本次运行专用标识并在目标项目内验证试运行条件。
     *
     * @param config 外数接口的请求协议和执行配置
     * @return 可交由试运行服务执行的独立配置副本
     */
    RuleExternalApiConfig prepareTrial(RuleExternalApiConfig config) {
        RuleExternalApiConfig copy = com.alibaba.fastjson.JSON.parseObject(
                com.alibaba.fastjson.JSON.toJSONString(config), RuleExternalApiConfig.class);
        fillDefaults(copy);
        validateReferences(copy);
        if (fieldValidationService != null) {
            RuleExternalDatasource datasource = datasourceMapper.selectById(copy.getDatasourceId());
            Long projectId = datasource == null || "GLOBAL".equalsIgnoreCase(datasource.getScope())
                    ? 0L : datasource.getProjectId();
            fieldValidationService.validateApiConfiguration(projectId, copy);
        }
        copy.setBillingSuppressed(false);
        copy.setExecutionCallId(null);
        return copy;
    }

    /**
     * 校验接口与字段绑定后更新，清除相应调用缓存并读取最新配置。
     *
     * @param config 外数接口的请求协议和执行配置
     * @return 实际保存的接口定义
     */
    public RuleExternalApiConfig updateWithDefaults(RuleExternalApiConfig config) {
        fillDefaults(config);
        validateReferences(config);
        validateFieldBindings(config);
        updateById(config);
        apiHttpClientRegistry.invalidate("api:" + String.valueOf(config.getId()));
        externalApiGuardRegistry.invalidate(config.getId());
        circuitBreakerRegistry.invalidate(config.getId());
        externalApiResponseCache.invalidate(config.getId());
        return getById(config.getId());
    }

    /**
     * 先从真实所属数据源确定项目范围，再校验接口字段映射。
     *
     * @param config 外数接口的请求协议和执行配置
     */
    private void validateFieldBindings(RuleExternalApiConfig config) {
        if (fieldValidationService == null || config == null) return;
        RuleExternalDatasource datasource = datasourceMapper.selectById(config.getDatasourceId());
        Long projectId = datasource == null || "GLOBAL".equalsIgnoreCase(datasource.getScope())
                ? 0L : datasource.getProjectId();
        fieldValidationService.validateApiConfiguration(projectId, config);
    }

    /**
     * 按主键删除接口，成功后清理其运行缓存。
     *
     * @param id 外数接口配置主键
     * @return 数据库是否移除了目标接口
     */
    public boolean removeApiConfig(Long id) {
        boolean removed = removeById(id);
        apiHttpClientRegistry.invalidate("api:" + String.valueOf(id));
        externalApiGuardRegistry.invalidate(id);
        circuitBreakerRegistry.invalidate(id);
        externalApiResponseCache.invalidate(id);
        return removed;
    }

    /**
     * 删除数据源下全部接口并按已收集的接口标识逐个清理缓存。
     *
     * @param datasourceId 当前接口所属的数据源主键
     */
    public void deleteByDatasourceId(Long datasourceId) {
        if (datasourceId == null) return;
        List<Long> apiIds = list(new LambdaQueryWrapper<RuleExternalApiConfig>()
                .select(RuleExternalApiConfig::getId)
                .eq(RuleExternalApiConfig::getDatasourceId, datasourceId))
                .stream()
                .map(RuleExternalApiConfig::getId)
                .filter(java.util.Objects::nonNull)
                .toList();
        remove(new LambdaQueryWrapper<RuleExternalApiConfig>()
                .eq(RuleExternalApiConfig::getDatasourceId, datasourceId));
        for (Long apiId : apiIds) {
            apiHttpClientRegistry.invalidate("api:" + apiId);
            externalApiGuardRegistry.invalidate(apiId);
            circuitBreakerRegistry.invalidate(apiId);
            externalApiResponseCache.invalidate(apiId);
        }
    }

    /**
     * 校验请求协议、鉴权、超时、重试、熔断和缓存等取值，并向缺失项写入默认策略。
     *
     * @param config 外数接口的请求协议和执行配置
     */
    private void fillDefaults(RuleExternalApiConfig config) {
        config.setRequestMode(normalizeEnum(config.getRequestMode(), "SYNC", "ASYNC", "请求模式"));
        if (!hasText(config.getRequestMethod())) {
            config.setRequestMethod("POST");
        } else {
            config.setRequestMethod(config.getRequestMethod().trim().toUpperCase(java.util.Locale.ROOT));
            if (!java.util.Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS").contains(config.getRequestMethod())) {
                throw new IllegalArgumentException("HTTP请求方法不受支持: " + config.getRequestMethod());
            }
        }
        if (!hasText(config.getRequestMode())) {
            config.setRequestMode("SYNC");
        }
        if (!hasText(config.getAuthMode())) {
            config.setAuthMode("INHERIT");
        }
        config.setCacheKeyConfig(nullIfBlank(config.getCacheKeyConfig()));
        config.setSuccessCondition(nullIfBlank(config.getSuccessCondition()));
        config.setRetryCondition(nullIfBlank(config.getRetryCondition()));
        config.setTokenFailureCondition(nullIfBlank(config.getTokenFailureCondition()));
        config.setBillingCondition(nullIfBlank(config.getBillingCondition()));
        config.setPayloadCaptureConfig(nullIfBlank(config.getPayloadCaptureConfig()));
        config.setAuthApiConfig(nullIfBlank(config.getAuthApiConfig()));
        config.setTestSampleParams(nullIfBlank(config.getTestSampleParams()));
        validateJsonObject(config.getAuthApiConfig(), "接口鉴权配置");
        validateJsonObject(config.getCacheKeyConfig(), "缓存键配置");
        validateJsonObject(config.getExecutionConfig(), "统一链路配置");
        validateJsonText(config.getSuccessCondition(), "请求成功条件");
        validateJsonText(config.getExceptionCondition(), "接口异常条件");
        validateJsonText(config.getRetryCondition(), "业务响应重试条件");
        validateJsonText(config.getTokenFailureCondition(), "Token鉴权失败条件");
        validateJsonText(config.getBillingCondition(), "计费条件");
        validateJsonObject(config.getTestSampleParams(), "测试样例");
        defaultInteger(config.getTokenCacheSeconds(), config::setTokenCacheSeconds,
                0, 0, 604800, "Token缓存秒数");
        defaultInteger(config.getResponseCacheSeconds(), config::setResponseCacheSeconds,
                0, 0, 604800, "响应缓存秒数");
        defaultInteger(config.getTimeoutMs(), config::setTimeoutMs,
                3000, 100, 600000, "API总超时");
        defaultInteger(config.getMaxConnections(), config::setMaxConnections, 100, 1, 10000, "最大连接数");
        defaultInteger(config.getMaxConnectionsPerRoute(), config::setMaxConnectionsPerRoute,
                100, 1, config.getMaxConnections(), "单路由最大连接数");
        defaultInteger(config.getConnectionRequestTimeoutMs(), config::setConnectionRequestTimeoutMs,
                100, 1, 600000, "获取连接超时");
        defaultInteger(config.getConnectTimeoutMs(), config::setConnectTimeoutMs,
                500, 1, 600000, "建连超时");
        defaultInteger(config.getReadTimeoutMs(), config::setReadTimeoutMs,
                config.getTimeoutMs(), 1, 600000, "读取超时");
        defaultInteger(config.getIdleConnectionTimeoutSeconds(), config::setIdleConnectionTimeoutSeconds,
                30, 1, 3600, "空闲连接清理秒数");
        defaultInteger(config.getConnectionTtlSeconds(), config::setConnectionTtlSeconds,
                300, 1, 86400, "连接TTL秒数");
        if (config.getQpsLimit() != null && config.getQpsLimit().compareTo(BigDecimal.ZERO) <= 0) {
            config.setQpsLimit(null);
        }
        if (config.getQpsLimit() != null && config.getQpsLimit().compareTo(new BigDecimal("100000")) > 0) {
            throw new IllegalArgumentException("API QPS不能大于100000");
        }
        if (config.getQpsLimit() != null) {
            int minimumBurst = Math.max(1, config.getQpsLimit().setScale(0, RoundingMode.CEILING).intValue());
            defaultInteger(config.getBurstCapacity(), config::setBurstCapacity,
                    minimumBurst, minimumBurst, 1000000, "突发容量");
        } else {
            config.setBurstCapacity(null);
        }
        defaultInteger(config.getMaxConcurrent(), config::setMaxConcurrent, 50, 1, 10000, "最大并发");
        defaultInteger(config.getConcurrentWaitTimeoutMs(), config::setConcurrentWaitTimeoutMs,
                0, 0, 60000, "并发等待超时");
        defaultInteger(config.getTokenRefreshAheadSeconds(), config::setTokenRefreshAheadSeconds,
                60, 0, 3600, "Token提前刷新秒数");
        defaultSwitch(config.getTokenRefreshOnUnauthorized(), config::setTokenRefreshOnUnauthorized, 1);
        defaultSwitch(config.getTokenLogEnabled(), config::setTokenLogEnabled, 1);
        defaultInteger(config.getRetryCount(), config::setRetryCount,
                0, 0, 10, "重试次数");
        defaultSwitch(config.getRetryNonIdempotent(), config::setRetryNonIdempotent, 0);
        defaultInteger(config.getRetryIntervalMs(), config::setRetryIntervalMs,
                200, 0, 60000, "重试间隔");
        config.setRetryStatusCodes(hasText(config.getRetryStatusCodes())
                ? config.getRetryStatusCodes().trim() : "502,503,504");
        validateRetryStatusCodes(config.getRetryStatusCodes());
        defaultSwitch(config.getRetryOnConnectionError(), config::setRetryOnConnectionError, 1);
        defaultSwitch(config.getRetryOnTimeout(), config::setRetryOnTimeout, 0);
        if (config.getRetryBackoffMultiplier() == null) {
            config.setRetryBackoffMultiplier(new BigDecimal("2"));
        }
        if (config.getRetryBackoffMultiplier().compareTo(BigDecimal.ONE) < 0
                || config.getRetryBackoffMultiplier().compareTo(new BigDecimal("10")) > 0) {
            throw new IllegalArgumentException("重试退避倍数必须在1到10之间");
        }
        defaultInteger(config.getRetryMaxIntervalMs(), config::setRetryMaxIntervalMs,
                1000, 0, 60000, "最大重试间隔");
        defaultSwitch(config.getCircuitBreakerEnabled(), config::setCircuitBreakerEnabled, 1);
        defaultInteger(config.getCircuitFailureRate(), config::setCircuitFailureRate,
                50, 1, 100, "熔断失败率");
        defaultInteger(config.getCircuitMinCalls(), config::setCircuitMinCalls,
                20, 1, 10000, "熔断最小调用数");
        defaultInteger(config.getCircuitWindowSize(), config::setCircuitWindowSize,
                50, config.getCircuitMinCalls(), 10000, "熔断窗口大小");
        defaultInteger(config.getCircuitOpenSeconds(), config::setCircuitOpenSeconds,
                10, 1, 3600, "熔断打开秒数");
        defaultInteger(config.getCircuitHalfOpenCalls(), config::setCircuitHalfOpenCalls,
                5, 1, 1000, "半开探测调用数");
        defaultInteger(config.getResponseCacheMaxSize(), config::setResponseCacheMaxSize,
                10000, 1, 1000000, "响应缓存最大条数");
        defaultInteger(config.getResponseCacheMaxBytes(), config::setResponseCacheMaxBytes,
                1048576, 1024, 10485760, "单条响应缓存最大字节数");
        defaultSwitch(config.getResponseCacheRedisEnabled(), config::setResponseCacheRedisEnabled, 0);
        defaultInteger(config.getStaleCacheSeconds(), config::setStaleCacheSeconds,
                0, 0, 86400, "过期缓存兜底秒数");
        if (!hasText(config.getExceptionStrategy())) {
            config.setExceptionStrategy("FAIL_FAST");
        } else {
            config.setExceptionStrategy(config.getExceptionStrategy().trim().toUpperCase(java.util.Locale.ROOT));
            if (!java.util.Set.of("FAIL_FAST", "RETURN_DEFAULT", "IGNORE", "USE_CACHE", "SKIP", "BREAK", "WAIT", "RETRY").contains(config.getExceptionStrategy())) {
                throw new IllegalArgumentException("异常处理策略不受支持: " + config.getExceptionStrategy());
            }
        }
        if (config.getStatus() == null) {
            config.setStatus(1);
        }
        ExternalApiConfigValidator.validateEditableConfig(config);
    }

    /**
     * 对请求及响应对象和其他外部引用执行归属核对，必要依赖缺失时拒绝保存。
     *
     * @param config 外数接口的请求协议和执行配置
     */
    private void validateReferences(RuleExternalApiConfig config) {
        if (datasourceMapper == null || dataObjectMapper == null) {
            throw new IllegalStateException("外数引用校验依赖未初始化");
        }
        RuleExternalDatasource datasource = datasourceMapper.selectById(config.getDatasourceId());
        RuleDataObject requestObject = config.getRequestObjectId() == null ? null
                : dataObjectMapper.selectById(config.getRequestObjectId());
        RuleDataObject responseObject = config.getResponseObjectId() == null ? null
                : dataObjectMapper.selectById(config.getResponseObjectId());
        ExternalApiConfigValidator.validateReferences(config, datasource, requestObject, responseObject);
    }

    /**
     * 将二选一的策略标记统一为大写并检查取值。
     *
     * @param value 待检查的原始字段值
     * @param first 默认且允许的第一个标记
     * @param second 可选的另一种标记
     * @param label 校验错误使用的配置项名称
     * @return 合法标记，未提供时采用第一项
     */
    private String normalizeEnum(String value, String first, String second, String label) {
        if (!hasText(value)) return first;
        String normalized = value.trim().toUpperCase(java.util.Locale.ROOT);
        if (!first.equals(normalized) && !second.equals(normalized)) {
            throw new IllegalArgumentException(label + "只能是" + first + "或" + second);
        }
        return normalized;
    }

    /**
     * 批量按上级主键补充接口使用的数据源编码、名称及项目归属。
     *
     * @param list 待补齐所属数据源信息的接口列表
     */
    private void fillDatasourceInfo(List<RuleExternalApiConfig> list) {
        if (list == null || list.isEmpty()) return;
        List<Long> datasourceIds = list.stream()
                .filter(v -> v.getDatasourceId() != null)
                .map(RuleExternalApiConfig::getDatasourceId)
                .distinct()
                .collect(Collectors.toList());
        if (datasourceIds.isEmpty()) return;
        Map<Long, RuleExternalDatasource> datasourceMap = datasourceMapper.selectByIds(datasourceIds).stream()
                .collect(Collectors.toMap(RuleExternalDatasource::getId, v -> v, (a, b) -> a));
        list.forEach(v -> {
            RuleExternalDatasource datasource = datasourceMap.get(v.getDatasourceId());
            if (datasource != null) {
                v.setDatasourceCode(datasource.getDatasourceCode());
                v.setDatasourceName(datasource.getDatasourceName());
                v.setOwnerProjectId(datasource.getProjectId());
                v.setOwnerScope(datasource.getScope());
            }
        });
    }

    /**
     * 判断接口文本配置是否实际填写。
     *
     * @param value 待检查的原始字段值
     * @return 含非空白字符时为 true
     */
    private boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    /**
     * 统一处理选填的文本配置。
     *
     * @param value 待检查的原始字段值
     * @return 保留有效原文，空白转为 null
     */
    private String nullIfBlank(String value) {
        return hasText(value) ? value : null;
    }

    /**
     * 要求非空配置可以解析成 JSON 对象，拒绝数组和标量。
     *
     * @param value 待检查的原始字段值
     * @param label 校验错误使用的配置项名称
     */
    private void validateJsonObject(String value, String label) {
        if (!hasText(value)) return;
        try {
            Object parsed = com.alibaba.fastjson.JSON.parse(value);
            if (!(parsed instanceof Map<?, ?>)) {
                throw new IllegalArgumentException(label + "必须是 JSON 对象");
            }
        } catch (IllegalArgumentException error) {
            throw error;
        } catch (RuntimeException error) {
            throw new IllegalArgumentException(label + "不是合法 JSON 对象", error);
        }
    }

    /**
     * 检查提供的配置能否被解析为合法 JSON，缺省项跳过。
     *
     * @param value 待检查的原始字段值
     * @param label 校验错误使用的配置项名称
     */
    private void validateJsonText(String value, String label) {
        if (!hasText(value)) return;
        try {
            com.alibaba.fastjson.JSON.parse(value);
        } catch (RuntimeException error) {
            throw new IllegalArgumentException(label + "不是合法 JSON", error);
        }
    }

    /**
     * 数值缺失时写入默认值，已有数值按允许范围校验。
     *
     * @param value 待检查的原始字段值
     * @param setter 将补齐的值写回接口配置的操作
     * @param defaultValue 未显式指定时采用的默认值
     * @param min 下界，包含该值
     * @param max 上界，包含该值
     * @param name 属性名称，用于提示越界
     */
    private void defaultInteger(Integer value, java.util.function.Consumer<Integer> setter,
                                int defaultValue, int min, int max, String name) {
        int resolved = value == null ? defaultValue : value;
        if (resolved < min || resolved > max) {
            throw new IllegalArgumentException(name + "必须在" + min + "到" + max + "之间");
        }
        setter.accept(resolved);
    }

    /**
     * 为缺省开关填入约定值，显式设置时只接受 0 或 1。
     *
     * @param value 待检查的原始字段值
     * @param setter 将补齐的值写回接口配置的操作
     * @param defaultValue 未显式指定时采用的默认值
     */
    private void defaultSwitch(Integer value, java.util.function.Consumer<Integer> setter, int defaultValue) {
        int resolved = value == null ? defaultValue : value;
        if (resolved != 0 && resolved != 1) {
            throw new IllegalArgumentException("开关值只能是0或1");
        }
        setter.accept(resolved);
    }

    /**
     * 检查以逗号分隔的重试 HTTP 状态码数量及取值，避免非法策略进入调用器。
     *
     * @param value 待检查的原始字段值
     */
    private void validateRetryStatusCodes(String value) {
        String[] items = value.split(",", -1);
        if (items.length > 32) {
            throw new IllegalArgumentException("重试状态码最多配置32项");
        }
        for (String item : items) {
            try {
                int status = Integer.parseInt(item.trim());
                if (status < 100 || status > 599) throw new NumberFormatException();
            } catch (NumberFormatException exception) {
                throw new IllegalArgumentException("重试状态码必须是100到599之间的整数: " + item);
            }
        }
    }
}
