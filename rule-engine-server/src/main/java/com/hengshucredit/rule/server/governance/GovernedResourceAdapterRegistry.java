package com.hengshucredit.rule.server.governance;

import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 按资源类型索引审批适配器，启动时检查唯一性，运行时统一拒绝未登记的治理类型。
 */
@Component
public class GovernedResourceAdapterRegistry {

    private final Map<String, GovernedResourceAdapter> adapters;

    /**
     * 启动时按大写类型建立只读索引，拒绝空类型与重复注册。
     *
     * @param adapters 容器提供的各资源审批适配器
     */
    public GovernedResourceAdapterRegistry(List<GovernedResourceAdapter> adapters) {
        Map<String, GovernedResourceAdapter> indexed = new LinkedHashMap<>();
        if (adapters != null) {
            for (GovernedResourceAdapter adapter : adapters) {
                if (adapter == null || adapter.resourceType() == null
                        || adapter.resourceType().isBlank()) {
                    throw new IllegalStateException("资源治理适配器类型不能为空");
                }
                String type = normalize(adapter.resourceType());
                if (indexed.putIfAbsent(type, adapter) != null) {
                    throw new IllegalStateException("资源治理适配器重复: " + type);
                }
            }
        }
        this.adapters = Collections.unmodifiableMap(indexed);
    }

    /**
     * 按统一类型查找适配器，不支持的类型直接报错。
     *
     * @param resourceType 治理资源类型
     * @return 与请求类型匹配的治理适配器
     */
    public GovernedResourceAdapter require(String resourceType) {
        String type = normalize(resourceType);
        GovernedResourceAdapter adapter = adapters.get(type);
        if (adapter == null) {
            throw new IllegalArgumentException("不支持的治理资源类型: " + type);
        }
        return adapter;
    }

    /**
     * 枚举当前已接入统一审批的资源类型。
     *
     * @return 按注册顺序排列的只读集合
     */
    public Set<String> resourceTypes() {
        return Collections.unmodifiableSet(
                new LinkedHashSet<>(adapters.keySet()));
    }

    /**
     * 在注册与查找入口统一校验类型标识。
     *
     * @param resourceType 治理资源类型
     * @return 去除首尾空白的大写类型
     */
    private static String normalize(String resourceType) {
        if (resourceType == null || resourceType.isBlank()) {
            throw new IllegalArgumentException("资源类型不能为空");
        }
        return resourceType.trim().toUpperCase(Locale.ROOT);
    }
}
