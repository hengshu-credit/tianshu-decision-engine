package com.hengshucredit.rule.server.governance;

import com.hengshucredit.rule.server.artifact.CanonicalJson;
import java.util.*;

/** 迁移草稿保留源端使用的鉴权种类，不保留取值。编辑、提交和审批共用校验。 */
public final class ConnectionRequirements {
    public static final String KEY = "_requiredCredentials";
    private static final Set<String> TYPES = Set.of("DATABASE", "SFTP", "EXTERNAL_DATASOURCE", "EXTERNAL_API");

    private ConnectionRequirements() {}

    public static boolean supports(String type) { return TYPES.contains(type); }

    public static List<String> fields(String type, Map<String,Object> config) {
        var fields = new ArrayList<>(switch (type) {
            case "DATABASE" -> List.of("password","sshPassword","sshPrivateKey","sshPassphrase");
            case "SFTP" -> List.of("password","privateKey","passphrase","knownHosts");
            case "EXTERNAL_DATASOURCE" -> List.of("authConfig");
            case "EXTERNAL_API" -> List.of("authApiConfig","headerConfig","asyncCallbackConfig");
            default -> List.<String>of();
        });
        if ("EXTERNAL_API".equals(type)) {
            Object plan = config.get("executionConfig");
            if (plan instanceof String text && !text.isBlank()) plan = CanonicalJson.readMap(text);
            if (plan instanceof Map<?,?> map && map.get("steps") instanceof List<?> steps)
                for (int i=0; i<steps.size(); i++)
                    if (steps.get(i) instanceof Map<?,?> step && step.get("callback") instanceof Map<?,?>)
                        fields.add("/executionConfig/steps/"+i+"/callback/signatureSecret");
        }
        return fields;
    }

    public static String path(String field) { return field.startsWith("/") ? field : "/" + field; }

    /** 业务表不存储迁移元数据，回读工作区时仍须保留必填项。 */
    static ResourceSnapshot inherit(String type, String original, ResourceSnapshot updated) {
        if (!supports(type) || original == null) return updated;
        Object required = CanonicalJson.readMap(original).get(KEY);
        if (!(required instanceof List<?>)) return updated;
        var config = CanonicalJson.readMap(updated.snapshotJson());
        config.put(KEY,required);
        return new ResourceSnapshot(CanonicalJson.write(config),updated.effectiveStatus(),
                updated.secretPayloadCiphertext(),updated.secretDigest());
    }

    public static List<String> missing(String type, Map<String,Object> value) {
        if (!supports(type)) return List.of();
        Map<?,?> configured = value.get("_secretConfigured") instanceof Map<?,?> map ? map : Map.of();
        var required = value.get(KEY) instanceof List<?> list ? list : List.of();
        List<String> missing = new ArrayList<>();
        java.util.function.Predicate<String> has = name -> Boolean.TRUE.equals(configured.get(path(name)));
        switch (type) {
            case "SFTP" -> {
                if (!has.test("password") && !has.test("privateKey")) missing.add("SFTP 密码或私钥");
                if (has.test("privateKey") && required.contains("/passphrase") && !has.test("passphrase")) missing.add("私钥口令");
                if (Set.of("1","true").contains(String.valueOf(value.get("strictHostKeyChecking"))) && !has.test("knownHosts"))
                    missing.add("可信主机指纹");
            }
            case "DATABASE" -> {
                if (value.containsKey(KEY) && !has.test("password")) missing.add("数据库密码");
                if ("SSH_TUNNEL".equals(value.get("connectionMode"))) {
                    if (!has.test("sshPassword") && !has.test("sshPrivateKey")) missing.add("SSH 密码或私钥");
                    if (has.test("sshPrivateKey") && required.contains("/sshPassphrase") && !has.test("sshPassphrase")) missing.add("SSH 私钥口令");
                }
            }
            case "EXTERNAL_DATASOURCE" -> {
                String auth = Objects.toString(value.get("authType"), "NONE");
                if ((!auth.isBlank() && !"NONE".equalsIgnoreCase(auth) || required.contains("/authConfig"))
                        && !has.test("authConfig")) missing.add("外数鉴权配置");
            }
            case "EXTERNAL_API" -> {
                for (String name : fields(type,value))
                    if (required.contains(path(name)) && !has.test(name)) missing.add(name);
            }
            default -> { }
        }
        return missing;
    }
}
