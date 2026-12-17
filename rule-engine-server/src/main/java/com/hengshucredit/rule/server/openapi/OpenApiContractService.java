package com.hengshucredit.rule.server.openapi;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.core.trace.TraceIdGenerator;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hengshucredit.rule.model.entity.RuleDefinitionInputField;
import com.hengshucredit.rule.model.entity.RuleDefinitionOutputField;
import com.hengshucredit.rule.model.entity.RuleProject;
import com.hengshucredit.rule.model.entity.RuleProjectAuth;
import com.hengshucredit.rule.model.entity.RulePublished;
import com.hengshucredit.rule.server.mapper.RuleProjectAuthMapper;
import com.hengshucredit.rule.server.mapper.RulePublishedMapper;
import com.hengshucredit.rule.server.artifact.PublishedRuleFieldSnapshotResolver;
import com.hengshucredit.rule.server.service.RuleDefinitionService;
import com.hengshucredit.rule.server.service.RuleFieldAnalyzer;
import com.hengshucredit.rule.server.service.RuleProjectService;
import org.springframework.stereotype.Service;

import jakarta.annotation.Resource;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 按当前鉴权身份和调用编码解析已发布的开放接口，将授权、路由、执行内容与字段映射固定到同一发布记录。
 */
@Service
public class OpenApiContractService {

    @Resource
    private RuleProjectAuthMapper authMapper;

    @Resource
    private RuleProjectService projectService;

    @Resource
    private com.hengshucredit.rule.server.service.ProjectAuthService projectAuthService;

    @Resource
    private RulePublishedMapper publishedMapper;

    @Resource
    private RuleDefinitionService definitionService;

    @Resource
    private PublishedRuleFieldSnapshotResolver publishedFieldSnapshotResolver;

    /**
     * 核对已认证凭据和授权范围，用同一次发布读取确定路由与字段，只有无制品的旧记录使用原始字段解析。
     *
     * @param authenticatedAuthId 已认证的鉴权记录主键
     * @param authCode 请求头 X-Auth-Code 的值
     * @param ruleCode 请求调用的规则编码
     * @return 包含发布版本、输入输出绑定及执行项目的契约
     * @throws OpenApiException 未获授权、项目不可用或发布字段快照无效
     */
    public ResolvedContract resolve(Long authenticatedAuthId, String authCode, String ruleCode) {
        if (authenticatedAuthId == null) {
            throw new OpenApiException(OpenApiStatuses.productUnauthorized());
        }
        if (!hasText(authCode)) {
            throw new OpenApiException(OpenApiStatuses.requiredField("请求头 X-Auth-Code 不能为空"));
        }
        LambdaQueryWrapper<RuleProjectAuth> authQuery = new LambdaQueryWrapper<RuleProjectAuth>()
                .eq(RuleProjectAuth::getAuthCode, authCode.trim())
                .eq(RuleProjectAuth::getStatus, 1);
        authQuery.eq(RuleProjectAuth::getId, authenticatedAuthId);
        RuleProjectAuth auth = authMapper.selectOne(authQuery);
        if (auth == null) throw new OpenApiException(OpenApiStatuses.productUnauthorized());
        boolean institution = auth.getInstitutionId() != null;
        RuleProject project = institution ? null : projectService.getById(auth.getProjectId());
        if (!institution && (project == null || !Integer.valueOf(1).equals(project.getStatus()))) {
            throw new OpenApiException(OpenApiStatuses.accountDisabled());
        }
        PublishedOpenApiContract projection = institution ? publishedMapper.selectInstitutionPublication(ruleCode)
                : publishedMapper.selectOpenApiContract(
                project.getId(), ruleCode);
        if (projection == null || !hasText(projection.getOpenApiConfigJson())) {
            throw new OpenApiException(OpenApiStatuses.requestProductUnauthorized());
        }
        if (institution) {
            Long owner = projection.getProjectId();
            if (!projectAuthService.mayExecuteInProject(auth, owner))
                throw new OpenApiException(OpenApiStatuses.requestProductUnauthorized());
            if (owner != null && owner > 0) {
                project = projectService.getById(owner);
                if (project == null || !Integer.valueOf(1).equals(project.getStatus()))
                    throw new OpenApiException(OpenApiStatuses.requestProductUnauthorized());
            }
        }
        OpenApiContract contract = OpenApiContractCodec.parse(projection.getOpenApiConfigJson());
        if (!contract.isEnabled()) {
            throw new OpenApiException(OpenApiStatuses.requestProductUnauthorized());
        }
        new OpenResponseRenderer().validate(contract);
        List<RuleDefinitionInputField> inputs;
        List<RuleDefinitionOutputField> outputs;
        if (projection.getArtifactId() != null || projection.getRevisionId() != null) {
            RuleFieldAnalyzer.ResolvedFields fields = publishedFieldSnapshotResolver.resolve(projection);
            if (fields.getDiagnostics().stream().anyMatch(issue -> "ERROR".equals(issue.getSeverity()))) {
                throw new OpenApiException(OpenApiStatuses.systemError());
            }
            inputs = fields.getInputFields();
            outputs = fields.getOutputFields();
        } else {
            // 仅无制品的历史发布沿用原字段解析；坏制品不得退回当前工作草稿。
            inputs = definitionService.listInputFields(projection.getDefinitionId());
            outputs = definitionService.listOutputFields(projection.getDefinitionId());
        }
        return new ResolvedContract(auth, project, projection, contract,
                inputs, inputReferences(inputs), outputReferences(outputs));
    }

