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

    /**
     * 为已有项目更新接入资源查询、凭据恢复和目标授权。
     *
     * @param jdbc 项目范围内的候选记录查询入口
     * @param adapters 治理适配器注册表
     * @param secrets 快照凭据保护组件
     * @param access 当前操作人的访问控制服务
     */
    TransferProjectUpdate(JdbcTemplate jdbc, GovernedResourceAdapterRegistry adapters, GovernanceSecretCodec secrets, ConsoleResourceAccess access) {
        this.jdbc = jdbc;
        this.adapters = adapters;
        this.secrets = secrets;
        this.access = access;
    }

    /**
     * 预检中查到的可用目标业务记录，写入前可锁定并复核身份。
     *
     * @param id 真实目标主键
     * @param configuration 用于比较或保留目标连接的配置
     * @param status 当前生效状态
     * @param secretDigest 目标凭据稳定摘要
     */
    record Target(long id, Map<String,Object> configuration, String status, String secretDigest) {}

    /**
     * 按项目、资源类别和编码查找唯一候选，接口还需匹配已映射的数据源，再核对大小写与可见性。
     *
     * @param type 迁移资源类型
     * @param incoming 按目标身份改写后的导入配置
     * @param owner 目标项目主键，全局资源使用零
     * @param lock 是否为后续写入锁定目标记录
     * @return 可用于比较的目标记录，未匹配时为 null
     */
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

    /**
     * 核验显式目标的真实归属与访问权限，写入阶段可锁定记录。
     *
     * @param type 迁移资源类型
     * @param id 业务资源主键
     * @param owner 目标项目主键，全局资源使用零
     * @param lock 是否为后续写入锁定目标记录
     * @return 目标身份、状态及可比配置
     */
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

    /**
     * 检查项目导入权限后读取非删除项目的展示身份。
     *
     * @param id 目标项目主键
     * @return 项目名称及原始编码
     */
    Map<String,Object> projectLabel(long id) {
        access.requirePermission("PROJECT",id,"transfer:import");
        return jdbc.queryForMap("SELECT project_code AS projectCode,project_name AS projectName FROM rule_project WHERE id=? AND status<>-1",id);
    }

    /**
     * 在目标全局库精确匹配编码并读取内置或系统常量标记，重复候选直接报错。
     *
     * @param type 迁移资源类型
     * @param source 源资源配置
     * @return 目标是可见的受保护全局资源时为 true
     */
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

    /**
     * 以资源活动键检查已有编辑和待审批申请。
     *
     * @param type 迁移资源类型
     * @param id 业务资源主键
     * @return 存在未结束申请时为 true
     */
    boolean hasPendingDraft(TransferResourceType type, long id) {
        return !jdbc.queryForList("SELECT id FROM governance_approval_request WHERE active_resource_key=? AND status IN ('EDITING','PENDING') LIMIT 1",
                Long.class, type.name() + ":" + id).isEmpty();
    }

    /**
     * 判断资源是否为全局共享项，外数接口优先沿数据源检查归属。
     *
     * @param resource 当前迁移资源及引用描述
     * @param included 本次包含的资源索引
     * @return 来源作用范围为全局时为 true
     */
    static boolean shared(TransferBundle.Resource resource, Map<String,TransferBundle.Resource> included) {
        if (resource.key().startsWith("EXTERNAL_API:")) {
            var owner = included.get("EXTERNAL_DATASOURCE:" + resource.configuration().get("datasourceId"));
            if (owner != null) return shared(owner, included);
        }
        return "GLOBAL".equals(resource.configuration().get("scope"));
    }

    /**
     * 更新已有项目时保留本机连接信息和凭据配置，移除来源清除指令及嵌套回调密钥。
     *
     * @param type 迁移资源类型
     * @param incoming 按目标身份改写后的导入配置
     * @param current 当前目标配置
     */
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

    /**
     * 使用实际模型组件摘要与目标文件内容或已存版本的摘要比较。
     *
     * @param current 当前目标配置
     * @param file 包中独立校验的模型二进制组件
     * @return 文件存在且内容摘要一致时为 true
     */
    static boolean sameModelFile(Map<String,Object> current, com.hengshucredit.rule.server.artifact.DecisionArtifactPackage.Component file) {
        if (file == null) return false;
        String targetDigest = current.get("modelContent") instanceof String stored
                ? com.hengshucredit.rule.server.service.ModelFileStore.contentDigest(stored)
                : current.get("_modelContentVersionId") != null ? Objects.toString(current.get("modelDigest"),"") : "";
        // file.digest() 是实际归档组件的摘要，不能使用上传 JSON 声称的 modelDigest。
        return file.digest().equals(targetDigest);
    }

    /**
     * 核对类型、启用状态和可比业务字段，对共享资源和系统常量限制覆盖。
     *
     * @param type 迁移资源类型
     * @param incoming 按目标身份改写后的导入配置
     * @param current 当前目标配置
     * @param status 业务表状态值
     * @param shared 目标是否被多个项目共享
     * @param file 包中独立校验的模型二进制组件
     * @return 复用、覆盖或阻断的处理标记
     */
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
