package com.hengshucredit.rule.server.ai;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.DosFileAttributeView;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class AiRuntimeTest {
    @Rule public TemporaryFolder root = new TemporaryFolder();

    @Test public void onlyExistingMarketBundlesAreDisabledWithoutChangingTheProfile() throws Exception {
        Path profile = root.newFolder("tianshu-web").toPath();
        assertEquals("", AiNativeMarket.legacyMarketPatch(profile));
        Path bundle = Files.createDirectories(profile.resolve("node_modules/dshmarket")).resolve("cordis.patch.yml");
        String original = "- insert:\n    - id: dsh-market\n      name: dshmarket\n";
        Files.writeString(bundle, original);
        assertEquals("- id: dsh-market\n  disabled: true\n", AiNativeMarket.legacyMarketPatch(profile));
        assertEquals(original, Files.readString(bundle));
    }

    @Test public void cleanupRemovesReadOnlyAttachmentsButKeepsOtherWorkspaces() throws Exception {
        var first = root.newFolder().toPath();
        var image = Files.createDirectories(first.resolve("home/attachments")).resolve("sample.png");
        Files.write(image, new byte[] {1, 2, 3});
        var other = Files.writeString(root.newFile().toPath(), "保留");
        var dos = Files.getFileAttributeView(image, DosFileAttributeView.class);
        if (dos != null && Files.getFileStore(image).supportsFileAttributeView("dos")) dos.setReadOnly(true);
        AiRuntime.deleteWorkspace(first);
        assertFalse(Files.exists(first));
        assertEquals("保留", Files.readString(other));
    }

    @Test public void samePluginVersionCannotMaskAnObsoleteRouteRegistration() throws Exception {
        var source = root.newFolder("runtime").toPath();
        var installed = root.newFolder("installed").toPath();
        for (String name : java.util.List.of("package.json", "index.js", "client.js", "cordis.patch.yml")) {
            Files.writeString(source.resolve(name), name);
            Files.copy(source.resolve(name), installed.resolve(name));
        }
        assertTrue(AiNativeMarket.contextMatches(source, installed));
        Files.writeString(installed.resolve("index.js"), "ctx.connection.fetch.register({path:'/api/tianshu-sftp'})");
        assertFalse(AiNativeMarket.contextMatches(source, installed));
        Files.copy(source.resolve("index.js"), installed.resolve("index.js"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        Files.delete(installed.resolve("client.js"));
        assertFalse(AiNativeMarket.contextMatches(source, installed));
    }

    @Test public void profileRootUsesAStableConfiguredAbsolutePath() throws Exception {
        Path configured = root.newFolder("profiles").toPath();
        assertEquals(configured.toAbsolutePath().normalize(), AiRuntime.resolveProfileRoot(configured.toString()));
    }
}
