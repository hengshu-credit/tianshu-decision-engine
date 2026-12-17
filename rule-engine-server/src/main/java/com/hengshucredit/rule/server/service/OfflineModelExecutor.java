package com.hengshucredit.rule.server.service;

import com.hengshucredit.rule.core.pmml.PMMLModelExecutor;
import com.hengshucredit.rule.model.entity.RuleModel;
import com.hengshucredit.rule.server.model.ModelFileFormat;
import com.hengshucredit.rule.server.service.onnx.OnnxModelExecutionService;
import com.hengshucredit.rule.server.service.onnx.OnnxRuntimeSessionManager;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Resource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Map;

/** 仅在输出缺失且输入全部就绪后进入。使用独立的本地推理会话，不共享生产任务池或模型缓存。 */
@Service
public class OfflineModelExecutor {
    @Resource private ModelFileStore modelFiles;
    @Value("${RULE_OFFLINE_PYTHON_ROOT:}") private String pythonRoot = "";
    private final ModelExecutionTimeoutExecutor pool = new ModelExecutionTimeoutExecutor(2, 16);
    private final PMMLModelExecutor pmml = new PMMLModelExecutor(4);
    private final OnnxRuntimeSessionManager sessions = new OnnxRuntimeSessionManager(2);
    private final OnnxModelExecutionService onnx = new OnnxModelExecutionService(sessions);

    public Map<String, Object> predict(RuleModel model, Map<String, Object> inputs) {
        int timeout = model.getExecutionTimeoutMs() == null ? RuleModelService.DEFAULT_EXECUTION_TIMEOUT_MS
                : model.getExecutionTimeoutMs();
        if (ModelFileFormat.PYTHON.equals(model.getModelFormat())) {
            return OfflinePythonWorker.predict(pythonRoot, model, inputs, timeout);
        }
        long start = System.nanoTime();
        byte[] bytes = ModelFileStore.localOnly(() -> ModelFileStore.bytes(modelFiles, model.getProjectId(),
                model.getModelFileName(), model.getModelFormat(), model.getModelContent(), model.getModelDigest()));
        long remaining = timeout - (System.nanoTime() - start) / 1_000_000;
        if (remaining <= 0) throw new IllegalStateException("读取本地模型制品超时");
        return pool.execute(() -> local(model, inputs, bytes), (int) remaining);
    }

    private Map<String, Object> local(RuleModel model, Map<String, Object> inputs, byte[] bytes) {
        return switch (model.getModelFormat()) {
            case "PMML" -> pmml.evaluateBytes(bytes, inputs);
            case "ONNX" -> onnx.execute(bytes, model.getModelConfig(), inputs);
            default -> throw new IllegalArgumentException("该格式不支持离线推理");
        };
    }

    @PreDestroy
    public void close() {
        pool.close();
        sessions.close();
        pmml.clearCache();
    }
}
