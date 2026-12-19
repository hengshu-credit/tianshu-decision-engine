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

    @Test public void profileRootUsesAStableConfiguredAbsolutePath() throws Exception {
        Path configured = root.newFolder("profiles").toPath();
        assertEquals(configured.toAbsolutePath().normalize(), AiRuntime.resolveProfileRoot(configured.toString()));
    }
}
