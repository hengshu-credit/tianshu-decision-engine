package com.hengshucredit.rule.server.search;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class KibanaDiscoverUrlTest {
    @Test
    public void keepsPublicBasePathAndPortAndTrimsTrailingSlash() {
        assertEquals("https://console.example/es",
                KibanaDiscoverSetup.baseUrl("https://console.example/es"));
        assertEquals("https://console.example/es",
                KibanaDiscoverSetup.baseUrl("https://console.example/es/"));
        assertEquals("http://localhost:28092",
                KibanaDiscoverSetup.baseUrl("http://localhost:28092"));
    }

    @Test
    public void hidesUnconfiguredAndUnsafeAddresses() {
        for (String address : new String[] {null, " ", "/es", "//console.example/es",
                "ftp://console.example", "http://user:password@console.example/es",
                "https://console.example/es?token=value", "https://console.example/es#section",
                "https://bad host/es", "http://localhost:70000"}) {
            assertNull(KibanaDiscoverSetup.baseUrl(address));
        }
    }
}
