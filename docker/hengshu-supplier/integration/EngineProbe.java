package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.model.entity.RuleExternalApiConfig;
import com.hengshucredit.rule.model.entity.RuleExternalDatasource;
import com.hengshucredit.rule.server.mapper.RuleExternalApiConfigMapper;
import com.hengshucredit.rule.server.mapper.RuleExternalDatasourceMapper;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipFile;

/** Real engine HTTP/QL/async execution with in-memory configuration and a counting settlement adapter. */
public final class EngineProbe {
    private EngineProbe() { }

    private static class Bills extends RuleBillingService {
        int count;
        @Override public boolean recordApiExecution(RuleExternalApiConfig api, RuleExternalDatasource source,
                                                    boolean success, Long elapsed, String error) {
            count++;
            return true;
        }
    }

    private static <T> T lookup(Class<T> type, Object row) {
        Object mapper = Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (self, method, args) -> switch (method.getName()) {
                    case "selectById" -> row;
                    case "toString" -> type.getSimpleName();
                    case "hashCode" -> System.identityHashCode(self);
                    case "equals" -> self == args[0];
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        return type.cast(mapper);
    }

    private static ExternalApiInvokeService instance(RuleExternalApiConfig api, RuleExternalDatasource source,
                                                     Map<String,String> refs, Bills bills) {
        var service = new ExternalApiInvokeService();
        ReflectionTestUtils.setField(service, "apiConfigMapper", lookup(RuleExternalApiConfigMapper.class, api));
        ReflectionTestUtils.setField(service, "datasourceMapper", lookup(RuleExternalDatasourceMapper.class, source));
        ReflectionTestUtils.setField(service, "billingService", bills);
        ReflectionTestUtils.setField(service, "apiVariableService", new RuleVariableService() {
            @Override public Map<String,String> buildRefScriptNameMap(Long id) { return refs; }
        });
        return service;
    }

    private static JSONObject load(ZipFile archive, String name) throws Exception {
        try (var in = archive.getInputStream(archive.getEntry(name))) {
            return JSON.parseObject(in.readAllBytes(), JSONObject.class);
        }
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void compare(Map<String,Object> result, JSONObject sample) {
        require(Boolean.TRUE.equals(result.get("success")), "业务调用失败");
        for (Object raw : JSON.parseArray(sample.getString("expectedJson"))) {
            JSONObject assertion = (JSONObject) raw;
            Object value = result;
            for (Object key : assertion.getJSONArray("path")) {
                if (value instanceof Map<?,?> map && map.containsKey(key)) value = map.get(key);
                else if (value instanceof List<?> list && key instanceof Number index) value = list.get(index.intValue());
                else throw new AssertionError("断言路径缺失 " + assertion.get("path"));
            }
            boolean ok = switch (assertion.getString("op")) {
                case "eq" -> Objects.equals(value, assertion.get("value"))
                        || value instanceof Number a && assertion.get("value") instanceof Number b
                           && a.doubleValue() == b.doubleValue();
                case "reportPath" -> value instanceof String path && path.matches("/reports/[a-f0-9]{32}[.]json");
                case "between" -> value instanceof Number number
                        && number.doubleValue() >= assertion.getJSONArray("value").getDouble(0)
                        && number.doubleValue() <= assertion.getJSONArray("value").getDouble(1);
                default -> false;
            };
            require(ok, "断言失败 " + assertion.get("path"));
        }
    }

    private static class InterruptAfterReceipt extends Error {
        private static final long serialVersionUID = 1L;
    }

    private static void probeRecovery(ExternalApiInvokeService first, RuleExternalApiConfig api,
                                      RuleExternalDatasource source, Map<String,String> refs, Bills bills,
                                      JSONObject params) {
        params.put("request_id", "DEMO-PBOC-PASS-RESUME-" + UUID.randomUUID());
        int initial = bills.count;
        var plan = ExternalApiRequestPlan.prepare(api, params, Map.of(), refs);
        var committed = new AtomicReference<Map<String,Object>>();
        try {
            first.invokeCheckpointed(plan, null, point -> {
                if (Boolean.TRUE.equals(point.get("stepBilled")) && point.get("results") instanceof Map<?,?> steps
                        && steps.containsKey("receipt") && !steps.containsKey("report")) {
                    committed.set(new LinkedHashMap<>(point));
                    throw new InterruptAfterReceipt();
                }
            });
            throw new AssertionError("未观察到收费回执断点");
        } catch (InterruptAfterReceipt expected) {
            require(bills.count - initial == 1, "断点前收费次数无效");
        }
        var next = instance(api, source, refs, bills);
        var result = next.invokePending(plan, committed.get());
        Map<?,?> receipt = (Map<?,?>)((Map<?,?>)((Map<?,?>)committed.get().get("results")).get("receipt")).get("body");
        Map<?,?> body = (Map<?,?>)result.get("body");
        require(Boolean.TRUE.equals(result.get("success")) && ((Number)body.get("score")).intValue() == 700
                && Objects.equals(body.get("serial"), receipt.get("serial")) && bills.count - initial == 1,
                "跨实例续跑改变受理号、评分或计费次数");
        System.out.println("PASS recovery: second engine instance, same serial, one charge");
        for (String failure : List.of("BILLED-FAIL", "SCORE-FAIL")) {
            params.put("request_id", "DEMO-PBOC-" + failure + "-" + UUID.randomUUID());
            int before = bills.count;
            boolean failed;
            try {
                failed = !Boolean.TRUE.equals(next.invoke(api.getId(), params).get("success"));
            } catch (ExternalApiInvokeService.ApiInvokeException expected) {
                failed = true;
            }
            require(failed && bills.count - before == 1, failure + " 原费用或失败状态不符");
            System.out.println("PASS " + failure + ": one charge, explicit failure");
        }
    }

    public static void main(String[] args) throws Exception {
        var bindings = JSON.parseObject(Files.readString(Path.of(args[1])));
        try (var archive = new ZipFile(args[0])) {
            var refs = new HashMap<String,String>();
            for (var entries = archive.entries(); entries.hasMoreElements();) {
                String name = entries.nextElement().getName();
                if (name.startsWith("resources/VARIABLE/")) {
                    var row = load(archive, name);
                    refs.put(row.getString("key"), row.getJSONObject("configuration").getString("varCode"));
                }
            }
            for (int id = 1; id <= 8; id++) {
                var row = load(archive, "resources/EXTERNAL_API/" + id + ".json");
                var config = row.getJSONObject("configuration");
                if (bindings.containsKey(row.getString("key"))) config.putAll(bindings.getJSONObject(row.getString("key")));
                var api = config.toJavaObject(RuleExternalApiConfig.class);
                var owner = load(archive, "resources/EXTERNAL_DATASOURCE/" + api.getDatasourceId() + ".json");
                var source = owner.getJSONObject("configuration");
                source.putAll(bindings.getJSONObject(owner.getString("key")));
                source.put("baseUrl", args[2]);
                var ds = source.toJavaObject(RuleExternalDatasource.class);
                var bills = new Bills();
                var service = instance(api, ds, refs, bills);
                for (Object item : row.getJSONArray("pageSettings")) {
                    var sample = (JSONObject)item;
                    var params = JSON.parseObject(sample.getString("paramsJson"));
                    if (id == 7) params.put("request_id", params.getString("request_id") + "-" + UUID.randomUUID());
                    int initial = bills.count;
                    var result = service.invoke((long)id, params);
                    compare(result, sample);
                    if (id == 7) {
                        var steps = (Map<?,?>)result.get("steps");
                        var receipt = (Map<?,?>)((Map<?,?>)steps.get("receipt")).get("body");
                        require(bills.count - initial == (Boolean.TRUE.equals(receipt.get("billable")) ? 1 : 0),
                                "计费次数与最终回执不一致");
                    }
                }
                System.out.println("PASS " + api.getApiCode() + " cases=" + row.getJSONArray("pageSettings").size());
                if (id == 7) probeRecovery(service, api, ds, refs, bills,
                        JSON.parseObject(row.getJSONArray("pageSettings").getJSONObject(0).getString("paramsJson")));
            }
        }
    }
}
