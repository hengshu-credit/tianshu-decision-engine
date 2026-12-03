package com.hengshucredit.rule.client.cache;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.Comparator;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;

public class L1MemoryCache {

    private static final Logger log = LoggerFactory.getLogger(L1MemoryCache.class);
    private final Object cacheLock = new Object();
    private volatile ConcurrentHashMap<String, CacheEntry> cache;
    private final AtomicLong accessSequence = new AtomicLong();
    private final Map<Long, String> latestById = new LinkedHashMap<>();
    // 只保留最近 maxSize 个发布/撤销标记。超出记录范围的旧请求必须重新取数。
    private final LinkedHashMap<Object, Long> changes = new LinkedHashMap<>();
    private long revision;
    private long forgottenThrough;
    private long snapshotRevision;
    private final Map<String, Object> refreshes = new LinkedHashMap<>();
    private final int maxSize;
    private final java.util.function.Consumer<CachedRule> prepareRule;

    public L1MemoryCache(int maxSize) {
        this(maxSize, rule -> {});
    }

    public L1MemoryCache(int maxSize, java.util.function.Consumer<CachedRule> prepareRule) {
        this.prepareRule = prepareRule;
        if (maxSize <= 0) {
            throw new IllegalArgumentException("L1 cache maxSize must be greater than zero");
        }
        this.maxSize = maxSize;
        this.cache = new ConcurrentHashMap<>(maxSize);
    }

    public CachedRule get(String ruleCode) {
        CacheEntry entry = cache.get(ruleCode);
        if (entry == null) return null;
        entry.lastAccess = accessSequence.incrementAndGet();
        return entry.rule;
    }

    public void put(CachedRule rule) {
        putAndGet(rule);
    }

    /** 返回比较修订后应执行的对象；未获缓存槽位的固定版本仍可用于本次执行。 */
    public CachedRule putAndGet(CachedRule rule) {
        prepareRule.accept(rule);
        synchronized (cacheLock) {
            CachedRule admitted = admitPrepared(rule);
            refreshes.remove(rule.getRuleCode());
            recordChange(rule.getRuleCode());
            return admitted;
        }
    }

    private CachedRule admitPrepared(CachedRule rule) {
        String key = key(rule);
        CacheEntry old = cache.get(key);
        if (old != null && older(rule, old.rule)) return old.rule;
        var preparedFor = rule.preparationKey();
        if (cache.size() >= maxSize && !cache.containsKey(key)) {
            String toEvict;
            if (rule.isFixedVersion()) {
                // 固定版本不能挤掉按最新版执行的规则；固定版本未占用槽位时直接放弃缓存，
                // 调用方仍会使用本次回源得到的对象，不影响指定版本语义。
                toEvict = cache.entrySet().stream()
                        .filter(entry -> entry.getValue().rule.isFixedVersion())
                        .min(Comparator.comparingLong(entry -> entry.getValue().lastAccess))
                        .map(Map.Entry::getKey)
                        .orElse(null);
                if (toEvict == null) {
                    log.debug("L1 cache is full of latest rules; fixed version is not admitted: {}", key);
                    return rule;
                }
            } else {
                // 新的最新版优先回收固定版本，只有没有固定版本时才回收最新版冷项。
                toEvict = cache.entrySet().stream()
                        .min(Comparator.comparing((Map.Entry<String, CacheEntry> entry) -> entry.getValue().rule.isFixedVersion() ? 0 : 1)
                                .thenComparingLong(entry -> entry.getValue().lastAccess))
                        .orElseThrow().getKey();
            }
            cache.remove(toEvict);
            latestById.values().removeIf(toEvict::equals);
            log.debug("L1 cache evicted: {}", toEvict);
        }
        CacheEntry admitted = new CacheEntry(rule, accessSequence.incrementAndGet());
        admitted.preparedFor = preparedFor;
        cache.put(key, admitted);
        if (old != null && !old.rule.isFixedVersion()
                && !java.util.Objects.equals(old.rule.getDefinitionId(), rule.getDefinitionId())) {
            latestById.remove(old.rule.getDefinitionId(), key);
        }
        if (!rule.isFixedVersion() && rule.getDefinitionId() != null) latestById.put(rule.getDefinitionId(), key);
        return rule;
    }

    /** 在发起 HTTP 请求前取得，用于识别请求返回期间已生效的本地变更。 */
    public long revision() {
        synchronized (cacheLock) { return revision; }
    }

    private void recordChange(Object key) {
        changes.remove(key);
        changes.put(key, ++revision);
        if (changes.size() > maxSize) {
            var iterator = changes.entrySet().iterator();
            forgottenThrough = iterator.next().getValue();
            iterator.remove();
        }
    }

    private boolean changedSince(long start, String code, Long fixedDefinitionId) {
        return start < forgottenThrough || changes.getOrDefault(code, 0L) > start
                || fixedDefinitionId != null && changes.getOrDefault(fixedDefinitionId, 0L) > start;
    }

