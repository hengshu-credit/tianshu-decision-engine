package com.hengshucredit.rule.supplier;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 模拟征信的异步 HTTP 接口，负责机构认证、受理、材料核验调度、报告查询和评分交付。
 */
public final class PbocApi implements AutoCloseable {
    /**
     * 征信接口的可预期业务拒绝，携带公开错误码和 HTTP 状态。
     */
    static final class Problem extends RuntimeException {
        final int status;

        /**
         * 保存征信接口错误所使用的 HTTP 状态和公开错误码。
         *
         * @param status 本次HTTP响应状态码
         * @param code 返回调用方的受控错误码
         */
        Problem(int status, String code) {
            super(code);
            this.status = status;
        }
    }

    private final SupplierContext context;
    private final PbocStore store;
    private final ApplicationMaterials materials;
    private final ScheduledExecutorService workers =
            Executors.newScheduledThreadPool(
                    2,
                    task -> {
                        var thread = new Thread(task, "pboc-material-check");
                        thread.setDaemon(true);
                        return thread;
                    });

    /**
     * 为征信 API 初始化申请存储和材料核验服务。
     *
     * @param context 供应商服务运行上下文
     */
    private PbocApi(SupplierContext context) {
        this.context = context;
        this.store = new PbocStore(context);
        this.materials = new ApplicationMaterials(context);
    }

    /**
     * 恢复待处理任务，注册认证、申请、状态、报告及评分入口，并启动异步材料检查。
     *
     * @param server 接收接口路由的HTTP服务
     * @param context 供应商服务运行上下文
     * @return 已注册的征信服务实例
     * @throws Exception 状态恢复或内置示例图片加载失败
     */
    public static PbocApi register(HttpServer server, SupplierContext context) throws Exception {
        var api = new PbocApi(context);
        api.store.recoverWorkers();
        for (String path :
                List.of(
                        "/pboc/auth",
                        "/pboc/apply",
                        "/pboc/status",
                        "/pboc/report",
                        "/model/score")) SupplierHttp.register(server, path, x -> api.handle(path, x));
        for (String name : List.of("live.jpg", "id.jpg")) {
            String path = "/fixtures/" + name;
            byte[] bytes;
            try (var in = PbocApi.class.getResourceAsStream(path)) {
                if (in == null) throw new IOException("missing " + path);
                bytes = in.readAllBytes();
            }
            SupplierHttp.register(server,
                    path,
                    x -> {
                        try {
                            if (!"GET".equals(x.getRequestMethod())
                                    || !path.equals(x.getRequestURI().getRawPath())) {
                                SupplierHttp.send(x, context, 404, Map.of("code", "NOT_FOUND"));
                                return;
                            }
                            x.getResponseHeaders().set("Content-Type", "image/jpeg");
                            x.sendResponseHeaders(200, bytes.length);
                            try (var out = x.getResponseBody()) {
                                out.write(bytes);
                            }
                        } finally {
                            x.close();
                        }
                    });
        }
        for (int i = 0; i < 2; i++)
            api.workers.scheduleWithFixedDelay(
                    api::processPending, 500, 1000, TimeUnit.MILLISECONDS);
        return api;
    }

    /**
     * 中断待处理材料任务并停止后续轮询。
     */
    public void close() {
        workers.shutdownNow();
    }

    /**
     * 根据路由校验 HTTP 方法和机构令牌，将业务错误转换为受控状态并统一关闭请求。
     *
     * @param path 注册时指定的精确接口路径
     * @param x 当前HTTP请求与响应上下文
     * @throws IOException 无法写出业务响应
     */
    private void handle(String path, HttpExchange x) throws IOException {
        try {
            if (!path.equals(x.getRequestURI().getRawPath())) throw new Problem(404, "NOT_FOUND");
            boolean read = path.equals("/pboc/status") || path.equals("/pboc/report");
            if (!(read ? "GET" : "POST").equals(x.getRequestMethod()))
                throw new Problem(405, "METHOD_NOT_ALLOWED");
            Map<String, ?> result;
            if (path.equals("/pboc/auth")) result = login(x);
            else {
                String auth = x.getRequestHeaders().getFirst("Authorization");
                String tenant =
                        store.authenticate(
                                auth != null && auth.startsWith("Bearer ")
                                        ? auth.substring(7)
                                        : null);
                if (tenant == null) throw new Problem(401, "INVALID_TOKEN");
                result =
                        switch (path) {
                            case "/pboc/apply" -> apply(tenant, SupplierHttp.body(x, context));
                            case "/pboc/status" -> status(lookup(tenant, x));
                            case "/pboc/report" -> report(tenant, lookup(tenant, x));
                            case "/model/score" -> score(tenant, SupplierHttp.body(x, context));
                            default -> throw new Problem(404, "NOT_FOUND");
                        };
            }
            SupplierHttp.send(x, context, 200, result);
        } catch (Problem issue) {
            SupplierHttp.send(x, context, issue.status, Map.of("code", issue.getMessage()));
        } catch (IllegalArgumentException invalid) {
            SupplierHttp.send(x, context, 400, Map.of("code", "INVALID_REQUEST"));
        } catch (Exception failed) {
            System.err.println(
                    "pboc endpoint " + path + " failed: " + failed.getClass().getSimpleName());
            SupplierHttp.send(x, context, 503, Map.of("code", "SUPPLIER_UNAVAILABLE"));
        } finally {
            x.close();
        }
    }

