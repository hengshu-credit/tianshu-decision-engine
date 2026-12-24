package com.hengshucredit.rule.server.governance;

import com.hengshucredit.rule.server.service.OperandDependencyCollector;
import java.util.List;

/** 仅约束可发布配置及普通调用。审计、版本恢复和离线回放仍可读取原始证据。 */
public final class BusinessReferencePolicy {
    private BusinessReferencePolicy() { }

    public static void requireBusiness(String type, String source, String path) {
        if (!("RULE".equals(type) ? "RULE_BINDING" : "BUSINESS_VERSION").equals(source))
            throw new IllegalArgumentException("配置只允许最新版或指定业务版本，请重新选择引用：" + path);
    }

    public static List<ResourceDependencyRef> check(List<ResourceDependencyRef> refs) {
        for (var ref : refs) {
            var selection = ref.versionSelection();
            if (selection != null) requireBusiness(selection.refType(), selection.versionSource(), ref.referencePath());
        }
        return refs;
    }

    public static void checkRule(String modelJson) {
        if (modelJson == null || modelJson.isBlank()) return;
        Object model;
        try { model = com.alibaba.fastjson.JSON.parse(modelJson); }
        catch (com.alibaba.fastjson.JSONException malformed) { return; } // 草稿的语法诊断由原编译器负责
        for (var ref : OperandDependencyCollector.collectReferences(model)) {
            if (ref.getVersionId() != null) requireBusiness(ref.getRefType(), ref.getVersionSource(), ref.getPath());
        }
    }
}
