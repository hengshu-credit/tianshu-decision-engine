package com.hengshucredit.rule.server.service;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;

/** 仅用于已授权日志的本次查询。按时间正序消费，同一条日志可多次到达一个节点。 */
final class RuleSetTraceActivity {
    private static final int MAX_BUCKETS = 50000;
    private static final int MAX_DETAILS = 20000;
    private static final int PER_PATH = 20;
    private final Map<String,Path> paths = new LinkedHashMap<>();
    private int buckets, details;
    private String id, time, period;
    private boolean success;
    private Long durationMs;

    private static final class Path {
        final Map<String,Totals> trend = new LinkedHashMap<>();
        final ArrayDeque<Detail> recent = new ArrayDeque<>();
        String lastId;
        boolean partial;
    }

    static class Totals {
        public int calls, evaluated, hit, roots, failedRoots;

        void count(boolean first, boolean success, Boolean decision) {
            calls++;
            if (first) {
                roots++;
                if (!success) failedRoots++;
            }
            if (decision != null) evaluated++;
            if (Boolean.TRUE.equals(decision)) hit++;
        }
    }

    static final class Detail extends Totals {
        public String id, createTime;
        public boolean success;
        public Long durationMs;
    }

    void start(String logId, LocalDateTime created, boolean ok, Long ms, ChronoUnit unit) {
        id = logId;
        time = created.toString().replace('T',' ');
        if (time.length() == 16) time += ":00";
        success = ok;
        durationMs = ms;
        period = switch (unit) {
            case HOURS -> time.substring(0,13) + ":00";
            case MONTHS -> time.substring(0,7);
            default -> time.substring(0,10);
        };
    }

    void reach(String pathId, Boolean decision) {
        if (id == null) return;
        Path path = paths.computeIfAbsent(pathId, k -> new Path());
        boolean first = !id.equals(path.lastId);
        path.lastId = id;
        Totals totals = path.trend.get(period);
        if (totals == null && buckets < MAX_BUCKETS) {
            totals = new Totals();
            path.trend.put(period, totals);
            buckets++;
        }
        if (totals != null) totals.count(first,success,decision);
        else path.partial = true;
        if (first) {
            if (path.recent.size() == PER_PATH || details >= MAX_DETAILS && !path.recent.isEmpty()) {
                path.recent.removeLast();
                details--;
            }
            if (details >= MAX_DETAILS) {
                path.partial = true;
                return;
            }
            Detail row = new Detail();
            row.id = id;
            row.createTime = time;
            row.success = success;
            row.durationMs = durationMs;
            path.recent.addFirst(row);
            details++;
        }
        if (!path.recent.isEmpty()) path.recent.getFirst().count(first,success,decision);
    }

    Map<String,Object> snapshot() {
        var data = new LinkedHashMap<String,Object>();
        paths.forEach((pathId, path) -> data.put(pathId,Map.of(
                "trend",path.trend, "recent",path.recent, "partial",path.partial)));
        return data;
    }
}
