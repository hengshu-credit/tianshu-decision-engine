package com.hengshucredit.rule.server.testdata;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.ResourceLimits;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.io.IOAccess;
import org.graalvm.polyglot.proxy.ProxyExecutable;

/** 首次使用时载入本地 Faker 发行包，串行访问共享 GraalJS 上下文，限制单次生成的资源用量。 */
final class FakerGenerator {
    /** 只通过静态入口使用受控的脚本上下文。 */
    private FakerGenerator() {}
    private static Value generate;

    private static Context runtime;

    /**
     * 兼容纯方法名与带参数的配置，参数个数不能超过目录中的签名。
     *
     * @param method 目录中定义的方法与参数顺序
     * @param config 待保存的Faker配置节点
     */
    static void validateArguments(FakerMethods.Entry method, JsonNode config) {
        if (config.isTextual()) return;
        JsonNode args = config.path("args");
        if (!config.isObject() || !args.isArray() || config.size() != 2)
            throw new IllegalArgumentException("Faker 配置需要 method 和 args 参数数组");
        if (args.size() > method.parameters().size())
            throw new IllegalArgumentException(method.key() + " 的参数顺序：" + method.parameters());
    }

    /**
     * 使用目录指定的方法及默认实参生成一次预览。
     *
     * @param method 目录中的完整Faker方法标识
     * @return 按方法结果类型解析的 JSON 节点
     */
    static JsonNode sample(String method) {
        return sample(method, MockRule.JSON.createArrayNode());
    }

    /**
     * 在方法白名单内调用本地生成器，超出执行预算时关闭上下文，下次调用重新初始化。
     *
     * @param method 目录中的完整Faker方法标识
     * @param args 按方法签名排列的实参数组
     * @return 生成结果解析得到的 JSON 值
     */
    static synchronized JsonNode sample(String method, JsonNode args) {
        if (!FakerMethods.METHODS.containsKey(method)) throw new IllegalArgumentException("未知 Faker 方法：" + method);
        if (generate == null) generate = initialize();
        try {
            runtime.resetLimits();
            String json = generate.execute(method, args.isMissingNode() ? "[]" : args.toString()).asString();
            return MockRule.parse(json);
        } catch (PolyglotException error) {
            if (error.isResourceExhausted() || error.isCancelled()) {
                runtime.close(true);
                generate = null;
                throw new IllegalArgumentException("参数生成量过大，请缩短长度或减少数量");
            }
            throw new IllegalArgumentException(method + " 参数无效：" + error.getMessage(), error);
        }
    }

    /**
     * 初始化受限的本地 JavaScript 环境，注册编码能力和方法签名，失败时释放上下文。
     *
     * @return 可按方法标识和参数生成数据的脚本函数
     */
    private static Value initialize() {
        Context context = Context.newBuilder("js")
                .allowIO(IOAccess.newBuilder().fileSystem(new FakerModuleFiles()).build())
                .resourceLimits(ResourceLimits.newBuilder().statementLimit(500_000L, null).build())
                .option("engine.WarnInterpreterOnly", "false")
                .build();
        try (var stream = FakerGenerator.class.getResourceAsStream("/mock/faker-entry.mjs")) {
            // Faker 在生成内嵌图片和模拟 JWT 时需要浏览器或 Node 的 Base64 编码。
            context.getBindings("js").putMember("encodeBase64", (ProxyExecutable) args -> {
                var encoder = "base64url".equals(args[1].asString()) ? Base64.getUrlEncoder().withoutPadding() : Base64.getEncoder();
                return encoder.encodeToString(args[0].asString().getBytes(StandardCharsets.UTF_8));
            });
            context.eval("js", "globalThis.Buffer = { from: text => ({ toString: encoding => encodeBase64(text, encoding) }) }");
            Source source = Source.newBuilder("js", new String(stream.readAllBytes(), StandardCharsets.UTF_8), "faker-entry.mjs")
                    .mimeType("application/javascript+module").uri(FakerModuleFiles.ROOT.resolve("faker-entry.mjs").toUri()).build();
            context.eval(source);
            // 仅传递目录中的签名，用于校验嵌套回调以及模板中的方法调用。
            var signatures = MockRule.JSON.createObjectNode();
            FakerMethods.METHODS.forEach((key, method) -> signatures.set(key, MockRule.JSON.valueToTree(method.parameters())));
            context.getBindings("js").getMember("configureFakerSignatures").execute(signatures.toString());
            runtime = context;
            return context.getBindings("js").getMember("sampleFakerMethod");
        } catch (IOException | RuntimeException error) {
            context.close();
            throw new IllegalStateException("无法初始化 Faker 生成器", error);
        }
    }
}