    /** 只接受发起回源后仍有效的响应。目标已被淘汰或变更记录已过期时重新向服务端确认。 */
    public CachedRule load(String code, Function<String, CachedRule> fetch) {
        return load(code, null, null, () -> fetch.apply(code));
    }

    public CachedRule loadById(Long definitionId, Long bindingId, BiFunction<Long, Long, CachedRule> fetch) {
        return load(null, definitionId, bindingId, () -> fetch.apply(definitionId, bindingId));
    }

    private CachedRule load(String code, Long definitionId, Long bindingId, Supplier<CachedRule> fetch) {
        for (int attempt = 0; attempt < 2; attempt++) {
            long start = revision();
            CachedRule loaded = fetch.get();
            if (loaded != null && definitionId != null && (!definitionId.equals(loaded.getDefinitionId())
                    || bindingId != null && !bindingId.equals(loaded.getVersionBindingId()))) {
                throw new IllegalArgumentException("指定规则版本不存在或不可访问: " + definitionId + ":" + bindingId);
            }
            if (loaded != null) prepareRule.accept(loaded);
            synchronized (cacheLock) {
                String actualCode = loaded == null ? code : loaded.getRuleCode();
                if (start >= snapshotRevision && !changedSince(start, actualCode, bindingId == null ? null : definitionId)) {
                    if (loaded != null) return admitPrepared(loaded);
                    return definitionId == null ? get(code) : getById(definitionId, bindingId);
                }
                CachedRule current = definitionId == null ? get(code) : getById(definitionId, bindingId);
                if (current != null) return current;
            }
        }
        throw new IllegalStateException("规则加载期间持续变更，请重试");
    }

    /** 发布推送与显式刷新共享此入口，迟到的响应或异常都不能覆盖后续推送。 */
    public CachedRule refresh(String code, Supplier<CachedRule> fetch) {
        return refresh(code, null, fetch, false);
    }

    public CachedRule refreshPublished(String code, Long definitionId, Supplier<CachedRule> fetch) {
        return refresh(code, definitionId, fetch, true);
    }

    private CachedRule refresh(String code, Long definitionId, Supplier<CachedRule> fetch, boolean published) {
        Object request = new Object();
        synchronized (cacheLock) {
            if (published) invalidateVersions(definitionId);
            refreshes.put(code, request);
            recordChange(code);
        }
        try {
            CachedRule loaded = fetch.get();
            if (loaded != null) prepareRule.accept(loaded);
            synchronized (cacheLock) {
                if (refreshes.get(code) != request) return get(code);
                if (loaded == null) {
                    remove(code);
                    return null;
                }
                CachedRule current = admitPrepared(loaded);
                recordChange(code);
                return current;
            }
        } catch (RuntimeException failure) {
            synchronized (cacheLock) {
                if (published && refreshes.get(code) == request) remove(code);
            }
            throw failure;
        } finally {
            synchronized (cacheLock) { refreshes.remove(code, request); }
        }
    }

    public CachedRule getById(Long definitionId, Long bindingId) {
        synchronized (cacheLock) {
            String key = bindingId == null ? latestById.get(definitionId) : versionKey(definitionId, bindingId);
            return key == null ? null : get(key);
        }
    }

    public void invalidateVersions(Long definitionId) {
        synchronized (cacheLock) {
            if (definitionId != null) recordChange(definitionId);
            cache.entrySet().removeIf(entry -> entry.getValue().rule.isFixedVersion()
                    && java.util.Objects.equals(definitionId, entry.getValue().rule.getDefinitionId()));
        }
    }

    private static String versionKey(Long id, Long binding) { return "#version:" + id + ":" + binding; }
    private static String key(CachedRule rule) { return rule.isFixedVersion() ? versionKey(rule.getDefinitionId(), rule.getVersionBindingId()) : rule.getRuleCode(); }
    private static boolean older(CachedRule incoming, CachedRule current) {
        if (incoming.getDefinitionId() == null || !java.util.Objects.equals(incoming.getDefinitionId(), current.getDefinitionId())) return false;
        return incoming.getVersion() < current.getVersion() || (incoming.getVersion() == current.getVersion()
                && incoming.getBindingGeneration() != null && current.getBindingGeneration() != null
                && incoming.getBindingGeneration() < current.getBindingGeneration());
    }

    public void remove(String ruleCode) {
        synchronized (cacheLock) {
            refreshes.remove(ruleCode);
            recordChange(ruleCode);
            cache.remove(ruleCode);
            latestById.values().removeIf(ruleCode::equals);
            cache.entrySet().removeIf(entry -> java.util.Objects.equals(ruleCode, entry.getValue().rule.getRuleCode()));
        }
    }

