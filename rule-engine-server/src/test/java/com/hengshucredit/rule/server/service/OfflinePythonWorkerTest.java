package com.hengshucredit.rule.server.service;

import org.junit.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.*;

public class OfflinePythonWorkerTest {
    @Test public void sandboxClearsEnvironmentDropsCapabilitiesAndMountsOnlyItsPrivateImage() {
        Path image = Path.of("offline-images", "a".repeat(64));
        ProcessBuilder builder = OfflinePythonWorker.command(image);
        assertTrue(builder.environment().isEmpty());
        var args = builder.command();
        assertEquals("/usr/bin/bwrap", args.get(0));
        assertTrue(args.containsAll(List.of("--unshare-all", "--unshare-net", "--clearenv", "--die-with-parent")));
        int mount = args.indexOf("--ro-bind");
        assertEquals(List.of("--ro-bind", image.toString(), "/"), args.subList(mount, mount + 3));
        assertEquals(mount, args.lastIndexOf("--ro-bind"));
        assertFalse(args.contains("--bind"));
        assertEquals("ALL", args.get(args.indexOf("--cap-drop") + 1));
        assertEquals(ProcessBuilder.Redirect.DISCARD, builder.redirectError());
    }
}
