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

/**
 * 客户端进程内的有界缓存。最新版按规则编码读取，固定版本由定义 ID 和业务版本绑定 ID 定位。
 * 本地 revision 标记并发变化，与服务端修订 ID 和业务版本号相互独立。
 */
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

    /**
     * 创建不附加预解析回调的缓存。
     *
     * @param maxSize 正整数，最多保留的条目数
     */
    public L1MemoryCache(int maxSize) {
        this(maxSize, rule -> {});
    }

    /**
     * 创建缓存，固定版本与最新版共享容量。
     *
     * @param maxSize 正整数，缓存最多保留的规则条目数
     * @param prepareRule 入缓存前为规则准备脚本和函数的回调，应与执行时使用同一个引擎
     */
    public L1MemoryCache(int maxSize, java.util.function.Consumer<CachedRule> prepareRule) {
        this.prepareRule = prepareRule;
        if (maxSize <= 0) {
            throw new IllegalArgumentException("L1 cache maxSize must be greater than zero");
        }
        this.maxSize = maxSize;
        this.cache = new ConcurrentHashMap<>(maxSize);
    }

    /**
     * 命中时更新访问顺序，不触发远程拉取。
     *
     * @param ruleCode 最新版的规则调用编码
     * @return 当前缓存条目或 null
     */
    public CachedRule get(String ruleCode) {
        CacheEntry entry = cache.get(ruleCode);
        if (entry == null) return null;
        entry.lastAccess = accessSequence.incrementAndGet();
        return entry.rule;
    }

    /**
     * 准备并尝试缓存规则。需要本次真正可执行的对象时调用 putAndGet。
     *
     * @param rule 服务端同步的规则及其版本信息
     */
    public void put(CachedRule rule) {
        putAndGet(rule);
    }

    /**
     * 返回比较修订后应执行的对象；未获缓存槽位的固定版本仍可用于本次执行。
     *
     * @param rule 本次拉取或推送的规则
     * @return 通过版本比较后可执行的对象，未必等于传入对象
     */
    public CachedRule putAndGet(CachedRule rule) {
        prepareRule.accept(rule);
        synchronized (cacheLock) {
            CachedRule admitted = admitPrepared(rule);
            refreshes.remove(rule.getRuleCode());
            recordChange(rule.getRuleCode());
            return admitted;
        }
    }

    /**
     * 持有缓存锁时比较版本并维护索引。容量不足时优先淘汰固定版本，固定版本不能挤掉最新版。
     *
     * @param rule 已完成脚本和函数准备的规则
     * @return 本次应执行的对象，即使固定版本未获缓存槽位也可返回
     */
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

    /**
     * 在发起 HTTP 请求前取得，用于识别请求返回期间已生效的本地变更。
     *
     * @return 本地变更序号，供同一次请求完成时合并快照使用
     */
    public long revision() {
        synchronized (cacheLock) { return revision; }
    }

    /**
     * 在锁内递增本地变更序号，超出容量时记下已丢弃记录的边界。
     *
     * @param key 最新版的规则编码或固定版本失效涉及的定义 ID
     */
    private void recordChange(Object key) {
        changes.remove(key);
        changes.put(key, ++revision);
        if (changes.size() > maxSize) {
            var iterator = changes.entrySet().iterator();
            forgottenThrough = iterator.next().getValue();
            iterator.remove();
        }
    }

    /**
     * 核对在途请求是否错过发布或撤销，超出可追溯范围也视为已变更。
     *
     * @param start 请求发起时的本地序号
     * @param code 规则调用编码
     * @param fixedDefinitionId 固定版本对应的定义 ID，查最新版时为 null
     * @return 需要重新确认结果时为 true
     */
    private boolean changedSince(long start, String code, Long fixedDefinitionId) {
        return start < forgottenThrough || changes.getOrDefault(code, 0L) > start
                || fixedDefinitionId != null && changes.getOrDefault(fixedDefinitionId, 0L) > start;
    }

    /**
     * 只接受发起回源后仍有效的响应。目标已被淘汰或变更记录已过期时重新向服务端确认。
     *
     * @param code 规则调用编码
     * @param fetch 按编码读取当前规则的函数
     * @return 已确认的规则，未找到时可能为空
     */
    public CachedRule load(String code, Function<String, CachedRule> fetch) {
        return load(code, null, null, () -> fetch.apply(code));
    }

    /**
     * 为规则间调用按稳定身份回源。请求返回后核对定义和绑定，避免拿错同名规则。
     *
     * @param definitionId 被调用规则的定义主键
     * @param bindingId 业务版本绑定主键，传 null 选择最新版
     * @param fetch 按上述两个 ID 拉取规则的回调
     * @return 本次应使用的规则，可能未占用缓存槽位
     * @throws IllegalStateException 两轮请求期间都出现无法消解的并发变更
     */
    public CachedRule loadById(Long definitionId, Long bindingId, BiFunction<Long, Long, CachedRule> fetch) {
        return load(null, definitionId, bindingId, () -> fetch.apply(definitionId, bindingId));
    }

    /**
     * 锁外拉取并准备规则，锁内核对变更。并发更新时优先使用当前条目，缺失则再拉取一次。
     *
     * @param code 按编码加载时的规则编码
     * @param definitionId 按 ID 加载时的规则定义主键
     * @param bindingId 固定版本的绑定 ID，null 代表最新版
     * @param fetch 已绑定查询条件的远程拉取函数
     * @return 可供本次执行的规则，未找到时可能为 null
     * @throws IllegalArgumentException 响应的定义或版本绑定与请求不符
     * @throws IllegalStateException 两次拉取期间均发生无法消解的变更
     */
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

    /**
     * 发布推送与显式刷新共享此入口，迟到的响应或异常都不能覆盖后续推送。
     *
     * @param code 待刷新的规则编码
     * @param fetch 已绑定目标编码的拉取函数
     * @return 刷新后应使用的条目，撤销时可能为空
     */
    public CachedRule refresh(String code, Supplier<CachedRule> fetch) {
        return refresh(code, null, fetch, false);
    }

    /**
     * 收到发布推送时使旧的固定版本缓存失效，并重新拉取。若最新推送的拉取失败，
     * 移除旧条目，让后续调用重新确认，避免继续执行已被替换的内容。
     *
     * @param code 最新版的调用编码
     * @param definitionId 发布事件携带的定义主键，用于关联固定版本
     * @param fetch 拉取新发布内容的函数
     * @return 本次刷新或较新推送留下的有效条目，缺失时为空
     */
    public CachedRule refreshPublished(String code, Long definitionId, Supplier<CachedRule> fetch) {
        return refresh(code, definitionId, fetch, true);
    }

    /**
     * 以请求对象标记当前刷新，阻止迟到响应覆盖新推送。发布刷新还会作废固定版本，失败时移除旧条目。
     *
     * @param code 待刷新编码
     * @param definitionId 发布事件的规则定义主键
     * @param fetch 读取最新发布内容的函数
     * @param published 是否由发布事件触发
     * @return 本次或后续刷新留下的有效条目，可能为 null
     */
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

    /**
     * 按稳定身份读取子规则，不自动发起回源。
     *
     * @param definitionId 被调用规则的定义主键
     * @param bindingId 业务版本绑定主键，传 null 查最新版
     * @return 选中版本的缓存对象或 null
     */
    public CachedRule getById(Long definitionId, Long bindingId) {
        synchronized (cacheLock) {
            String key = bindingId == null ? latestById.get(definitionId) : versionKey(definitionId, bindingId);
            return key == null ? null : get(key);
        }
    }

    /**
     * 使给定规则的固定版本失效，保留按编码读取的最新版。
     *
     * @param definitionId 发布事件关联的定义主键
     */
    public void invalidateVersions(Long definitionId) {
        synchronized (cacheLock) {
            if (definitionId != null) recordChange(definitionId);
            cache.entrySet().removeIf(entry -> entry.getValue().rule.isFixedVersion()
                    && java.util.Objects.equals(definitionId, entry.getValue().rule.getDefinitionId()));
        }
    }

    /**
     * 为固定版本生成独立于调用编码的缓存键。
     *
     * @param id 规则定义主键
     * @param binding 业务版本绑定主键
     * @return 组合两个 ID 的固定版本键
     */
    private static String versionKey(Long id, Long binding) { return "#version:" + id + ":" + binding; }
    /**
     * 在增量写入和全量替换时选用同一套缓存定位规则。
     *
     * @param rule 含版本类型和身份的规则
     * @return 固定版本组合键或最新版调用编码
     */
    private static String key(CachedRule rule) { return rule.isFixedVersion() ? versionKey(rule.getDefinitionId(), rule.getVersionBindingId()) : rule.getRuleCode(); }
    /**
     * 同一定义先比较业务版本，再比较同版本的绑定代次。
     *
     * @param incoming 新收到的规则
     * @param current 当前缓存中的规则
     * @return 能确认新规则更旧时为 true
     */
    private static boolean older(CachedRule incoming, CachedRule current) {
        if (incoming.getDefinitionId() == null || !java.util.Objects.equals(incoming.getDefinitionId(), current.getDefinitionId())) return false;
        // 服务端生产指针可经审批回指较小业务号。无指针信息的增量写入及固定绑定仍需防止乱序回退。
        if (!incoming.isFixedVersion() && incoming.isProductionSelection() && incoming.getVersion() != current.getVersion()) return false;
        return incoming.getVersion() < current.getVersion() || (incoming.getVersion() == current.getVersion()
                && incoming.getBindingGeneration() != null && current.getBindingGeneration() != null
                && incoming.getBindingGeneration() < current.getBindingGeneration());
    }

    /**
     * 撤销该编码关联的最新版和固定版本，同时标记在途拉取结果需要重新核对。
     *
     * @param ruleCode 要撤销的规则编码
     */
    public void remove(String ruleCode) {
        synchronized (cacheLock) {
            refreshes.remove(ruleCode);
            recordChange(ruleCode);
            cache.remove(ruleCode);
            latestById.values().removeIf(ruleCode::equals);
            cache.entrySet().removeIf(entry -> java.util.Objects.equals(ruleCode, entry.getValue().rule.getRuleCode()));
        }
    }

    /** 清空规则、反向索引和变更记录。清空前发出的请求不能直接写回旧快照。 */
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
     *
     * @param rules 已确认完整的规则集合，正在发起远程同步时请使用带起始序号的重载
     */
    public void replaceSnapshot(List<CachedRule> rules) {
        synchronized (cacheLock) { replaceSnapshot(rules, revision); }
    }

    /**
     * 合并全量拉取和同时到达的推送。先保留最新版的热门条目，剩余容量才存固定版本。
     * 在准备完成后一次性替换，避免读到半份快照。
     *
     * @param rules 服务端成功返回的完整列表，空列表表示没有规则，不能把请求失败转换为空列表
     * @param start 发起 HTTP 请求前读取的 {@link #revision()}，不可在收到响应后才取
     * @return false 表示期间的变更已无法可靠合并或有更新快照，本次结果被放弃
     */
    public boolean replaceSnapshot(List<CachedRule> rules, long start) {
        return replaceSnapshot(rules, start, publish -> { publish.run(); return true; });
    }

    /** 最后一步由调用方同时核对函数目录。拒绝时不运行发布动作，旧规则和反向索引均不变。 */
    public boolean replaceSnapshot(List<CachedRule> rules, long start,
                                   java.util.function.Predicate<Runnable> commit) {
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
            if (!commit.test(() -> cache = snapshot)) return false;
            latestById.clear();
            snapshot.forEach((key, value) -> { if (!value.rule.isFixedVersion() && value.rule.getDefinitionId() != null) latestById.put(value.rule.getDefinitionId(), key); });
            // 此快照请求开始前就在途的单规则刷新必须服从较新的完整快照。
            refreshes.keySet().removeIf(code -> !changedSince(start, code, null));
            snapshotRevision = ++revision;
            return true;
        }
    }

    /** {@return 最新版和固定版本实际占用的条目总数} */
    public int size() {
        return cache.size();
    }

    /** {@return 规则编码到当前业务版本号的映射，排除固定版本且不改变访问顺序} */
    public Map<String, Integer> getVersions() {
        ConcurrentHashMap<String, CacheEntry> snapshot = cache;
        Map<String, Integer> versions = new LinkedHashMap<>();
        snapshot.forEach((k, v) -> { if (!v.rule.isFixedVersion()) versions.put(k, v.rule.getVersion()); });
        return versions;
    }

    /**
     * 记录缓存条目的规则、准备时的身份快照和最近访问次序，供替换、复用及淘汰判断。
     */
    private static final class CacheEntry {
        private final CachedRule rule;
        private CachedRule.PreparationKey preparedFor;
        private volatile long lastAccess;

        /**
         * 初始化条目并记录访问顺序，供容量不足时选择淘汰对象。
         *
         * @param rule 将由缓存持有的规则
         * @param lastAccess 最近业务访问序号，新快照中的冷项可传零
         */
        private CacheEntry(CachedRule rule, long lastAccess) {
            this.rule = rule;
            this.lastAccess = lastAccess;
        }
    }
}
