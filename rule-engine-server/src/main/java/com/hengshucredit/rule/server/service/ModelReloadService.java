package com.hengshucredit.rule.server.service;

import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.model.entity.RuleModelVersion;
import com.hengshucredit.rule.server.mapper.RuleModelMapper;
import com.hengshucredit.rule.server.mapper.RuleModelVersionMapper;
import com.hengshucredit.rule.server.service.onnx.OnnxModelExecutionService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Resource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** 发布节点在提交前按新快照预热，事务成功后通知其余节点加载同一版本。 */
@Service
public class ModelReloadService implements MessageListener {
    private static final Logger log = LoggerFactory.getLogger(ModelReloadService.class);
    private static final String CHANNEL = "rule:model:published";
    private final String node = UUID.randomUUID().toString();
    private final ThreadPoolExecutor loader = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(128), r -> { Thread t = new Thread(r, "published-model-loader"); t.setDaemon(true); return t; },
            new ThreadPoolExecutor.CallerRunsPolicy());
    @Resource private RuleModelMapper models;
    @Resource private RuleModelVersionMapper versions;
    @Resource private ModelFileStore files;
    @Resource private OnnxModelExecutionService onnx;
    @Resource @Lazy private RuleModelService service;
    @Resource private RedisMessageListenerContainer listeners;
    @Resource private StringRedisTemplate redis;
    @Value("${rule-engine.model.preload-on-publish:true}") private boolean preloadOnPublish;

    /** 订阅模型变更通知。 */
    @PostConstruct public void subscribe() { listeners.addMessageListener(this, new ChannelTopic(CHANNEL)); }
    /** 关闭模型重新加载，释放运行期间持有的资源。 */
    @PreDestroy public void close() { listeners.removeMessageListener(this); loader.shutdownNow(); }

    /**
     * 在模型发布后安排运行实例更新。调用入口见 {@code RuleModelService.publishWithBusinessVersion}。
     *
     * @param id 目标记录主键
     * @param version 需要定位的版本号
     */
    public void afterPublication(long id, int version) {
        Runnable broadcast = () -> {
            try { redis.convertAndSend(CHANNEL, node + ":" + id + ":" + version); }
            catch (RuntimeException error) { log.warn("无法广播模型热加载 modelId={} version={}", id, version, error); }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                private boolean prepared;
                /** 当前事务可读到自己的新快照，其他请求仍读取上次已提交版本。预热异常阻止提交。 */
                @Override public void beforeCommit(boolean readOnly) {
                    loadCurrent(id, version, false);
                    prepared = true;
                }
                /** 只广播已提交的版本。非标准事务适配器未触发预提交回调时仍在本地补载。 */
                @Override public void afterCommit() {
                    if (!prepared) enqueue(id, version, false);
                    broadcast.run();
                }
            });
        } else {
            loadCurrent(id, version, false);
            broadcast.run();
        }
    }

    /**
     * 接收消息并按内容分派处理。
     *
     * @param message 返回或记录的提示信息
     * @param pattern 模式
     */
    @Override public void onMessage(Message message, byte[] pattern) {
        String[] parts = new String(message.getBody(), StandardCharsets.UTF_8).split(":", -1);
        if (parts.length != 3 || node.equals(parts[0])) return;
        try { enqueue(Long.parseLong(parts[1]), Integer.parseInt(parts[2]), false); }
        catch (NumberFormatException error) { log.warn("忽略无效模型热加载通知"); }
    }

    /** 服务启动时预加载当前生效的PMML模型。应用收到相应事件后调用。 */
    @EventListener(ApplicationReadyEvent.class)
    public void preloadPmmlAtStartup() {
        for (RuleModel m : models.selectList(new QueryWrapper<RuleModel>().select("id","published_version")
                .eq("status", 1).eq("preload_on_startup", 1).gt("published_version", 0))) {
            enqueue(m.getId(), m.getPublishedVersion(), true);
        }
    }

    /**
     * 将模型加载工作提交给后台线程。供 {@code onMessage} 使用。
     *
     * @param id 目标记录主键
     * @param version 需要定位的版本号
     * @param startup 是否启动
     */
    private void enqueue(long id, int version, boolean startup) {
        try { loader.execute(() -> {
            try { loadCurrent(id, version, startup); }
            catch (RuntimeException | LinkageError error) { log.error("模型热加载失败 modelId={} version={}", id, version, error); }
        }); }
        catch (java.util.concurrent.RejectedExecutionException full) { log.warn("模型热加载队列不可用 modelId={} version={}",id,version); }
    }

    /**
     * 读取并加载当前生效的模型。调用入口见 {@code enqueue}。
     *
     * @param id 目标记录主键
     * @param version 需要定位的版本号
     * @param startup 是否启动
     */
    void loadCurrent(long id, int version, boolean startup) {
        RuleModel live = models.selectOne(new QueryWrapper<RuleModel>()
                .select("id","project_id","status","published_version").eq("id", id));
        if (live == null || !Objects.equals(live.getStatus(),1) || !Objects.equals(live.getPublishedVersion(),version)) return;
        var query = new QueryWrapper<RuleModelVersion>()
                .select("model_format","model_file_name","model_digest","model_content","model_config")
                .eq("model_id",id).eq("version",version).eq("status",1);
        if (startup) query.eq("model_format","PMML"); // ONNX 就绪检查使用已有的启动预热器。
        RuleModelVersion frozen = versions.selectOne(query);
        if (frozen == null || com.hengshucredit.rule.server.model.ModelFileFormat.PYTHON.equals(frozen.getModelFormat())) return;
        var config = frozen.getModelConfig() == null ? null : JSON.parseObject(frozen.getModelConfig());
        if (!startup && !(config != null && config.containsKey("preloadOnPublish")
                ? config.getBooleanValue("preloadOnPublish") : preloadOnPublish)) return;
        byte[] bytes = ModelFileStore.bytes(files, live.getProjectId(), frozen.getModelFileName(), frozen.getModelFormat(),
                frozen.getModelContent(), frozen.getModelDigest());
        if ("PMML".equals(frozen.getModelFormat())) service.preloadPmml(bytes);
        else if ("ONNX".equals(frozen.getModelFormat())) onnx.preloadWithOutcome(bytes, frozen.getModelConfig());
        log.info("已加载发布模型 modelId={} version={} format={}", id, version, frozen.getModelFormat());
    }
}
