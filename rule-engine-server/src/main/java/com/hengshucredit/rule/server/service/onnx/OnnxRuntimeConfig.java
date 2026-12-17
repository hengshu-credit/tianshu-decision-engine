package com.hengshucredit.rule.server.service.onnx;

import com.alibaba.fastjson.JSONObject;

import java.util.Locale;

/** 记录 ONNX 的执行设备及 CUDA 会话参数，为配置落库和会话缓存使用相同的规范取值。 */
public final class OnnxRuntimeConfig {

    public static final String CPU = "CPU";
    public static final String CUDA = "CUDA";
    public static final String DEFAULT_ARENA_EXTEND_STRATEGY = "kNextPowerOfTwo";
    public static final String DEFAULT_CUDNN_CONV_ALGO_SEARCH = "EXHAUSTIVE";

    private final String executionProvider;
    private final int cudaDeviceId;
    private final long cudaGpuMemLimitMb;
    private final String cudaArenaExtendStrategy;
    private final String cudaCudnnConvAlgoSearch;
    private final boolean cudaDoCopyInDefaultStream;

    /**
     * 保存已经校验的设备参数，供静态配置入口构造运行配置。
     *
     * @param executionProvider CPU或CUDA执行提供方
     * @param cudaDeviceId 从零开始的CUDA设备号
     * @param cudaGpuMemLimitMb 显存上限，单位MiB，零表示不额外限制
     * @param cudaArenaExtendStrategy 显存池扩展策略
     * @param cudaCudnnConvAlgoSearch cuDNN卷积算法搜索策略
     * @param cudaDoCopyInDefaultStream 是否在默认流执行数据复制
     */
    private OnnxRuntimeConfig(String executionProvider, int cudaDeviceId, long cudaGpuMemLimitMb,
                              String cudaArenaExtendStrategy, String cudaCudnnConvAlgoSearch,
                              boolean cudaDoCopyInDefaultStream) {
        this.executionProvider = executionProvider;
        this.cudaDeviceId = cudaDeviceId;
        this.cudaGpuMemLimitMb = cudaGpuMemLimitMb;
        this.cudaArenaExtendStrategy = cudaArenaExtendStrategy;
        this.cudaCudnnConvAlgoSearch = cudaCudnnConvAlgoSearch;
        this.cudaDoCopyInDefaultStream = cudaDoCopyInDefaultStream;
    }

    /**
     * 未指定设备或回退时使用默认 CPU 配置。
     *
     * @return 含默认 CUDA 备用参数的 CPU 运行配置
     */
    public static OnnxRuntimeConfig cpu() {
        return new OnnxRuntimeConfig(CPU, 0, 0L, DEFAULT_ARENA_EXTEND_STRATEGY,
                DEFAULT_CUDNN_CONV_ALGO_SEARCH, true);
    }

    /**
     * 解析模型运行参数，检查设备号、显存上限、扩展策略和卷积搜索策略。
     *
     * @param values 模型配置中的运行参数
     * @return 规范化的设备配置，未指定提供方时使用 CPU
     */
    public static OnnxRuntimeConfig from(JSONObject values) {
        JSONObject source = values == null ? new JSONObject() : values;
        String provider = text(source.getString("executionProvider"), CPU).toUpperCase(Locale.ROOT);
        if (!CPU.equals(provider) && !CUDA.equals(provider)) {
            throw new IllegalArgumentException("ONNX 执行设备仅支持 CPU 或 CUDA");
        }
        int deviceId = integer(source, "cudaDeviceId", 0);
        if (deviceId < 0) throw new IllegalArgumentException("CUDA 设备号不能小于 0");
        long memoryLimitMb = longValue(source, "cudaGpuMemLimitMb", 0L);
        if (memoryLimitMb < 0L) throw new IllegalArgumentException("CUDA 显存上限不能小于 0 MB");
        if (memoryLimitMb > Long.MAX_VALUE / 1024L / 1024L) {
            throw new IllegalArgumentException("CUDA 显存上限过大");
        }
        String arenaStrategy = text(source.getString("cudaArenaExtendStrategy"),
                DEFAULT_ARENA_EXTEND_STRATEGY);
        if (!"kNextPowerOfTwo".equals(arenaStrategy) && !"kSameAsRequested".equals(arenaStrategy)) {
            throw new IllegalArgumentException("CUDA 显存扩展策略无效");
        }
        String algorithmSearch = text(source.getString("cudaCudnnConvAlgoSearch"),
                DEFAULT_CUDNN_CONV_ALGO_SEARCH).toUpperCase(Locale.ROOT);
        if (!"EXHAUSTIVE".equals(algorithmSearch)
                && !"HEURISTIC".equals(algorithmSearch)
                && !"DEFAULT".equals(algorithmSearch)) {
            throw new IllegalArgumentException("CUDA cuDNN 卷积算法策略无效");
        }
        boolean copyInDefaultStream = !source.containsKey("cudaDoCopyInDefaultStream")
                || source.getBooleanValue("cudaDoCopyInDefaultStream");
        return new OnnxRuntimeConfig(provider, deviceId, memoryLimitMb, arenaStrategy,
                algorithmSearch, copyInDefaultStream);
    }

