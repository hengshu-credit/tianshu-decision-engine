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

    @Test public void nativeProfilePinsTheInstalledStoreAcrossHomeChanges() throws Exception {
        Path profile = root.newFolder("tianshu-web").toPath();
        Path workspace = profile.resolve("pnpm-workspace.yaml");
        String settings = "packages:\r\n  - .\r\nnodeLinker: hoisted\r\nautoInstallPeers: false\r\n";
        Files.writeString(workspace, settings);
        AiNativeMarket.repairPnpmStore(profile);
        assertEquals(settings, Files.readString(workspace));
        Path store = root.newFolder("user's store", "v11").toPath();
        Path metadata = Files.createDirectories(profile.resolve("node_modules")).resolve(".modules.yaml");
        String path = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(store.toString());
        Files.writeString(metadata, "{\n  \"storeDir\": " + path + ",\n  \"virtualStoreDir\": \".pnpm\"\n}");
        String expected = settings + "storeDir: '" + store.toString().replace("'", "''") + "'\r\n";
        AiNativeMarket.repairPnpmStore(profile);
        assertEquals(expected, Files.readString(workspace));
        AiNativeMarket.repairPnpmStore(profile);
        assertEquals(expected, Files.readString(workspace));
        Files.writeString(workspace, settings + "storeDir: 'other'\r\n");
        Files.writeString(metadata, "storeDir: " + store + "\n");
        AiNativeMarket.repairPnpmStore(profile);
        assertEquals(expected, Files.readString(workspace));
        Files.writeString(metadata, "storeDir: " + store.resolve("missing") + "\n");
        AiNativeMarket.repairPnpmStore(profile);
        assertEquals(expected, Files.readString(workspace));
    }

    @Test public void marketUsesOnlyThePluginsTabForNewAndExistingProfiles() throws Exception {
        Path profile = root.newFolder("tianshu-web").toPath();
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        Path state = profile.resolve(".dsh-market/state.json");
        AiNativeMarket.configureMarketEntry(profile);
        assertEquals(json.readTree("""
                {"pluginsTab":true,"sidebarEntry":false,"settingsSection":false}
                """), json.readTree(state.toFile()));
        Path bundle = Files.createDirectories(profile.resolve("node_modules/dshmarket")).resolve("cordis.patch.yml");
        String original = "- insert:\n    - id: dsh-market\n      name: dshmarket\n";
        Files.writeString(bundle, original);
        Files.writeString(state, """
                {"pluginsTab":false,"sidebarEntry":true,"settingsSection":true,"groups":{"收藏":["test"]},"region":"cn"}
                """);
        AiNativeMarket.configureMarketEntry(profile);
        assertEquals(json.readTree("""
                {"pluginsTab":true,"sidebarEntry":false,"settingsSection":false,"groups":{"收藏":["test"]},"region":"cn"}
                """), json.readTree(state.toFile()));
        assertEquals(original, Files.readString(bundle));
        String defaults = "{\"sidebarEntry\":false, \"favorites\":[\"fixture\"]}";
        Files.writeString(state, defaults);
        AiNativeMarket.configureMarketEntry(profile);
        assertEquals(defaults, Files.readString(state));
    }

    @Test public void marketPolicySurvivesUpdatesAndPreservesOtherSettings() throws Exception {
        Path home = root.newFolder("home").toPath();
        Path file = home.resolve("dsh-market/policy.json");
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        AiNativeMarket.configureMarketPolicy(home);
        assertEquals(json.readTree("{\"sponsors\":false,\"submitUrl\":false}"), json.readTree(file.toFile()));

        Files.writeString(file, """
                {"sponsors":true,"submitUrl":"https://example.test/submit","allow":["team-*"],"selfUpdate":false}
                """);
        AiNativeMarket.configureMarketPolicy(home);
        assertEquals(json.readTree("""
                {"sponsors":false,"submitUrl":false,"allow":["team-*"],"selfUpdate":false}
                """), json.readTree(file.toFile()));

        String unchanged = "{ \"sponsors\":false, \"submitUrl\":false, \"pins\":{\"team-plugin\":\"1.0.1\"} }";
        Files.writeString(file, unchanged);
        AiNativeMarket.configureMarketPolicy(home);
        assertEquals(unchanged, Files.readString(file));
        Files.writeString(file, "{\"allow\":[");
        AiNativeMarket.configureMarketPolicy(home);
        assertEquals("{\"allow\":[", Files.readString(file));
    }

    @Test public void invalidMarketStateIsNeverOverwritten() throws Exception {
        Path profile = root.newFolder("broken").toPath();
        Path state = Files.createDirectories(profile.resolve(".dsh-market")).resolve("state.json");
        Files.writeString(state, "{\"favorites\":[");
        assertThrows(java.io.IOException.class, () -> AiNativeMarket.configureMarketEntry(profile));
        assertEquals("{\"favorites\":[", Files.readString(state));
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
        for (String name : java.util.List.of("package.json", "index.js", "connector.js", "client.js", "cordis.patch.yml")) {
            Files.writeString(source.resolve(name), name);
            Files.copy(source.resolve(name), installed.resolve(name));
        }
        assertTrue(AiNativeMarket.contextMatches(source, installed));
        Files.writeString(installed.resolve("index.js"), "ctx.connection.fetch.register({path:'/api/tianshu-sftp'})");
        assertFalse(AiNativeMarket.contextMatches(source, installed));
        Files.copy(source.resolve("index.js"), installed.resolve("index.js"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        Files.delete(installed.resolve("connector.js"));
        assertFalse(AiNativeMarket.contextMatches(source, installed));
        Files.copy(source.resolve("connector.js"), installed.resolve("connector.js"));
        assertTrue(AiNativeMarket.contextMatches(source, installed));
        Files.delete(installed.resolve("client.js"));
        assertFalse(AiNativeMarket.contextMatches(source, installed));
    }

    @Test public void profileRootUsesAStableConfiguredAbsolutePath() throws Exception {
        Path configured = root.newFolder("profiles").toPath();
        assertEquals(configured.toAbsolutePath().normalize(), AiRuntime.resolveProfileRoot(configured.toString()));
    }
}