    /**
     * 按机构检查 Basic 凭据并签发五分钟有效的征信令牌。
     *
     * @param x 当前HTTP请求与响应上下文
     * @return 包含令牌、类型及有效秒数的响应
     * @throws Exception 鉴权失败或令牌无法持久化
     */
    private Map<String, Object> login(HttpExchange x) throws Exception {
        for (String tenant : context.tenantIds()) {
            String user = tenant.equals(context.tenant()) ? "pboc_client" : tenant + "_pboc_client";
            if (SupplierHttp.basicUser(x, user, context.secret(tenant, "pboc")) != null)
                return Map.of(
                        "code",
                        "OK",
                        "token_type",
                        "Bearer",
                        "expires_in",
                        300,
                        "access_token",
                        store.token(tenant));
        }
        throw new Problem(401, "INVALID_CREDENTIALS");
    }

    /**
     * 校验申请人字段、照片地址、两份不同的文件路径及可选摘要后持久受理。
     *
     * @param tenant 已验证的机构标识
     * @param payload 提交的申请与材料信息
     * @return 受理状态及可供轮询的流水号
     * @throws Exception 字段无效或申请保存失败
     */
    private Map<String, Object> apply(String tenant, Map<String, Object> payload) throws Exception {
        var app = new LinkedHashMap<String, String>();
        for (String field :
                List.of(
                        "request_id",
                        "name",
                        "idcard_no",
                        "mobile_no",
                        "live_photo_url",
                        "id_photo_url",
                        "authorization_path",
                        "guarantee_path")) {
            String value =
                    required(
                            payload,
                            field,
                            field.endsWith("_url") ? 2048 : field.endsWith("_path") ? 512 : 128);
            if (field.endsWith("_url")) materials.photoUri(value);
            if (field.endsWith("_path")) ApplicationMaterials.checkPath(value);
            app.put(field, value);
        }
        if (app.get("authorization_path").equals(app.get("guarantee_path")))
            throw new Problem(400, "DISTINCT_DOCUMENTS_REQUIRED");
        for (String field :
                List.of(
                        "live_photo_sha256",
                        "id_photo_sha256",
                        "authorization_sha256",
                        "guarantee_sha256")) {
            if (payload.get(field) == null) continue;
            String hash = required(payload, field, 64);
            if (!hash.matches("[a-fA-F0-9]{64}")) throw new Problem(400, "INVALID_DIGEST");
            app.put(field, hash.toLowerCase(java.util.Locale.ROOT));
        }
        return Map.of("code", "ACCEPTED", "serial", store.submit(tenant, app));
    }

    /**
     * 校验指定字段为非空文本，限制长度并拒绝控制字符。
     *
     * @param data 请求字段映射
     * @param name 必填属性名
     * @param max 最大允许文本长度
     * @return 校验通过的原文
     */
    private static String required(Map<String, ?> data, String name, int max) {
        Object v = data.get(name);
        if (!(v instanceof String text)
                || text.isBlank()
                || text.length() > max
                || text.codePoints().anyMatch(Character::isISOControl))
            throw new Problem(400, "INVALID_" + name.toUpperCase(java.util.Locale.ROOT));
        return text;
    }

    /**
     * 每轮最多领取十六笔待处理申请，核实材料后保存报告和回执，暂时故障最多尝试三次。
     */
    private void processPending() {
        try {
            for (int batch = 0; batch < 16; batch++) {
                var claim = store.claim();
                if (claim == null) return;
                try {
                    var snapshot =
                            materials.inspect(claim.tenant(), claim.serial(), claim.request());
                    var data = CreditModel.scenario(claim.request().get("request_id"));
                    if (!data.found())
                        saveFile(claim.tenant(), claim.serial(), false, null, null, null);
                    store.complete(claim, snapshot, data);
                } catch (ApplicationMaterials.MaterialFailure invalid) {
                    store.fail(
                            claim, invalid.getMessage(), invalid.retryable && claim.attempt() < 3);
                } catch (Exception unavailable) {
                    store.fail(claim, "MATERIAL_UNAVAILABLE", claim.attempt() < 3);
                }
            }
        } catch (Exception failed) {
            System.err.println("pboc material worker: " + failed.getClass().getSimpleName());
        }
    }

    /**
     * 将兼容旧格式的报告序列化并按机构和流水号发布到 SFTP。
     *
     * @param tenant 已验证的机构标识
     * @param serial 机构申请的受理流水号
     * @param found 本次是否命中报告
     * @param report 已确认的征信报告字段
     * @param score 已确认的评分，缺失时为空
     * @param version 对应的模型版本
     * @throws Exception 报告编码或发布失败
     */
    private void saveFile(
            String tenant,
            String serial,
            boolean found,
            Map<String, Object> report,
            Integer score,
            String version)
            throws Exception {
        context.files()
                .writeReport(
                        tenant,
                        serial + ".json",
                        context.json()
                                .writeValueAsBytes(
                                        PbocStore.compatibleFile(
                                                serial, found, report, score, version)));
    }

