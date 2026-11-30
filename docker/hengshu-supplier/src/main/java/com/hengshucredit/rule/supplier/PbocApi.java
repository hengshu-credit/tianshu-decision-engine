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

public final class PbocApi implements AutoCloseable {
    static final class Problem extends RuntimeException {
        final int status;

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

    private PbocApi(SupplierContext context) {
        this.context = context;
        this.store = new PbocStore(context);
        this.materials = new ApplicationMaterials(context);
    }

    public static PbocApi register(HttpServer server, SupplierContext context) throws Exception {
        var api = new PbocApi(context);
        api.store.recoverWorkers();
        for (String path :
                List.of(
                        "/pboc/auth",
                        "/pboc/apply",
                        "/pboc/status",
                        "/pboc/report",
                        "/model/score")) server.createContext(path, x -> api.handle(path, x));
        for (String name : List.of("live.jpg", "id.jpg")) {
            String path = "/fixtures/" + name;
            byte[] bytes;
            try (var in = PbocApi.class.getResourceAsStream(path)) {
                if (in == null) throw new IOException("missing " + path);
                bytes = in.readAllBytes();
            }
            server.createContext(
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

    public void close() {
        workers.shutdownNow();
    }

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

    private static String required(Map<String, ?> data, String name, int max) {
        Object v = data.get(name);
        if (!(v instanceof String text)
                || text.isBlank()
                || text.length() > max
                || text.codePoints().anyMatch(Character::isISOControl))
            throw new Problem(400, "INVALID_" + name.toUpperCase(java.util.Locale.ROOT));
        return text;
    }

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

    private PbocStore.Order lookup(String tenant, HttpExchange x) throws Exception {
        var q = SupplierHttp.query(x);
        if (q.containsKey("serial") == q.containsKey("request_id"))
            throw new Problem(400, "ONE_APPLICATION_IDENTIFIER_REQUIRED");
        boolean serial = q.containsKey("serial");
        return store.find(
                tenant, required(q, serial ? "serial" : "request_id", serial ? 32 : 128), serial);
    }

    private static String reportId(String serial) {
        return "report-" + serial;
    }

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
