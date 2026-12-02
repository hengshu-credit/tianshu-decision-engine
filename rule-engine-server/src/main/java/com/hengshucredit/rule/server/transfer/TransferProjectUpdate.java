package com.hengshucredit.rule.server.transfer;

import com.baomidou.mybatisplus.core.toolkit.StringUtils;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.governance.GovernanceSecretCodec;
import com.hengshucredit.rule.server.governance.GovernedResourceAdapterRegistry;
import com.hengshucredit.rule.server.security.ConsoleResourceAccess;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 合集已有项目模式只在明确目标的业务范围中定位配置，同时覆盖尚未接入治理的资源。 */
@Component
final class TransferProjectUpdate {
    private final JdbcTemplate jdbc;
    private final GovernedResourceAdapterRegistry adapters;
    private final GovernanceSecretCodec secrets;
    private final ConsoleResourceAccess access;

    TransferProjectUpdate(JdbcTemplate jdbc, GovernedResourceAdapterRegistry adapters, GovernanceSecretCodec secrets, ConsoleResourceAccess access) {
        this.jdbc = jdbc;
        this.adapters = adapters;
        this.secrets = secrets;
        this.access = access;
    }

    record Target(long id, Map<String,Object> configuration, String status, String secretDigest) {}

    Target find(TransferResourceType type, Map<String,Object> incoming, long owner, boolean lock) {
        String code = Objects.toString(incoming.get(type.codeField), "");
        if (code.isBlank()) throw new IllegalArgumentException("迁移配置缺少编码：" + type);
        String column = StringUtils.camelToUnderline(type.codeField);
        String sql;
        Object[] params;
        if (type == TransferResourceType.EXTERNAL_API) {
            sql = "SELECT a.id FROM rule_external_api_config a JOIN rule_external_datasource d ON d.id=a.datasource_id "
                    + "WHERE d.project_id=? AND d.status<>-1 AND a.status<>-1 AND a.api_code=? AND a.datasource_id=?";
            if (!(incoming.get("datasourceId") instanceof Number) && !Objects.toString(incoming.get("datasourceId"), "").matches("[0-9]+")) return null;
            params = new Object[]{owner,code,incoming.get("datasourceId")};
        } else {
            sql = "SELECT id FROM " + type.table + " WHERE project_id=? AND status<>-1 AND " + column + "=?";
            params = new Object[]{owner,code};
        }
        var matches = jdbc.queryForList(sql + (lock ? " FOR UPDATE" : ""), Long.class, params);
        if (matches.isEmpty()) return null;
        if (matches.size() != 1) throw new IllegalArgumentException("目标项目中存在多个同编码资源：" + type + " " + code);
        long id = matches.get(0);
        access.require(type.name(),id,"view");
        var snapshot=adapters.require(type.name()).loadEffective(id);
        var config=type==TransferResourceType.MODEL ? secrets.restore(snapshot) : CanonicalJson.readMap(snapshot.snapshotJson());
        if (!code.equals(config.get(type.codeField))) throw new IllegalArgumentException("目标资源编码大小写不一致：" + code);
        return new Target(id,config,snapshot.effectiveStatus(),snapshot.secretDigest());
    }

    Target byId(TransferResourceType type,long id,long owner,boolean lock) {
        access.require(type.name(),id,"view");
        Long actual=access.projectForResource(type.name(),id);
        if (type!=TransferResourceType.PROJECT && (actual==null ? 0 : actual)!=owner)
            throw new IllegalArgumentException("绑定的目标资源不属于所选目标项目："+type+" #"+id);
        if (lock) jdbc.queryForObject("SELECT id FROM "+type.table+" WHERE id=? FOR UPDATE",Long.class,id);
        var snapshot=adapters.require(type.name()).loadEffective(id);
        var config=type==TransferResourceType.MODEL ? secrets.restore(snapshot) : CanonicalJson.readMap(snapshot.snapshotJson());
        return new Target(id,config,snapshot.effectiveStatus(),snapshot.secretDigest());
    }

    Map<String,Object> projectLabel(long id) {
        access.requirePermission("PROJECT",id,"transfer:import");
        return jdbc.queryForMap("SELECT project_code AS projectCode,project_name AS projectName FROM rule_project WHERE id=? AND status<>-1",id);
    }

    boolean builtinGlobal(TransferResourceType type, Map<String,Object> source) {
        if (type!=TransferResourceType.VARIABLE && type!=TransferResourceType.DATA_OBJECT && type!=TransferResourceType.FUNCTION)
            return false;
        String code=Objects.toString(source.get(type.codeField),"");
        if(code.isBlank()) return false;
        String marker=type==TransferResourceType.VARIABLE ? "(system_constant=1 OR built_in=1)" : "built_in=1";
        var ids=jdbc.queryForList("SELECT id FROM "+type.table+" WHERE project_id=0 AND BINARY "+StringUtils.camelToUnderline(type.codeField)+"=BINARY ? AND "+marker,Long.class,code);
        if(ids.isEmpty()) return false;
        if(ids.size()!=1) throw new IllegalArgumentException("内置资源编码不唯一："+code);
        access.require(type.name(),ids.get(0),"view");
        return true;
    }