    /**
     * 要求查询请求只提供流水号或业务请求号之一，按已认证机构查找。
     *
     * @param tenant 已验证的机构标识
     * @param x 当前HTTP请求与响应上下文
     * @return 匹配的征信申请及冻结数据
     * @throws Exception 查询标识无效或申请不可用
     */
    private PbocStore.Order lookup(String tenant, HttpExchange x) throws Exception {
        var q = SupplierHttp.query(x);
        if (q.containsKey("serial") == q.containsKey("request_id"))
            throw new Problem(400, "ONE_APPLICATION_IDENTIFIER_REQUIRED");
        boolean serial = q.containsKey("serial");
        return store.find(
                tenant, required(q, serial ? "serial" : "request_id", serial ? 32 : 128), serial);
    }

    /**
     * 为状态查询及评分校验生成一致的报告标识。
     *
     * @param serial 机构申请的受理流水号
     * @return 以 report 前缀和流水号组成的报告 ID
     */
    private static String reportId(String serial) {
        return "report-" + serial;
    }

    /**
     * 根据材料核验阶段生成状态，完成后附计费回执及命中信息。
     *
     * @param order 当前机构的申请记录
     * @return 适合轮询的申请状态响应
     */
    private static Map<String, Object> status(PbocStore.Order order) {
        var result = new LinkedHashMap<String, Object>();
        result.put("code", order.state());
        result.put("serial", order.serial());
        if ("ERROR".equals(order.state())) {
            result.put("reason", order.error());
            result.put("billable", false);
            return result;
        }
        if (!"READY".equals(order.state())) return result;
        result.put("billable", order.billable());
        result.put("receiptId", "receipt-" + order.serial());
        result.put("reportFound", order.found());
        if (!order.found()) {
            result.put("report_path", "/reports/" + order.serial() + ".json");
            result.put("report", null);
            result.put("score", null);
            result.put("modelVersion", null);
        }
        return result;
    }

    /**
     * 在有报告时首次触发异步交付，后续轮询根据就绪时间及模拟失败标志返回结果。
     *
     * @param tenant 已验证的机构标识
     * @param order 已查询的申请状态及报告数据
     * @return 等待、失败、未命中或可用报告
     * @throws Exception 交付状态更新或查询失败
     */
    private Map<String, Object> report(String tenant, PbocStore.Order order) throws Exception {
        if (!"READY".equals(order.state()) || !order.found()) return status(order);
        if (order.reportReady() == null) {
            store.startDelivery(tenant, order.serial());
            return Map.of("code", "PENDING", "serial", order.serial());
        }
        if (order.reportReady() > System.currentTimeMillis())
            return Map.of("code", "PENDING", "serial", order.serial());
        if (order.deliveryFailed())
            return Map.of("code", "REPORT_FAILED", "serial", order.serial());
        var result = status(order);
        result.put("reportId", reportId(order.serial()));
        result.put("reportVersion", order.reportVersion());
        result.put("report", order.report());
        return result;
    }

    /**
     * 核对报告身份、版本、内容及模型版本后读取确认分数并发布兼容文件。
     *
     * @param tenant 已验证的机构标识
     * @param payload 调用方提交的报告和版本信息
     * @return 包含评分、缺失字段、报告路径及版本的响应
     * @throws Exception 报告不可交付、契约不匹配或评分写入失败
     */
    private Map<String, Object> score(String tenant, Map<String, Object> payload) throws Exception {
        var order = store.find(tenant, required(payload, "serial", 32), true);
        if (!"READY".equals(order.state())
                || !order.found()
                || order.reportReady() == null
                || order.reportReady() > System.currentTimeMillis()
                || order.deliveryFailed()) throw new Problem(409, "REPORT_NOT_DELIVERABLE");
        if (!reportId(order.serial()).equals(payload.get("reportId"))
                || !order.reportVersion().equals(payload.get("reportVersion"))
                || !order.weights().version().equals(payload.get("modelVersion"))
                || !order.report().equals(payload.get("report")))
            throw new Problem(422, "REPORT_OR_VERSION_MISMATCH");
        if (order.scoreFailed()) throw new Problem(503, "SCORE_FAILED");
        var value = store.confirmedScore(order);
        saveFile(
                tenant,
                order.serial(),
                true,
                order.report(),
                value.score(),
                order.weights().version());
        var result = status(order);
        result.put("reportId", reportId(order.serial()));
        result.put("reportVersion", order.reportVersion());
        result.put("report", order.report());
        result.put("report_path", "/reports/" + order.serial() + ".json");
        result.put("score", value.score());
        result.put("modelVersion", order.weights().version());
        result.put("missingFields", value.missingFields());
        return result;
    }
}