    /**
     * 去除配置文本首尾空白，缺失或空白时采用后备值。
     *
     * @param value 原始配置文本
     * @param defaultValue 该配置项缺失时采用的默认值
     * @return 规范文本或默认值
     */
    private static String text(String value, String defaultValue) {
        return value == null || value.trim().isEmpty() ? defaultValue : value.trim();
    }

    /**
     * 读取设备号等整数参数，转换失败时指出具体配置项。
     *
     * @param values 模型配置中的运行参数
     * @param key 待解析的配置项名称
     * @param defaultValue 该配置项缺失时采用的默认值
     * @return 解析出的整型值或默认值
     */
    private static int integer(JSONObject values, String key, int defaultValue) {
        if (!values.containsKey(key) || values.get(key) == null) return defaultValue;
        try {
            return values.getInteger(key);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(key + " 必须为整数", e);
        }
    }

    /**
     * 读取显存等长整型配置，不能转换时报告对应键名。
     *
     * @param values 模型配置中的运行参数
     * @param key 待解析的配置项名称
     * @param defaultValue 该配置项缺失时采用的默认值
     * @return 解析出的长整型值或默认值
     */
    private static long longValue(JSONObject values, String key, long defaultValue) {
        if (!values.containsKey(key) || values.get(key) == null) return defaultValue;
        try {
            return values.getLong(key);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(key + " 必须为整数", e);
        }
    }

    /**
     * 将规范化后的执行提供方和全部 CUDA 参数写回模型配置。
     *
     * @param target 接收运行参数的非空JSON对象
     */
    public void applyTo(JSONObject target) {
        if (target == null) throw new IllegalArgumentException("ONNX 配置对象不能为空");
        target.put("executionProvider", executionProvider);
        target.put("cudaDeviceId", cudaDeviceId);
        target.put("cudaGpuMemLimitMb", cudaGpuMemLimitMb);
        target.put("cudaArenaExtendStrategy", cudaArenaExtendStrategy);
        target.put("cudaCudnnConvAlgoSearch", cudaCudnnConvAlgoSearch);
        target.put("cudaDoCopyInDefaultStream", cudaDoCopyInDefaultStream);
    }

    /**
     * 为同一模型区分不同设备的会话，CPU 模式忽略未生效的 CUDA 配置。
     *
     * @return 用于拼接会话缓存键的设备参数标识
     */
    public String cacheKey() {
        if (!isCuda()) return CPU;
        return CUDA + ':' + cudaDeviceId + ':' + cudaGpuMemLimitMb + ':' + cudaArenaExtendStrategy
                + ':' + cudaCudnnConvAlgoSearch + ':' + cudaDoCopyInDefaultStream;
    }

    /**
     * 为配置展示或运行状态核对提供请求的设备。
     *
     * @return 配置声明的 CPU 或 CUDA 提供方
     */
    public String getExecutionProvider() {
        return executionProvider;
    }

    /**
     * 创建会话和判断是否允许回退前检查目标设备。
     *
     * @return 配置是否请求 CUDA
     */
    public boolean isCuda() {
        return CUDA.equals(executionProvider);
    }

    /**
     * 创建 CUDA 会话前选择具体显卡。
     *
     * @return 从零开始的 CUDA 设备号
     */
    public int getCudaDeviceId() {
        return cudaDeviceId;
    }

    /**
     * 向运行时传递显存限制前读取配置。
     *
     * @return 以 MiB 为单位的上限，零表示未额外限制
     */
    public long getCudaGpuMemLimitMb() {
        return cudaGpuMemLimitMb;
    }

    /**
     * 构造 CUDA 提供方参数时选择显存池增长方式。
     *
     * @return 运行时接受的显存扩展策略名
     */
    public String getCudaArenaExtendStrategy() {
        return cudaArenaExtendStrategy;
    }

    /**
     * 配置 cuDNN 在卷积执行前如何选择算法。
     *
     * @return 卷积算法搜索模式
     */
    public String getCudaCudnnConvAlgoSearch() {
        return cudaCudnnConvAlgoSearch;
    }

    /**
     * 构造 CUDA 会话时决定数据复制所用的流。
     *
     * @return 是否使用默认流复制数据
     */
    public boolean isCudaDoCopyInDefaultStream() {
        return cudaDoCopyInDefaultStream;
    }
}
