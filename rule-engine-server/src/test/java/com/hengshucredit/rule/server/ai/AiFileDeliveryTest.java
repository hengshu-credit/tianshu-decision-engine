package com.hengshucredit.rule.server.ai;

import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.sftp.EngineSftpAccounts;
import com.hengshucredit.rule.server.sftp.EngineSftpFixture;
import com.hengshucredit.rule.server.upload.UploadSecurity;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.List;
import org.springframework.mock.web.MockMultipartFile;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

public class AiFileDeliveryTest {
    @Rule public TemporaryFolder root=new TemporaryFolder();
    @Test public void onlyCompletedTextFilesAreStoredUnderTheirOwnerWithoutOverwriting() throws Exception {
        try(var server=new EngineSftpFixture(root.getRoot().toPath())) {
            var access=new ConsoleProjectAccess(){
                long actor=7L;
                boolean writable=true;
                @Override public Scope current() {
                    return new Scope(actor,Set.of(),writable?
                        Set.of("account:ai-use","builtin-sftp:upload","builtin-sftp:download"):Set.of("account:ai-use","builtin-sftp:download"));
                }
            };
            var accounts=new EngineSftpAccounts(server.database());
            server.database().update("INSERT INTO console_user(id,username,display_name,password_hash) VALUES(8,'other','其他账户','unused')");
            accounts.configure(7,null,false);
            accounts.configure(8,null,false);
            var scanner=new UploadSecurity(null) {
                @Override public Result scan(byte[] bytes){
                    return new Result(new String(bytes,StandardCharsets.UTF_8).contains("blocked")?"QUARANTINED":"CLEAN","测试");
                }
            };
            var files=new AiFiles(access,accounts,server.nodeA,scanner,server.personalBrowser(access));
            var checks=new AtomicInteger();
            String mode="workspace-write";
            String answer="普通说明\n```json\n{}\n```\n```tianshu-action\n{}\n```";
            for(String invalid:new String[]{answer,"```file:../路径.md\nno\n```","```file:文件.xlsx\nno\n```","```file:未完成.md\nno"}){
                assertTrue(files.deliverGenerated(invalid,mode,checks::incrementAndGet).isEmpty());
            }
            String file="```file:表.csv\r\n字段,数值\r\n评分,12\r\n```";
            assertEquals("READ_ONLY",files.deliverGenerated(file,"read-only",checks::incrementAndGet).get(0).status());
            access.writable=false;
            assertEquals("NO_ACCESS",files.deliverGenerated(file,mode,checks::incrementAndGet).get(0).status());
            access.writable=true;
            assertEquals(0,checks.get());
            var results=files.deliverGenerated(answer+"\n"+file+"\n```file:风险.txt\nblocked\n```\n```file:表.csv\n二次结果\n```",mode,checks::incrementAndGet);
            assertEquals(3,results.size());
            assertEquals(2,checks.get());
            assertEquals("表.csv",results.get(0).savedName());
            assertEquals("FAILED",results.get(1).status());
            assertEquals("SAVED",results.get(2).status());
            assertNotEquals("表.csv",results.get(2).savedName());
            assertEquals(2,files.list().size());
            assertEquals("字段,数值\r\n评分,12",new String(server.nodeA.readAiFile(7,"表.csv",2000),StandardCharsets.UTF_8));
            assertEquals("二次结果",new String(server.nodeA.readAiFile(7,results.get(2).savedName(),2000),StandardCharsets.UTF_8));
            var retry = files.deliverGenerated(file+"\n```file:表.csv\n二次结果\n```", mode, checks::incrementAndGet);
            assertEquals(results.get(0), retry.get(0));
            assertEquals(results.get(2), retry.get(1));
            assertEquals(2, files.list().size());
            files.save("修订.json","{\"value\":0}");
            var arbitrary = files.generate("""
                    ```file:Dockerfile
                    FROM scratch
                    ```
                    ```file:test.py
                    print(42)
                    ```
                    ```file-base64:任意.custom
                    AAH/
                    ```
                    ```file-office:结果.xlsx
                    [{"type":"table","rows":[["字段","值"],["测试","42"]]}]
                    ```
                    """, mode, checks::incrementAndGet);
            assertEquals(4, arbitrary.deliveries().size());
            assertTrue(arbitrary.deliveries().stream().allMatch(d -> "SAVED".equals(d.status())));
            assertFalse(arbitrary.answer().contains("AAH/"));
            assertFalse(arbitrary.answer().contains("file-office"));
            var binary = arbitrary.deliveries().get(2);
            assertArrayEquals(new byte[]{0,1,-1}, binary.data());
            assertNull(binary.metadata().data());
            assertArrayEquals(binary.data(), server.nodeA.readAiFile(7, "任意.custom", 100));
            assertEquals("FROM scratch", new String(server.nodeA.readAiFile(7, "Dockerfile", 100), StandardCharsets.UTF_8));
            var second = files.deliverGenerated("```file:Dockerfile\nFROM alpine\n```", mode, checks::incrementAndGet);
            assertTrue(second.get(0).savedName().startsWith("Dockerfile-"));
            try (var book = new org.apache.poi.xssf.usermodel.XSSFWorkbook(
                    new java.io.ByteArrayInputStream(arbitrary.deliveries().get(3).data()))) {
                assertEquals(42, book.getSheetAt(0).getRow(1).getCell(1).getNumericCellValue(), 0);
            }
            files.saveBinary(new MockMultipartFile("file", "另存.raw", "application/octet-stream", binary.data()));
            assertArrayEquals(binary.data(), server.nodeA.readAiFile(7, "另存.raw", 100));
            for (String bad : List.of("bad:%%%%","fake.xlsx:AAH/","fake.pdf:AAH/")) {
                var invalid = files.generate("```file-base64:" + bad.replace(":", "\n") + "\n```", mode, checks::incrementAndGet);
                assertEquals("INVALID_CONTENT", invalid.deliveries().get(0).status());
                assertNull(invalid.deliveries().get(0).data());
            }
            var blocked = files.generate("```file-base64:bad.dat\nYmxvY2tlZA==\n```", "read-only", checks::incrementAndGet);
            assertNull(blocked.deliveries().get(0).data());
            assertFalse(blocked.answer().contains("YmxvY2tlZA=="));
            assertThrows(IllegalArgumentException.class,()->files.save("修订.json","{}"));
            assertThrows(IllegalArgumentException.class,()->files.save("../越界.txt","no"));
            assertThrows(IllegalArgumentException.class,()->files.save("run.exe","no"));
            access.actor=8L;
            assertTrue(files.list().isEmpty());
            assertEquals("FAILED",files.deliverGenerated(file,mode,()->{throw new IllegalArgumentException("会话已删除");}).get(0).status());
            assertTrue(files.list().isEmpty());
        }
    }