    public void clear() {
        synchronized (cacheLock) {
            forgottenThrough = ++revision;
            changes.clear();
            refreshes.clear();
            cache.clear();
            latestById.clear();
        }
    }

    /**
     * 使用服务端成功返回的完整快照原子替换本地缓存。
     * 构建快照过程中不会触碰当前缓存，避免同步失败或构建异常时丢失已缓存规则。
     */
    public void replaceSnapshot(List<CachedRule> rules) {
        synchronized (cacheLock) { replaceSnapshot(rules, revision); }
    }

    public boolean replaceSnapshot(List<CachedRule> rules, long start) {
        if (rules == null) {
            throw new IllegalArgumentException("Rule snapshot must not be null");
        }
        synchronized (cacheLock) {
            if (start < forgottenThrough || start < snapshotRevision) return false;
            Map<String, CacheEntry> incoming = new LinkedHashMap<>();
            for (CachedRule rule : rules) {
                if (rule == null || rule.getRuleCode() == null) {
                    continue;
                }
                if (changedSince(start, rule.getRuleCode(), rule.isFixedVersion() ? rule.getDefinitionId() : null)) continue;
                CacheEntry prior = cache.get(key(rule));
                incoming.put(key(rule), new CacheEntry(prior != null && older(rule, prior.rule) ? prior.rule : rule, 0));
            }
            // 旧快照中的已撤销项保持缺席，同编码重发或新发布的项保留推送后的对象。
            cache.forEach((key, entry) -> {
                if (changedSince(start, entry.rule.getRuleCode(), entry.rule.isFixedVersion() ? entry.rule.getDefinitionId() : null)) {
                    incoming.put(key, entry);
                }
            });
            // 同步请求和 getVersions 不计为业务访问；保留热度但必须使用本次快照中的内容。
            incoming.forEach((code, entry) -> {
                CacheEntry previous = cache.get(code);
                if (previous != null) entry.lastAccess = previous.lastAccess;
            });
            Comparator<Map.Entry<String, CacheEntry>> hottest = Comparator.comparingLong(
                    (Map.Entry<String, CacheEntry> entry) -> entry.getValue().lastAccess).reversed();
            List<Map.Entry<String, CacheEntry>> latest = incoming.entrySet().stream()
                    .filter(entry -> !entry.getValue().rule.isFixedVersion())
                    .sorted(hottest)
                    .toList();
            List<Map.Entry<String, CacheEntry>> fixed = incoming.entrySet().stream()
                    .filter(entry -> entry.getValue().rule.isFixedVersion())
                    .sorted(hottest)
                    .toList();
            // 最新版是按 ruleCode 执行的默认路径，固定版本只占用剩余容量，不能反过来挤掉最新版。
            List<Map.Entry<String, CacheEntry>> retained = new java.util.ArrayList<>(
                    latest.subList(0, Math.min(maxSize, latest.size())));
            if (retained.size() < maxSize) {
                retained.addAll(fixed.subList(0, Math.min(maxSize - retained.size(), fixed.size())));
            }
            ConcurrentHashMap<String, CacheEntry> snapshot = new ConcurrentHashMap<>(maxSize);
            for (var entry : retained) {
                CachedRule rule = entry.getValue().rule;
                CacheEntry prior = cache.get(entry.getKey());
                var preparedFor = rule.preparationKey();
                if (prior != null && preparedFor.equals(prior.preparedFor)) {
                    rule.setPreparedScript(prior.rule.getPreparedScript());
                    rule.setPreparedFunctions(prior.rule.getPreparedFunctions());
                } else {
                    prepareRule.accept(rule);
                }
                entry.getValue().preparedFor = preparedFor;
                snapshot.put(entry.getKey(), entry.getValue());
            }
            cache = snapshot;
            latestById.clear();
            snapshot.forEach((key, value) -> { if (!value.rule.isFixedVersion() && value.rule.getDefinitionId() != null) latestById.put(value.rule.getDefinitionId(), key); });
            // 此快照请求开始前就在途的单规则刷新必须服从较新的完整快照。
            refreshes.keySet().removeIf(code -> !changedSince(start, code, null));
            snapshotRevision = ++revision;
            return true;
        }
    }

    public int size() {
        return cache.size();
    }

    public Map<String, Integer> getVersions() {
        ConcurrentHashMap<String, CacheEntry> snapshot = cache;
        Map<String, Integer> versions = new LinkedHashMap<>();
        snapshot.forEach((k, v) -> { if (!v.rule.isFixedVersion()) versions.put(k, v.rule.getVersion()); });
        return versions;
    }

    private static final class CacheEntry {
        private final CachedRule rule;
        private CachedRule.PreparationKey preparedFor;
        private volatile long lastAccess;

        private CacheEntry(CachedRule rule, long lastAccess) {
            this.rule = rule;
            this.lastAccess = lastAccess;
        }
    }
}
