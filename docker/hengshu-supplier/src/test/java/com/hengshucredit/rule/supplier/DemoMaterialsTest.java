package com.hengshucredit.rule.supplier;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.util.Map;

import static org.junit.Assert.*;

public class DemoMaterialsTest {
    @Rule public final TemporaryFolder tmp=new TemporaryFolder();

    @Test public void freshAndPartialInstallationNeverReplacesAnUploadedDocument() throws Exception {
        var root=tmp.getRoot().toPath();
        DemoMaterials.install(root);
        var sample=root.resolve("demo/inbox/samples");
        var auth=sample.resolve("authorization.pdf");
        var guarantee=sample.resolve("guarantee.pdf");
        assertTrue(Files.size(auth)>0);
        assertNotEquals(-1,Files.mismatch(auth,guarantee));
        Files.writeString(auth,"already uploaded");
        Files.delete(guarantee);
        DemoMaterials.install(root);
        assertEquals("already uploaded",Files.readString(auth));
        assertTrue(Files.size(guarantee)>0);
        assertFalse(Files.exists(root.resolve("other")));
    }

    @Test public void onlyTheBuiltInPairAndMissingFileErrorsAreEligible() {
        var input=Map.of("authorization_path","samples/authorization.pdf","guarantee_path","samples/guarantee.pdf");
        String reason="AUTHORIZATION_SFTP_FILE_MISSING";
        assertTrue(DemoMaterials.recoverable("demo",input,reason));
        assertFalse(DemoMaterials.recoverable("other",input,reason));
        assertFalse(DemoMaterials.recoverable("demo",Map.of("authorization_path","customer.pdf"),reason));
        assertFalse(DemoMaterials.recoverable("demo",input,"AUTHORIZATION_DIGEST_MISMATCH"));
        assertFalse(DemoMaterials.recoverable("demo",input,null));
    }
}
