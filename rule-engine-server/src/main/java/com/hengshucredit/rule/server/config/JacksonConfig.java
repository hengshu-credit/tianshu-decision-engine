package com.hengshucredit.rule.server.config;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hengshucredit.rule.model.dto.RuleTestSchema;
import com.hengshucredit.rule.model.dto.ResolvedField;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/** 配置管理端时间解析、测试字段标识的无损输出及服务端专属属性的读写边界。 */
@Configuration
public class JacksonConfig {

    private static final DateTimeFormatter DATE_TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    /**
     * 注册本地日期时间解析、测试结构序列化和实体属性读写约束。
     *
     * @return 应用到 Spring Jackson 构建器的自定义配置
     */
    @Bean
    public Jackson2ObjectMapperBuilderCustomizer localDateTimeCustomizer() {
        return builder -> builder.deserializerByType(LocalDateTime.class, new JsonDeserializer<LocalDateTime>() {
            /**
             * 依次尝试 ISO、本地日期时间及纯日期，日期采用当天零时。
             *
             * @param parser 当前 JSON 值的读取器
             * @param context Jackson 反序列化上下文
             * @return 解析后的本地时间，空文本返回 null
             * @throws IOException 读写JSON字段失败
             */
            @Override
            public LocalDateTime deserialize(JsonParser parser, DeserializationContext context) throws IOException {
                String value = parser.getValueAsString();
                if (value == null || value.trim().isEmpty()) {
                    return null;
                }
                String text = value.trim();
                try {
                    return LocalDateTime.parse(text, DateTimeFormatter.ISO_LOCAL_DATE_TIME);
                } catch (Exception ignored) {
                    try {
                        return LocalDateTime.parse(text, DATE_TIME_FORMAT);
                    } catch (Exception ignoredAgain) {
                        return LocalDate.parse(text, DATE_FORMAT).atTime(LocalTime.MIN);
                    }
                }
            }
        }).serializerByType(RuleTestSchema.class, new TestSchemaSerializer())
                .mixIn(com.hengshucredit.rule.model.entity.RuleRevision.class, ImportedRevisionMixin.class)
                .mixIn(com.hengshucredit.rule.model.entity.AccountOwnedRecord.class, AccountOwnershipMixin.class)
                .mixIn(com.hengshucredit.rule.model.entity.RuleFunction.class, BuiltinOriginMixin.class)
                .mixIn(com.hengshucredit.rule.model.entity.RuleDataObject.class, BuiltinOriginMixin.class)
                .mixIn(com.hengshucredit.rule.model.entity.RuleVariable.class, SystemConstantMixin.class)
                .mixIn(com.hengshucredit.rule.model.entity.RuleExecutionLog.class, StatisticsInternalMixin.class);
    }

    /** 将规则集统计提取状态、格式版本和内部统计内容排除在常规执行日志 JSON 之外。 */
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties({"ruleSetStatsJson", "ruleSetStatsStatus", "ruleSetStatsVersion"})
    private abstract static class StatisticsInternalMixin { }

    /** 在常规修订接口隐藏导入字段标签的内部快照。 */
    private abstract static class ImportedRevisionMixin {
        /**
         * 指定 Jackson 忽略修订的导入标签属性。
         *
         * @return 实体内用于导入后复核的字段标签 JSON
         */
        @com.fasterxml.jackson.annotation.JsonIgnore abstract String getImportFieldLabelsJson();
    }

    /** 将审计记录的账户归属限定为只读，客户端不能通过 JSON 声明归属。 */
    private abstract static class AccountOwnershipMixin {
        /**
         * 指定对外可读但无法从请求反序列化的账户主键。
         *
         * @return 服务端采集的操作账户标识
         */
        @com.fasterxml.jackson.annotation.JsonProperty(access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
        public abstract Long getActorUserId();
    }
    /** 将函数和对象的内置身份设为只读，保护服务端登记的来源。 */
    private abstract static class BuiltinOriginMixin {
        /**
         * 为内置资源身份声明只读序列化规则。
         *
         * @return 服务端记录的内置来源标记
         */
        @com.fasterxml.jackson.annotation.JsonProperty(access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
        public abstract Boolean getBuiltIn();
    }
    /** 在变量的内置身份约束之外，将系统常量标记一并设为只读。 */
    private abstract static class SystemConstantMixin extends BuiltinOriginMixin {
        /**
         * 指定请求体不能改写系统常量身份。
         *
         * @return 由数据库维护的系统常量标记
         */
        @com.fasterxml.jackson.annotation.JsonProperty(access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
        public abstract Boolean getSystemConstant();
    }

    /** 仅在测试结构中将引用主键转成字符串，其他业务对象中长整数的序列化行为不变。 */
    private static final class TestSchemaSerializer extends JsonSerializer<RuleTestSchema> {
        /**
         * 输出测试字段、示例对象及其原始 JSON 文本，按需附带来源和设计内容。
         *
         * @param schema 本次解析的测试结构
         * @param generator 正在写入响应的 JSON 生成器
         * @param provider Jackson 提供的序列化上下文
         * @throws IOException 读写JSON字段失败
         */
        @Override
        public void serialize(RuleTestSchema schema, JsonGenerator generator, SerializerProvider provider) throws IOException {
            ObjectMapper mapper = (ObjectMapper) generator.getCodec();
            generator.writeStartObject();
            if (schema.isSavedDefault()) generator.writeBooleanField("savedDefault", true);
            if (schema.isGeneratedExamples()) generator.writeBooleanField("generatedExamples", true);
            fields("inputs", schema.getInputs(), generator, mapper);
            fields("runtimeNodes", schema.getRuntimeNodes(), generator, mapper);
            fields("outputs", schema.getOutputs(), generator, mapper);
            generator.writeObjectField("sampleParams", schema.getSampleParams());
            generator.writeStringField("sampleParamsJson", mapper.writeValueAsString(schema.getSampleParams()));
            generator.writeObjectField("diagnostics", schema.getDiagnostics());
            if (schema.getExecutionIdentity() != null) generator.writeObjectField("executionIdentity", schema.getExecutionIdentity());
            if (schema.getModelJson() != null) generator.writeStringField("modelJson", schema.getModelJson());
            generator.writeEndObject();
        }

        /**
         * 复用字段原有序列化方式，仅改写引用主键的输出类型并保留空项。
         *
         * @param name 目标数组属性名
         * @param values 该组输入、中间节点或输出字段
         * @param generator 当前 JSON 生成器
         * @param mapper 生成字段节点的对象映射器
         * @throws IOException 读写JSON字段失败
         */
        private void fields(String name, List<ResolvedField> values, JsonGenerator generator, ObjectMapper mapper) throws IOException {
            if (values == null) { generator.writeNullField(name); return; }
            generator.writeArrayFieldStart(name);
            for (ResolvedField field : values) {
                if (field == null) { generator.writeNull(); continue; }
                // 使用原字段serializer保留default/example/validValues/dependencies及以后新增的属性。
                ObjectNode node = mapper.valueToTree(field);
                if (field.getRefId() != null) node.put("refId", field.getRefId().toString());
                generator.writeTree(node);
            }
            generator.writeEndArray();
        }
    }
}
