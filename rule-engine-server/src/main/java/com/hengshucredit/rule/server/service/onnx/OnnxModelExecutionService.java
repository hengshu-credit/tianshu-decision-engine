package com.hengshucredit.rule.server.service.onnx;

import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 解析 ONNX 任务和设备配置，将通用张量模型或预设图像任务分派给对应执行器。 */
@Service
public class OnnxModelExecutionService {

    private final OnnxRuntimeSessionManager sessionManager;

    /**
     * 注入由预热和在线调用共同使用的会话管理器。
     *
     * @param sessionManager 按模型内容与设备配置复用会话的管理器
     */
    public OnnxModelExecutionService(OnnxRuntimeSessionManager sessionManager) {
        this.sessionManager = sessionManager;
    }

    /**
     * 仅要求会话已加载时调用，加载失败会向上抛出异常。
     *
     * @param modelBytes ONNX模型文件的完整字节
     * @param configJson 模型保存的任务和设备配置JSON
     */
    public void preload(byte[] modelBytes, String configJson) {
        preloadWithOutcome(modelBytes, configJson);
    }

    /**
     * 按任务配置预建会话，同时检查指定设备是否已回退到 CPU。
     *
     * @param modelBytes ONNX模型文件的完整字节
     * @param configJson 模型保存的任务和设备配置JSON
     * @return 正常就绪或已切换到 CPU 的预热结果
     */
    public PreloadOutcome preloadWithOutcome(byte[] modelBytes, String configJson) {
        OnnxTaskConfig config = OnnxTaskConfig.parse(configJson);
        sessionManager.session(modelBytes, config.getRuntimeConfig());
        return sessionManager.usesCpuFallback(modelBytes, config.getRuntimeConfig())
                ? PreloadOutcome.CPU_FALLBACK : PreloadOutcome.READY;
    }

    /**
     * 通用任务按原生节点名运行，图像任务根据预设解析图片和检测框后交由专用执行器。
     *
     * @param modelBytes ONNX模型文件的完整字节
     * @param configJson 模型保存的任务和设备配置JSON
     * @param params 按任务输入字段组织的请求参数
     * @return 通用节点结果或对应任务定义的逻辑输出
     */
    public Map<String, Object> execute(byte[] modelBytes, String configJson, Map<String, Object> params) {
        OnnxTaskConfig config = OnnxTaskConfig.parse(configJson);
        if (config.getTaskType() == OnnxTaskType.GENERIC) {
            return new GenericOnnxExecutor(sessionManager).execute(modelBytes, config.getRuntimeConfig(), params);
        }
        String image = image(params);
        switch (config.getTaskType()) {
            case YUNET_FACE_DETECTION:
                Map<String, Object> yunet = new LinkedHashMap<>();
                yunet.put("faces", new YunetFaceDetectionExecutor(sessionManager, config.getRuntimeConfig())
                        .detect(modelBytes, image, config));
                return yunet;
            case FACENOX_ANTISPOOF:
                return new FacenoxAntispoofExecutor(sessionManager, config.getRuntimeConfig())
                        .execute(modelBytes, image, faces(params));
            case MN3_ANTISPOOF:
                return new Mn3AntispoofExecutor(sessionManager, config.getRuntimeConfig())
                        .execute(modelBytes, image, faces(params));
            case SCRFD_FACE_DETECTION:
                return new ScrfdFaceDetectionExecutor(sessionManager, config.getRuntimeConfig())
                        .execute(modelBytes, image, config);
            case ARCFACE_RECOGNITION:
                return new ArcFaceRecognitionExecutor(sessionManager, config.getRuntimeConfig())
                        .execute(modelBytes, image, faces(params));
            case LANDMARK_2D106:
                return new LandmarkExecutor(sessionManager, false, config.getRuntimeConfig())
                        .execute(modelBytes, image, faces(params));
            case LANDMARK_3D68:
                return new LandmarkExecutor(sessionManager, true, config.getRuntimeConfig())
                        .execute(modelBytes, image, faces(params));
            case GENDER_AGE:
                return new GenderAgeExecutor(sessionManager, config.getRuntimeConfig())
                        .execute(modelBytes, image, faces(params));
            default:
                throw new IllegalArgumentException("不支持的 ONNX 任务类型: " + config.getTaskType());
        }
    }

    /**
     * 进入图像预处理前校验必填的 image 字段。
     *
     * @param params 按任务输入字段组织的请求参数
     * @return 保留原内容的非空图片编码
     */
    private static String image(Map<String, Object> params) {
        Object value = params == null ? null : params.get("image");
        if (!(value instanceof String) || ((String) value).trim().isEmpty()) {
            throw new IllegalArgumentException("ONNX 任务输入 image 不能为空");
        }
        return (String) value;
    }

    /**
     * 校验 faces 为非空对象列表，将各项字段名转换为字符串并复制。
     *
     * @param params 按任务输入字段组织的请求参数
     * @return 可由人脸执行器逐项解析的区域信息
     */
    private static List<Map<String, Object>> faces(Map<String, Object> params) {
        Object value = params == null ? null : params.get("faces");
        if (!(value instanceof List) || ((List<?>) value).isEmpty()) {
            throw new IllegalArgumentException("ONNX 任务输入 faces 不能为空");
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (Object face : (List<?>) value) {
            if (!(face instanceof Map)) throw new IllegalArgumentException("faces 中的每一项必须为对象");
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) face).entrySet()) {
                copy.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            result.add(copy);
        }
        return result;
    }

    /** 区分模型按配置预热成功与故障后使用 CPU 预热成功，供健康检查和预热报告使用。 */
    public enum PreloadOutcome {
        READY,
        CPU_FALLBACK
    }
}
