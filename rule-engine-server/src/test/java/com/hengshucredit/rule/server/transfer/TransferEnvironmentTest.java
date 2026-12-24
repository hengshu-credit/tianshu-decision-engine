package com.hengshucredit.rule.server.transfer;

import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.auth.CredentialCipher;
import com.hengshucredit.rule.server.auth.ProjectAuthProperties;
import com.hengshucredit.rule.server.governance.*;
import com.hengshucredit.rule.server.security.ConsoleResourceAccess;
import java.util.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class TransferEnvironmentTest {
    private final String password = "synthetic-password-test-only";
    private final String passphrase = "synthetic-key-for-export-only";
    private final GovernanceSecretCodec codec;
    private final TransferEnvironment service;
    private final List<String> permissions = new ArrayList<>();

    public TransferEnvironmentTest() {
        var props = new ProjectAuthProperties();
        props.setActiveKeyId("test");
        props.setMasterKeys(Map.of("test","synthetic-master-key-for-unit-test"));
        var cipher = new CredentialCipher(props);
        codec = new GovernanceSecretCodec(cipher);
        service = new TransferEnvironment(cipher,codec,new ConsoleResourceAccess(null,null,null) {
            @Override public void requirePermission(String type, Long id, String permission) {
                permissions.add(type+":"+id+":"+permission);
            }
        });
    }

    private TransferImportDecisions.Row choice(String key, String token) {
        return new TransferImportDecisions.Row("",key,null,null,null,null,false,"NEW_VERSION","DRAFT",
                null,null,Map.of(),Map.of(),Map.of(),token);
    }

    private TransferBundle.Resource resource(String key,Map<String,Object> config,String... required) {
        return new TransferBundle.Resource(key,config,List.of(),List.of(required));
    }

    @Test public void exportProtectsOnlySelectedFieldsAndRejectsWrongPasswordOrResource() {
        var snapshot = codec.normalize(ResourceSnapshot.ofJson(CanonicalJson.write(Map.of(
                "datasourceCode","test","password",password,"privateKey","not-selected"))),CredentialChanges.SFTP_FIELDS);
        var config = CanonicalJson.readMap(snapshot.snapshotJson());
        var writer = service.writer(new TransferEnvironment.Export(passphrase,Map.of("SFTP:1",Map.of("password",""))));
        writer.attach(new TransferKey(TransferResourceType.SFTP,1),"SFTP:1",snapshot,config);
        writer.finish();
        assertEquals(List.of("SFTP:1:transfer:export-credentials"),permissions);
        var bundle = new TransferBundle(List.of("SFTP:1"),List.of(resource("SFTP:1",config,"/password")),List.of());
        var archive = new TransferBundleCodec();
        var restored = archive.decode(archive.encode(bundle)).bundle().resources().get(0);
        String serialized = CanonicalJson.write(restored.configuration());
        for (String forbidden:List.of(password,passphrase,"not-selected",snapshot.secretPayloadCiphertext()))
            assertFalse(serialized.contains(forbidden));
        var preview = new HashMap<String,Object>();
        TransferEnvironment.describe(restored,preview);
        assertEquals(List.of("password"),preview.get("packageFields"));
        assertFalse(CanonicalJson.write(preview).contains("body"));
        var binding = new TransferEnvironment.Binding("","SFTP:1",preview.get("credentialSalt").toString(),List.of("password"),Map.of());
        var wrong = service.bind(new TransferEnvironment.BindRequest(passphrase+"x",List.of(binding))).get("|SFTP:1");
        assertThrows(IllegalArgumentException.class,()->service.apply(restored,choice("SFTP:1",wrong),new HashMap<>()));
        String token = service.bind(new TransferEnvironment.BindRequest(passphrase,List.of(binding))).get("|SFTP:1");
        var target = new HashMap<String,Object>();
        service.apply(restored,choice("SFTP:1",token),target);
        assertEquals(password,target.get("password"));
        assertFalse(target.containsKey("privateKey"));
        assertThrows(IllegalArgumentException.class,()->service.apply(resource("SFTP:2",config),choice("SFTP:2",token),new HashMap<>()));
        var tampered = TransferBundle.copyConfiguration(restored.configuration());
        var metadata = CanonicalJson.readMap(CanonicalJson.write(tampered.get(TransferEnvironment.META)));
        metadata.put("body","AAAA");
        tampered.put(TransferEnvironment.META,metadata);
        assertThrows(IllegalArgumentException.class,()->service.apply(resource("SFTP:1",tampered),choice("SFTP:1",token),new HashMap<>()));
    }

    @Test public void manualBindingOverridesOnlySelectedFieldsAndRejectsOtherKeys() {
        var source = resource("DATABASE:1",Map.of("datasourceCode","test"),"/password");
        var values = new HashMap<String,Object>(Map.of("sshPassword","keep"));
        var binding = new TransferEnvironment.Binding("","DATABASE:1",null,List.of(),Map.of("password",password));
        var token = service.bind(new TransferEnvironment.BindRequest(null,List.of(binding))).get("|DATABASE:1");
        assertFalse(token.contains(password));
        service.apply(source,choice(source.key(),token),values);
        assertEquals(password,values.get("password"));
        assertEquals("keep",values.get("sshPassword"));
        var invalid = new TransferEnvironment.Binding("","DATABASE:1",null,List.of(),Map.of("projectId","10"));
        var bad = service.bind(new TransferEnvironment.BindRequest(null,List.of(invalid))).get("|DATABASE:1");
        assertThrows(IllegalArgumentException.class,()->service.apply(source,choice(source.key(),bad),values));
        assertThrows(IllegalArgumentException.class,()->service.writer(new TransferEnvironment.Export("short",Map.of("DATABASE:1",Map.of("password","")))));
    }

    @Test public void correctionPreservesOnlyExplicitFieldsOnTheSameMemberAndResource() {
        String key = "DATABASE:15";
        var original = new TransferEnvironment.Binding("",key,null,List.of(),Map.of("password",password,"sshPassword","old"));
        var token = service.bind(new TransferEnvironment.BindRequest(null,List.of(original))).get("|"+key);
        var retry = new TransferEnvironment.Binding("",key,null,List.of(),Map.of("sshPassword","new"),token,List.of("password"));
        var corrected = service.bind(new TransferEnvironment.BindRequest(null,List.of(retry))).get("|"+key);
        var target = new HashMap<String,Object>();
        service.apply(resource(key,Map.of()),choice(key,corrected),target);
        assertEquals(password,target.get("password"));
        assertEquals("new",target.get("sshPassword"));
        var other = new TransferEnvironment.Binding("B",key,null,List.of(),Map.of(),token,List.of("password"));
        assertThrows(IllegalArgumentException.class,()->service.bind(new TransferEnvironment.BindRequest(null,List.of(other))));
        assertFalse(corrected.contains(password));
    }

    @Test public void publishingRequiresActualCredentialGroups() {
        assertEquals(1,ConnectionRequirements.missing("SFTP",Map.of()).size());
        assertTrue(ConnectionRequirements.missing("SFTP",Map.of("_secretConfigured",Map.of("/privateKey",true))).isEmpty());
        assertFalse(ConnectionRequirements.missing("SFTP",Map.of("strictHostKeyChecking",true,
                "_secretConfigured",Map.of("/password",true))).isEmpty());
        assertEquals(2,ConnectionRequirements.missing("DATABASE",Map.of(ConnectionRequirements.KEY,List.of("/password"),
                "connectionMode","SSH_TUNNEL")).size());
        assertTrue(ConnectionRequirements.missing("DATABASE",Map.of("connectionMode","SSH_TUNNEL",
                "_secretConfigured",Map.of("/password",true,"/sshPrivateKey",true))).isEmpty());
        assertTrue(ConnectionRequirements.missing("EXTERNAL_DATASOURCE",Map.of("authType","NONE")).isEmpty());
        assertFalse(ConnectionRequirements.missing("EXTERNAL_DATASOURCE",Map.of("authType","BASIC")).isEmpty());
        String secret = "/executionConfig/steps/0/callback/signatureSecret";
        assertEquals(List.of("authApiConfig",secret),ConnectionRequirements.missing("EXTERNAL_API",
                Map.of(ConnectionRequirements.KEY,List.of("/authApiConfig",secret),
                        "executionConfig",Map.of("steps",List.of(Map.of("callback",Map.of()))))));
    }
}
