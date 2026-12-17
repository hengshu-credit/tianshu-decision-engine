package com.hengshucredit.rule.server.dashboard;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import jakarta.annotation.PostConstruct;
import org.springframework.context.annotation.DependsOn;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import static com.hengshucredit.rule.server.dashboard.DashboardMetricField.*;

/** 初始化看板默认字段配置，供未设置个人映射的账户使用。 */
@Component
@DependsOn("initialDataInitializer")
public class DashboardDefaultsInitializer {
    // 两字符标识不能用作控制台登录名，可与管理员保存的配置明确区分。
    private static final String INITIALIZER = "系统";
    private static final Map<DashboardMetricField, String> FIELD_CODES = Map.of(
            REQUEST_ID, "request_id", DEVICE_ID, "device_id", LONGITUDE, "gps_longitude",
            LATITUDE, "gps_latitude", PERIOD, "period", AMOUNT, "amount", DECISION_RESULT, "result");
    private static final Map<String, String> DECISION_CODES = Map.of(
            "DECISION_PASS", "passRefIds", "DECISION_REVIEW", "reviewRefIds", "DECISION_REJECT", "rejectRefIds");

    private final JdbcTemplate jdbc;

    /**
     * 初始化看板默认配置所需的协作组件。
     *
     * @param jdbc 在指定数据源上执行SQL的模板
     */
    public DashboardDefaultsInitializer(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 关联看板指标所使用的变量定义与取值方式。
     *
     * @param id 变量主键
     * @param type 用于选择处理分支的类型
     * @param source 原始数据
     */
    private record Variable(long id, String type, String source) { }
    /**
     * 封装看板默认配置使用的默认配置。
     *
     * @param json JSON原文
     * @param version 需要定位的版本号
     * @param operator 当前操作人标识
     */
    private record Defaults(String json, long version, String operator) { }

    /** 检查并补齐系统默认的看板映射。由容器在依赖注入完成后调用。 */
    @PostConstruct
    public void initialize() {
        var rows = jdbc.query("SELECT mappings_json, version, update_by FROM rule_dashboard_default WHERE id = 1",
                (rs, row) -> new Defaults(rs.getString(1), rs.getLong(2), rs.getString(3)));
        Defaults saved = rows.isEmpty() ? null : rows.get(0);
        if (saved != null && !isAutomatic(saved)) return;

        Map<String, Variable> variables = loadVariables();
        JSONObject mappings = saved == null ? new JSONObject() : JSON.parseObject(saved.json());
        if (!fillMissing(mappings, variables)) return;
        String json = JSON.toJSONString(mappings);
        if (saved != null) {
            // 与控制台共用乐观锁；并发保存或其他实例已补齐时保留先提交的配置。
            jdbc.update("""
                    UPDATE rule_dashboard_default SET mappings_json = ?, version = version + 1,
                        update_by = ?, update_time = CURRENT_TIMESTAMP WHERE id = 1 AND version = ?
                    """, json, INITIALIZER, saved.version());
            return;
        }
        try {
            jdbc.update("INSERT INTO rule_dashboard_default (id, mappings_json, version, update_by) VALUES (1, ?, 1, ?)",
                    json, INITIALIZER);
        } catch (DuplicateKeyException alreadyConfigured) {
            // 其他实例或管理员已先保存，保留已提交的值和版本。
        }
    }

    /**
     * 判断字段是否仍采用初始化时的默认选择。供 {@code initialize} 使用。
     *
     * @param saved 已保存的记录
     * @return 字段是否仍采用初始化时的默认选择
     */
    private boolean isAutomatic(Defaults saved) {
        if (INITIALIZER.equals(saved.operator())) return true;
        // 旧版初始化只写过第 1 版。历史上允许注册名为 system 的账户，归属不明时保留人工配置。
        return saved.version() == 1 && "system".equals(saved.operator()) && Boolean.FALSE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM console_user
                    WHERE username = 'system' OR operator_name = 'system' OR merged_username = 'system')
                """, Boolean.class));
    }

    /**
     * 加载可构造默认映射的变量。供 {@code initialize} 使用。
     *
     * @return 可构造默认映射的变量
     */
    private Map<String, Variable> loadVariables() {
        var codes = new HashSet<>(FIELD_CODES.values());
        codes.addAll(DECISION_CODES.keySet());
        Map<String, Variable> variables = new HashMap<>();
        new NamedParameterJdbcTemplate(jdbc).query("""
                SELECT id, var_code, var_type, var_source FROM rule_variable
                WHERE scope = 'GLOBAL' AND project_id = 0 AND status = 1 AND var_code IN (:codes)
                """, Map.of("codes", codes), rs -> {
            variables.put(rs.getString("var_code"),
                    new Variable(rs.getLong("id"), rs.getString("var_type"), rs.getString("var_source")));
        });

        return variables;
    }

    /**
     * 仅填入尚未配置的字段。供 {@code initialize} 使用。
     *
     * @param mappings 映射关系
     * @param variables 可用变量集合
     * @return 本次操作是否成功
     */
    private boolean fillMissing(JSONObject mappings, Map<String, Variable> variables) {
        int originalSize = mappings.size();
        FIELD_CODES.forEach((field, code) -> {
            if (mappings.containsKey(field.name())) return;
            Variable variable = variables.get(code);
            if (variable == null || "CONSTANT".equals(variable.source()) || !field.acceptsType(variable.type())) return;
            var mapping = new JSONObject();
            mapping.put("refType", "VARIABLE");
            mapping.put("refId", variable.id());
            mapping.put("jsonSource", field.defaultJsonSource().name());
            if (field == DECISION_RESULT) {
                // 显式保存空组，缺失的常量不能回退到旧版本的字面值。
                mapping.put("decisionValues", new JSONObject());
            }
            mappings.put(field.name(), mapping);
        });
        JSONObject result = mappings.getJSONObject(DECISION_RESULT.name());
        JSONObject decisions = result == null ? null : result.getJSONObject("decisionValues");
        if (decisions == null) return originalSize != mappings.size();
        int originalGroups = decisions.size();
        DECISION_CODES.forEach((code, key) -> {
            Variable constant = variables.get(code);
            if (constant != null && "CONSTANT".equals(constant.source())) {
                decisions.putIfAbsent(key, List.of(constant.id()));
            }
        });
        return originalSize != mappings.size() || originalGroups != decisions.size();
    }
}
