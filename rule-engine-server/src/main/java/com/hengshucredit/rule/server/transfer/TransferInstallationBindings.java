package com.hengshucredit.rule.server.transfer;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hengshucredit.rule.model.dto.ProjectAuthSaveRequest;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 由部署管理员按子包完整摘要挂载；既不从上传内容加载，也不进入响应、审批摘要和迁移日志。 */
@Service
public class TransferInstallationBindings {
    private final Path directory;
    private final ConsoleProjectAccess access;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Map<String,Set<String>> FIELDS = Map.of(
            "DATABASE", Set.of("host", "port", "jdbcUrl", "username", "password"),
            "SFTP", Set.of("host", "port", "username", "password", "knownHosts"),
            "EXTERNAL_DATASOURCE", Set.of("baseUrl", "authConfig"),
            "EXTERNAL_API", Set.of("authApiConfig"));

    /**
     * 指定目标环境挂载的安装凭据目录及操作权限校验入口。
     *
     * @param directory 按子包摘要存放绑定文件的目录
     * @param access 当前操作人的访问控制服务
     */
    public TransferInstallationBindings(@Value("${rule-engine.transfer.bindings-directory:/run/secrets/tianshu-transfer}") String directory,
                                        ConsoleProjectAccess access) {
        this.directory = Path.of(directory);
        this.access = access;
    }

    /**
     * 按子包摘要加载本机配置，核对系统编辑权限并拒绝链接、过大或损坏的文件。
     *
     * @param digest 迁移包内容摘要
     * @return 本次安装绑定，文件缺失时为空配置
     */
    Profile load(String digest) {
        if (!digest.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("子包摘要无效");
        Path file = directory.resolve(digest + ".json");
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return Profile.EMPTY;
        access.requirePermission("system:edit", 0L);
        try {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 1024 * 1024)
                throw new IOException();
            Map<String, Map<String,Object>> rows = JSON.readValue(Files.readAllBytes(file), new TypeReference<>() {});
            return new Profile(Map.copyOf(rows));
        } catch (IOException | RuntimeException invalid) {
            throw new IllegalArgumentException("本次安装的迁移凭据配置无效，请核对挂载文件");
        }
    }

    /**
     * 与单个子包摘要绑定的本机配置，按资源和允许的字段补齐所需凭据，对外仅提供核验结论。
     */
    static final class Profile {
        static final Profile EMPTY = new Profile(Map.of());
        private final Map<String,Map<String,Object>> rows;
        /**
         * 保存按包内资源键索引的本机绑定配置。
         *
         * @param rows 资源到本地凭据字段的映射
         */
        Profile(Map<String,Map<String,Object>> rows) { this.rows = rows; }
        /**
         * 判断本次安装是否提供任何资源绑定。
         *
         * @return 存在配置行时为 true
         */
        boolean configured() { return !rows.isEmpty(); }

        /**
         * 用安装配置更新凭据核对结果，仅展示配置状态与提示。
         *
         * @param key 包含资源类型与源主键的迁移键
         * @param checks 根据目标已有配置得到的核验结果
         * @return 本机绑定修正后的环境检查明细
         */
        List<Map<String,String>> review(String key, List<?> checks) {
            var bindings = rows.getOrDefault(key, Map.of());
            var result = new java.util.ArrayList<Map<String,String>>();
            for (Object value : checks) {
                if (!(value instanceof Map<?,?> check)) continue;
                String field = String.valueOf(check.get("field"));
                String name = field.startsWith("/") && field.indexOf('/', 1) < 0 ? field.substring(1) : field;
                if (field.startsWith("/") && bindings.containsKey(name)) {
                    var bound = bindings.get(name);
                    boolean present = bound != null && !String.valueOf(bound).isBlank();
                    result.add(TransferEnvironmentReview.row(field, present ? "BOUND" : "MISSING",
                            present ? "本次安装配置已绑定该凭据" : "本次安装配置中的凭据为空"));
                } else result.add(TransferEnvironmentReview.row(field, String.valueOf(check.get("status")), String.valueOf(check.get("message"))));
            }
            return result;
        }
        /**
         * 校验所有安装级配置都指向当前子包中的资源。
         *
         * @param keys 子包实际包含的资源键集合
         */
        void validateKeys(Set<String> keys) {
            if (!keys.containsAll(rows.keySet())) throw new IllegalArgumentException("安装级绑定包含不属于本子包的资源");
        }
        /**
         * 按资源允许字段原地补入本机凭据，嵌套回调须与包内声明及步骤对应。
         *
         * @param resource 当前迁移资源及引用描述
         * @param configuration 待迁移的业务配置
         */
        void bind(TransferBundle.Resource resource, Map<String,Object> configuration) {
            var values = rows.get(resource.key());
            if (values == null) return;
            var type = TransferKey.parse(resource.key()).type();
            if (type == TransferResourceType.PROJECT) return;
            var allowed = FIELDS.getOrDefault(type.name(), Set.of());
            for (var entry : values.entrySet()) {
                String field = entry.getKey();
                if (allowed.contains(field)) {
                    Object value = entry.getValue();
                    configuration.put(field, value instanceof Map<?,?> ? CanonicalJson.write(value) : value);
                } else if (type == TransferResourceType.EXTERNAL_API && field.matches("/executionConfig/steps/[0-9]+/callback/signatureSecret")
                        && resource.requiredEnvironmentFields().contains(field)) {
                    Object execution = configuration.get("executionConfig");
                    boolean encoded = execution instanceof String;
                    var config = encoded ? CanonicalJson.readMap((String) execution) : execution;
                    if (!(config instanceof Map<?,?> plan) || !(plan.get("steps") instanceof List<?> steps)
                            || !(steps.get(Integer.parseInt(field.split("/")[3])) instanceof Map<?,?> step)
                            || !(step.get("callback") instanceof Map<?,?> callback))
                        throw new IllegalArgumentException("回调凭据配置与迁移包不匹配");
                    @SuppressWarnings("unchecked") var writable = (Map<String,Object>) callback;
                    writable.put("signatureSecret", entry.getValue());
                    if (encoded) configuration.put("executionConfig", CanonicalJson.write(config));
                } else throw new IllegalArgumentException("安装级凭据配置含不支持的字段：" + field);
            }
        }

        /**
         * 新建项目鉴权时按认证编码补入本机标识与秘密，拒绝其他配置字段。
         *
         * @param projectKey 绑定信息使用的项目迁移键
         * @param request 待完善的项目鉴权请求
         */
        void bindAuth(String projectKey, ProjectAuthSaveRequest request) {
            var rowsForProject = rows.getOrDefault(projectKey, Map.of());
            Object config = rowsForProject.get(request.getAuthCode());
            if (config == null) return;
            if (!(config instanceof Map<?,?> credentials) || !Set.of("identifier", "secret").containsAll(credentials.keySet()))
                throw new IllegalArgumentException("安装级项目鉴权配置无效");
            if (credentials.get("identifier") instanceof String id) request.setIdentifier(id);
            if (credentials.get("secret") instanceof String secret) request.setSecret(secret);
        }
    }
}