    boolean hasPendingDraft(TransferResourceType type, long id) {
        return !jdbc.queryForList("SELECT id FROM governance_approval_request WHERE active_resource_key=? AND status IN ('EDITING','PENDING') LIMIT 1",
                Long.class, type.name() + ":" + id).isEmpty();
    }

    static boolean shared(TransferBundle.Resource resource, Map<String,TransferBundle.Resource> included) {
        if (resource.key().startsWith("EXTERNAL_API:")) {
            var owner = included.get("EXTERNAL_DATASOURCE:" + resource.configuration().get("datasourceId"));
            if (owner != null) return shared(owner, included);
        }
        return "GLOBAL".equals(resource.configuration().get("scope"));
    }

    static void preserveConnection(TransferResourceType type, Map<String,Object> incoming, Map<String,Object> current) {
        List<String> fields = switch (type) {
            case DATABASE -> List.of("dbType","connectionMode","host","port","databaseName","jdbcParams","driverClassName","jdbcUrl",
                    "username","password","sshHost","sshPort","sshUsername","sshPassword","sshPrivateKey","sshPassphrase");
            case EXTERNAL_DATASOURCE -> List.of("baseUrl","authType","authConfig","protocol");
            case EXTERNAL_API -> List.of("authApiConfig","headerConfig","asyncCallbackConfig");
            case SFTP -> List.of("connectionMode","host","port","basePath","username","password","privateKey","passphrase","knownHosts","strictHostKeyChecking");
            default -> List.of();
        };
        incoming.remove("clearCredentials");
        for (String field : fields) {
            if (current.containsKey(field)) incoming.put(field, current.get(field));
            else incoming.remove(field);
        }
        if (type == TransferResourceType.EXTERNAL_API && incoming.get("executionConfig") != null) {
            Object execution = incoming.get("executionConfig");
            Object plan = execution instanceof String json && !json.isBlank() ? CanonicalJson.readMap(json) : execution;
            if (plan instanceof Map<?,?> map && map.get("steps") instanceof List<?> steps) {
                for (Object entry : steps) {
                    if (entry instanceof Map<?,?> step && step.get("callback") instanceof Map<?,?> callback) callback.remove("signatureSecret");
                }
                if (execution instanceof String) incoming.put("executionConfig",CanonicalJson.write(plan));
            }
        }
        if (current.containsKey("_secretConfigured")) incoming.put("_secretConfigured", current.get("_secretConfigured"));
    }

    static boolean sameModelFile(Map<String,Object> current, com.hengshucredit.rule.server.artifact.DecisionArtifactPackage.Component file) {
        if (file == null) return false;
        String targetDigest = current.get("modelContent") instanceof String stored
                ? com.hengshucredit.rule.server.service.ModelFileStore.contentDigest(stored)
                : current.get("_modelContentVersionId") != null ? Objects.toString(current.get("modelDigest"),"") : "";
        // file.digest() 是实际归档组件的摘要，不能使用上传 JSON 声称的 modelDigest。
        return file.digest().equals(targetDigest);
    }

    static String action(TransferResourceType type, Map<String,Object> incoming, Map<String,Object> current, String status, boolean shared,
                         com.hengshucredit.rule.server.artifact.DecisionArtifactPackage.Component file) {
        if (type == TransferResourceType.VARIABLE && !TransferResourceComparison.sameVariableType(incoming, current)) return "BLOCK";
        var from = new LinkedHashMap<>(incoming);
        var to = new LinkedHashMap<>(current);
        // 比较公开业务配置；目标环境的密码、私钥不参加比较。治理更新沿用目标自己的加密载荷。
        from.remove("_secretConfigured"); to.remove("_secretConfigured");
        if (type == TransferResourceType.MODEL && sameModelFile(current,file)) {
            from.remove("_modelContentVersionId"); to.remove("_modelContentVersionId");
            from.put("modelContent",""); to.put("modelContent","");
        }
        if (type == TransferResourceType.RULE && !shared) return Objects.equals(current.get("modelType"),incoming.get("modelType")) ? "OVERWRITE" : "BLOCK";
        if ("IDENTICAL".equals(TransferResourceComparison.conflict(type,from,to,status))) return "REUSE";
        if (shared || type == TransferResourceType.FUNCTION || Boolean.TRUE.equals(current.get("systemConstant"))
                || "1".equals(Objects.toString(current.get("systemConstant"), ""))) return "BLOCK";
        return "OVERWRITE";
    }
}
