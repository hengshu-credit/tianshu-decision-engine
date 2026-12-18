package com.hengshucredit.rule.server.ai;

import org.junit.Test;
import java.net.InetAddress;
import java.util.Set;
import static org.junit.Assert.*;

public class AiLibraryTest {
    @Test public void sdkSuppliesVersionForMessagesOnly() throws Exception {
        for(var api:Set.of("openai-completions","openai-responses","anthropic-messages")) {
            var model=new AiCatalog.ModelAccess("personal:id","model","https://api.example.org/v1",api,
                    4096,"test-only",java.util.List.of(),null,null);
            try(var relay=new AiProviderHttp(model)) {
                var local=relay.bind(model);
                assertEquals("127.0.0.1",java.net.URI.create(local.baseUrl()).getHost());
                assertEquals(!"anthropic-messages".equals(api),local.baseUrl().endsWith("/v1"));
                assertNotEquals(model.token(),local.token());
            }
        }
    }
    @Test public void credentialIsNeverReusedAcrossDestinations() {
        assertEquals("existing",AiLibrary.resolveSecret("a","v1","existing","a","v1","",false));
        assertEquals("",AiLibrary.resolveSecret("a","v1","existing","b","v1","",true));
        assertEquals("replacement",AiLibrary.resolveSecret("a","v1","existing","b","v1","replacement",false));
        assertThrows(IllegalArgumentException.class,()->AiLibrary.resolveSecret("a","v1","existing","b","v1","",false));
        assertThrows(IllegalArgumentException.class,()->AiLibrary.resolveSecret("a","v1","existing","a","v2","",false));
        assertThrows(IllegalArgumentException.class,()->AiLibrary.resolveSecret("a","v1","existing","a","v1","key",true));
    }
    @Test public void personalProvidersRejectCredentialsRedirectTargetsAndNonPublicAddresses() throws Exception {
        for(var value:Set.of("http://localhost:80","https://key@example.org/api","https://example.org/v1?key=test",
                "https://example.org/v1/messages","https://example.org/v1/chat/completions","https://example.org/a/../v1"))
            assertThrows(IllegalArgumentException.class,()->AiProviderHttp.baseUrl(value));
        assertEquals("https://example.org/v1",AiProviderHttp.baseUrl("https://example.org/v1/"));
        for(var ip:Set.of("::1","127.0.0.1","10.1.2.3","172.16.0.1","100.64.0.1","169.254.169.254","fd00::1","::ffff:192.168.1.1"))
            assertFalse(ip,AiProviderHttp.external(InetAddress.getByName(ip)));
        assertTrue(AiProviderHttp.external(InetAddress.getByName("8.8.8.8")));
    }
    @Test public void embeddedSkillsAreUsableByTheWorkerWithoutStorageOrNetwork() {
        var library=new AiLibrary(null,null,null,"unit");
        assertEquals(28,AiLibrary.BUILTINS.size());
        assertTrue(AiLibrary.BUILTINS.stream().map(AiLibrary.Builtin::id).toList()
                .containsAll(Set.of("model-bind","python-debug","python-setup")));
        assertTrue(AiLibrary.BUILTINS.stream().map(AiLibrary.Builtin::id).toList()
                .containsAll(Set.of("impact","diagnosis","boundary","review","lists","access","billing","ledger","migration")));
        for(var b:AiLibrary.BUILTINS) {
            var a=library.skill("builtin/"+b.id());
            assertEquals("text/plain",a.mime());
            assertTrue(a.content().startsWith("---\nname: "+b.id()+"\n"));
            assertTrue(a.content().endsWith(b.guide()));
        }
        assertThrows(IllegalArgumentException.class,()->library.skill("builtin/no-such-skill"));
    }
}
