package com.hengshucredit.rule.server.ruletest;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.hengshucredit.rule.model.dto.RuleTestSchema;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.artifact.Sha256Digests;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** 审批摘要和加密快照共用完整精度的输入，保留字段大小写、空值和样本顺序。 */
final class TestRunCodec {
    private static final JsonMapper READER = JsonMapper.builder().findAndAddModules()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

    private TestRunCodec() {}

    /** 同批帧常包含重复的设计快照，逐笔压缩后再加密。 */
    static String packTrace(List<Object> frames) {
        try (var buffer = new ByteArrayOutputStream()) {
            try (var gzip = new GZIPOutputStream(buffer)) {
                READER.writeValue(gzip,frames);
            }
            return Base64.getEncoder().encodeToString(buffer.toByteArray());
        } catch (IOException invalid) {
            throw new IllegalArgumentException("无法保存本笔追踪",invalid);
        }
    }

    static String unpackTrace(String value) {
        try (var input = new GZIPInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(value)))) {
            return new String(input.readAllBytes(),StandardCharsets.UTF_8);
        } catch (IOException invalid) {
            throw new IllegalArgumentException("无法读取本笔追踪",invalid);
        }
    }

    static List<Object> frames(String json) {
        return json == null ? List.of() : java.util.Arrays.asList(read(json,Object[].class));
    }

    /** 由服务端计算摘要，客户端的文件摘要不能代替逐行内容核验。 */
    static String digest(Object value) {
        return Sha256Digests.text(CanonicalJson.write(value));
    }

    /** 示例值可能随时间变化，审批只绑定执行身份和输入输出契约。 */
    static String identity(RuleTestSchema schema) {
        if (schema.getExecutionIdentity() == null) throw new IllegalArgumentException("无法确认执行版本");
        return digest(List.of(schema.getExecutionIdentity(), schema.getInputs(), schema.getOutputs(),
                schema.getRuntimeNodes(),schema.getRuleBindings()));
    }

    static <T> T read(String content, Class<T> type) {
        try {
            return READER.readValue(content, type);
        } catch (JsonProcessingException invalid) {
            throw new IllegalArgumentException("测试请求或快照格式不正确", invalid);
        }
    }
}