    @Test public void preserveUploadedBytesAfterValidatingEntireBatchWithoutCopyingSftpReferences() throws Exception {
        try (var server = new EngineSftpFixture(root.getRoot().toPath())) {
            var access = new ConsoleProjectAccess() {
                @Override public Scope current() {
                    return new Scope(7L, Set.of(), Set.of("account:ai-use","builtin-sftp:upload","builtin-sftp:download"));
                }
            };
            var accounts = new EngineSftpAccounts(server.database());
            accounts.configure(7, null, false);
            var scanner = new UploadSecurity(null) {
                @Override public Result scan(byte[] bytes) {
                    return new Result(bytes[0] == 0 ? "QUARANTINED" : "CLEAN", "测试");
                }
            };
            var files = new AiFiles(access, accounts, server.nodeA, scanner, server.personalBrowser(access));
            var csv = new MockMultipartFile("files", "字段.csv", "text/csv", "评分,0\r\n".getBytes(StandardCharsets.UTF_8));
            var bad = new MockMultipartFile("files", "恶意.txt", "text/plain", new byte[]{0});
            var checks = new AtomicInteger();
            String mode = "workspace-write";
            assertThrows(IllegalArgumentException.class, () -> files.collectForTurn(List.of(csv, bad), List.of(), mode, checks::incrementAndGet));
            var duplicateCsv = new MockMultipartFile("files", "字段.csv", "text/csv", "评分,1\r\n".getBytes(StandardCharsets.UTF_8));
            var duplicateNames = files.collectForTurn(List.of(csv, duplicateCsv), List.of(), "read-only", checks::incrementAndGet);
            assertEquals(List.of("字段.csv", "字段-2.csv"), duplicateNames.attachments().stream().map(AiFiles.Attachment::name).toList());
            assertEquals("评分,0\r\n", duplicateNames.attachments().get(0).content());
            assertEquals("评分,1\r\n", duplicateNames.attachments().get(1).content());
            assertEquals(List.of("READ_ONLY", "READ_ONLY"), duplicateNames.uploads().stream().map(AiFiles.Delivery::status).toList());
            assertEquals("READ_ONLY", files.collectForTurn(List.of(csv), List.of(), "read-only", checks::incrementAndGet).uploads().get(0).status());
            assertTrue(files.list().isEmpty());
            var data = new java.io.ByteArrayOutputStream();
            try (var book = new org.apache.poi.xssf.usermodel.XSSFWorkbook()) {
                book.createSheet("输入").createRow(0).createCell(0).setCellValue("原始内容");
                book.write(data);
            }
            var xlsx = new MockMultipartFile("files", "输入.xlsx", "application/octet-stream", data.toByteArray());
            var png = new MockMultipartFile("files", "原图.png", "image/png", java.util.Base64.getDecoder().decode(
                    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jR7sAAAAASUVORK5CYII="));
            var originals = List.<org.springframework.web.multipart.MultipartFile>of(csv, xlsx, png);
            var result = files.collectForTurn(originals, List.of(), mode, checks::incrementAndGet);
            assertEquals(3, checks.get());
            assertTrue(result.attachments().get(1).content().contains("原始内容"));
            for (int i = 0; i < originals.size(); i++) {
                var receipt = result.uploads().get(i);
                assertEquals("UPLOAD", receipt.kind());
                assertEquals("SAVED", receipt.status());
                assertEquals(originals.get(i).getSize(), receipt.size());
                assertArrayEquals(originals.get(i).getBytes(), server.nodeA.readAiFile(7, receipt.savedName(), AiFiles.MAX_BYTES));
            }
            var ref = new AiFiles.Reference("字段.csv");
            assertTrue(files.collectForTurn(List.of(), List.of(ref), mode, checks::incrementAndGet).uploads().isEmpty());
            assertEquals(result.uploads(), files.collectForTurn(originals, List.of(), mode, checks::incrementAndGet).uploads());
            assertEquals(3, files.list().size());
            var pdf = new MockMultipartFile("file", "资料.pdf", "application/pdf", "%PDF-1.7".getBytes(StandardCharsets.US_ASCII));
            assertThrows(IllegalArgumentException.class, () -> files.retainPdf(csv, mode, checks::incrementAndGet));
            var saved = files.retainPdf(pdf, mode, checks::incrementAndGet);
            assertArrayEquals(pdf.getBytes(), server.nodeA.readAiFile(7, saved.savedName(), 100));
            accounts.setMode(7, EngineSftpAccounts.AccessMode.READ_ONLY);
            assertEquals("NO_ACCESS", files.collectForTurn(List.of(csv), List.of(), mode, checks::incrementAndGet).uploads().get(0).status());
        }
    }
}
