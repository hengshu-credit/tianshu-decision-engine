package com.hengshucredit.rule.server.service;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/** 配置启动时可选的初始数据脚本，结构初始化与业务数据导入分别控制。 */
@ConfigurationProperties(prefix = "rule-engine.initial-data")
public class InitialDataProperties {

    /** Whether configured seed scripts should run during server startup. */
    private boolean enabled;

    /** Classpath or filesystem resources containing idempotent SQL statements. */
    private List<String> locations = new ArrayList<>(List.of("classpath:sql/initial-data.sql"));

    /**
     * 判断当前配置是否启用。
     *
     * @return 当前配置是否启用
     */
    public boolean isEnabled() {
        return enabled;
    }

    /**
     * 设置启用状态。
     *
     * @param enabled 是否启用
     */
    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    /**
     * 读取位置。
     *
     * @return 已配置的初始化脚本位置
     */
    public List<String> getLocations() {
        return locations;
    }

    /**
     * 设置启动时需要读取的初始数据脚本位置。
     *
     * @param locations 位置
     */
    public void setLocations(List<String> locations) {
        this.locations = locations == null ? new ArrayList<>() : new ArrayList<>(locations);
    }
}