    /**
     * 在无法取得已发布规则契约时生成默认响应模板。
     *
     * @return 包含标准成功值和错误信息占位符的契约
     */
    public OpenApiContract defaultContract() {
        OpenApiContract contract = new OpenApiContract();
        contract.setSuccessDataTemplate("${response}");
        contract.setErrorDataTemplate(JSON.parse("{\"errorCode\":\"${status.code}\",\"errorMessage\":\"${status.message}\"}"));
        return contract;
    }

    /**
     * 排除停用及缺少身份的输入项，按引用类型和主键定位脚本字段。
     *
     * @param fields 发布时的输入契约
     * @return 输入引用键到脚本名的映射
     */
    private Map<String, String> inputReferences(List<RuleDefinitionInputField> fields) {
        Map<String, String> result = new LinkedHashMap<>();
        if (fields == null) return result;
        for (RuleDefinitionInputField field : fields) {
            if (field.getStatus() != null && !Integer.valueOf(1).equals(field.getStatus())) continue;
            String key = OpenRequestMapper.referenceKey(field.getRefType(), field.getVarId());
            if (key != null && hasText(field.getScriptName())) result.put(key, field.getScriptName().trim());
        }
        return result;
    }

    /**
     * 从启用的规则输出中建立稳定引用到真实脚本名的对应关系。
     *
     * @param fields 发布时的输出契约
     * @return 输出引用键到脚本名的映射
     */
    private Map<String, String> outputReferences(List<RuleDefinitionOutputField> fields) {
        Map<String, String> result = new LinkedHashMap<>();
        if (fields == null) return result;
        for (RuleDefinitionOutputField field : fields) {
            if (field.getStatus() != null && !Integer.valueOf(1).equals(field.getStatus())) continue;
            String key = OpenRequestMapper.referenceKey(field.getRefType(), field.getVarId());
            if (key != null && hasText(field.getScriptName())) result.put(key, field.getScriptName().trim());
        }
        return result;
    }

    /**
     * 检查鉴权编码、契约或字段名是否有内容。
     *
     * @param value 待检查文本
     * @return 去除首尾空白后仍有内容时为 true
     */
    private boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    /**
     * 已解析的调用契约，供一次请求的输入映射、执行归属、追踪号生成和输出渲染共同使用。
     */
    public static class ResolvedContract {
        private final RuleProjectAuth auth;
        private final RuleProject project;
        private final RulePublished published;
        private final OpenApiContract contract;
        private final List<RuleDefinitionInputField> inputFields;
        private final Map<String, String> inputReferences;
        private final Map<String, String> outputReferences;

        /**
         * 固定本次请求解析到的授权、发布记录和字段信息，供映射与执行共用。
         *
         * @param auth 生效鉴权记录
         * @param project 实际执行项目，全局时可为空
         * @param published 规则发布记录
         * @param contract 该发布对应的开放接口契约
         * @param inputFields 输入字段定义
         * @param inputReferences 请求目标到脚本名的映射
         * @param outputReferences 响应来源到脚本名的映射
         */
        public ResolvedContract(RuleProjectAuth auth, RuleProject project, RulePublished published,
                                OpenApiContract contract, List<RuleDefinitionInputField> inputFields,
                                Map<String, String> inputReferences,
                                Map<String, String> outputReferences) {
            this.auth = auth;
            this.project = project;
            this.published = published;
            this.contract = contract;
            this.inputFields = inputFields == null ? List.of() : List.copyOf(inputFields);
            this.inputReferences = inputReferences;
            this.outputReferences = outputReferences;
        }

        /**
         * 取得解析本次开放契约时通过校验的身份。
         *
         * @return 当前有效的项目或机构鉴权记录
         */
        public RuleProjectAuth getAuth() { return auth; }
        /**
         * 读取本次执行实际所属项目。
         *
         * @return 项目实体，全局执行时可为 null
         */
        public RuleProject getProject() { return project; }
        /**
         * 供日志及执行流程按统一约定记录项目归属。
         *
         * @return 实际项目主键，全局执行时为零
         */
        public Long executionProjectId() { return project == null ? Long.valueOf(0) : project.getId(); }
        /**
         * 按本次执行的项目范围生成 API 追踪号，未配置项目追踪码时使用主键换算。
         *
         * @return 带全局或项目作用域的追踪号
         */
        public String newTraceId() {
            if (project == null) return TraceIdGenerator.generate("AP", "G", TraceIdGenerator.GLOBAL_SCOPE_CODE);
            String code = project.getTraceScopeCode();
            return TraceIdGenerator.generate("AP", "P", code == null || code.isBlank()
                    ? TraceIdGenerator.projectScopeCode(project.getId()) : code);
        }
        /**
         * 为后续执行复用解析契约时选择的发布版本。
         *
         * @return 本次匹配到的发布记录
         */
        public RulePublished getPublished() { return published; }
        /**
         * 取得当前规则已解析的开放接口配置。
         *
         * @return 供请求映射和响应渲染使用的契约
         */
        public OpenApiContract getContract() { return contract; }
        /**
         * 读取与当前发布记录配套的输入参数定义。
         *
         * @return 只读输入字段列表
         */
        public List<RuleDefinitionInputField> getInputFields() { return inputFields; }
        /**
         * 获取请求目标字段的稳定身份索引。
         *
         * @return 类型与 ID 到输入脚本名的映射
         */
        public Map<String, String> getInputReferences() { return inputReferences; }
        /**
         * 获取规则输出到响应字段的来源索引。
         *
         * @return 类型与 ID 到输出脚本名的映射
         */
        public Map<String, String> getOutputReferences() { return outputReferences; }
    }
}
