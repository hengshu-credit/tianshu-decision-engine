package com.hengshucredit.rule.server.sftp;

import com.hengshucredit.rule.server.ai.AiFiles;
import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.upload.UploadSecurity;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.*;


public class AiDirectoryTest {
    @Rule public TemporaryFolder root = new TemporaryFolder();
    private static final Set<String> RIGHTS=Set.of("account:ai-use","builtin-sftp:download","builtin-sftp:upload");
    private static final class User extends ConsoleProjectAccess {
        Scope scope=new Scope(7L,Set.of(),RIGHTS);
        @Override public Scope current(){return scope;}
    }

    private static final class Scan extends UploadSecurity {
        String status = "CLEAN";
        Scan() { super(null); }
        @Override public Result scan(byte[] content) { return new Result(status,"测试扫描"); }
    }

    @Test public void twoAccountsHaveDisjointFileListsAndNoParentAccess() throws Exception {
        try (var fixture=new EngineSftpFixture(root.getRoot().toPath())) {
            var db=fixture.database();
            db.update("INSERT INTO console_user(id,username,display_name,password_hash) VALUES(8,'new-user','另一位用户','unused')");
            fixture.accounts.configure(7,null,false);
            fixture.accounts.configure(8,null,false);
            var identity=new User();
            var scanner=new Scan();
            scanner.status="CLEAN";
            var service=new AiFiles(identity,fixture.accounts,fixture.nodeA,scanner,fixture.personalBrowser(identity));
            assertTrue(service.list().isEmpty());
            service.save("分析.md","我的结果");
            Files.writeString(root.getRoot().toPath().resolve("files/private/u7/confidential.md"),"不可见");
            assertEquals(List.of("分析.md"), service.list().stream().map(DefaultSftpClient.AiFile::name).toList());
            for (String path : List.of("../confidential.md","/private/u7/confidential.md","..\\a.md","%2e%2e%2fsecret.md","sub/ok.md","D:secret.md",".upload-temp.md")) {
                assertThrows(IllegalArgumentException.class,()->service.collect(List.of(),List.of(new AiFiles.Reference(path))));
                assertThrows(IllegalArgumentException.class,()->service.save(path,"覆盖"));
            }
            assertThrows(IllegalArgumentException.class,()->service.save("分析.md","不覆盖"));
            identity.scope=new ConsoleProjectAccess.Scope(8L,Set.of(),RIGHTS);
            assertTrue(service.list().isEmpty());
            var selected = List.of(new AiFiles.Reference("分析.md"));
            assertThrows(IllegalArgumentException.class,()->service.collect(List.of(),selected));
            service.save("分析.md","其他结果");
            assertEquals("其他结果",service.collect(List.of(),selected).get(0).content());
            identity.scope=new ConsoleProjectAccess.Scope(7L,Set.of(),RIGHTS);
            assertEquals("我的结果",service.collect(List.of(),selected).get(0).content());
            fixture.accounts.setMode(7,EngineSftpAccounts.AccessMode.READ_ONLY);
            assertEquals(1,service.list().size());
            assertThrows(ConsoleAccessDeniedException.class,()->service.save("保存.md","拒绝"));
            fixture.accounts.setMode(7,EngineSftpAccounts.AccessMode.SUSPENDED);
            assertThrows(ConsoleAccessDeniedException.class,service::list);
        }
    }

    @Test public void uploadIsIndependentOfSftpButRequiresAiAndCleanScan() throws Exception {
        var identity=new User();
        var scanner=new Scan();
        var files=new AiFiles(identity,null,null,scanner,null);
        var document=new MockMultipartFile("files","demo.csv","text/csv","a,b\n1,2".getBytes(StandardCharsets.UTF_8));
        identity.scope=new ConsoleProjectAccess.Scope(7L,Set.of(),Set.of("account:ai-use"));
        assertThrows(ConsoleAccessDeniedException.class,files::list);
        assertThrows(ConsoleAccessDeniedException.class,()->files.save("result.md","no"));
        scanner.status="PENDING";
        assertThrows(IllegalArgumentException.class,()->files.collect(List.of(document),List.of()));
        scanner.status="CLEAN";
        assertEquals("a,b\n1,2",files.collect(List.of(document),List.of()).get(0).content());
        identity.scope=new ConsoleProjectAccess.Scope(7L,Set.of(1L),Set.of("builtin-sftp:download"));
        assertThrows(ConsoleAccessDeniedException.class,()->files.collect(List.of(document),List.of()));
        identity.scope=null;
        assertThrows(ConsoleAccessDeniedException.class,files::list);
    }
}
