package com.hengshucredit.rule.server.ai;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Set;
import java.nio.file.Files;
import com.hengshucredit.rule.server.sftp.EngineSftpFixture;
import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.upload.UploadSecurity;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.Test;

import static org.junit.Assert.*;

public class OfficeDocumentTest {
    @Rule public TemporaryFolder root = new TemporaryFolder();

    @Test public void officeAndPdfUseOnlyAuthorizedPersonalFiles() throws Exception {
        try (var server = new EngineSftpFixture(root.getRoot().toPath())) {
            var scope = new ConsoleProjectAccess() {
                long id = 7L;
                @Override public Scope current() {
                    return new Scope(id, Set.of(), Set.of("account:ai-use","builtin-sftp:upload","builtin-sftp:download"));
                }
            };
            var scan = new UploadSecurity(null) {
                @Override public Result scan(byte[] bytes) { return new Result("CLEAN","合成样本"); }
            };
            var accounts = new com.hengshucredit.rule.server.sftp.EngineSftpAccounts(server.database());
            var files = new AiFiles(scope, accounts, server.nodeA, scan, server.personalBrowser(scope));
            server.database().update("INSERT INTO console_user(id,username,display_name,password_hash) VALUES(8,'other','其他账户','unused')");
            accounts.configure(7, null, false);
            accounts.configure(8, null, false);
            var data = example("pptx");
            files.saveOffice("分析.pptx","pptx",data);
            var slide = new AiFiles.Reference("分析.pptx");
            assertArrayEquals(data, files.officeSource(null, slide));
            assertTrue(files.collect(List.of(),List.of(slide)).get(0).content().contains("继续复核"));
            assertThrows(IllegalArgumentException.class, () -> files.saveOffice("分析.pptx","pptx",data));
            assertThrows(IllegalArgumentException.class, () -> files.saveOffice("../分析.pptx","pptx",data));
            assertThrows(IllegalArgumentException.class, () -> files.saveOffice("分析.docx","pptx",data));
            var pdf = Files.writeString(root.getRoot().toPath().resolve("files/private/u7/ai/样本.pdf"),"%PDF-1.7");
            var sample = new AiFiles.Reference("样本.pdf");
            assertArrayEquals(Files.readAllBytes(pdf),files.pdf(sample));
            assertThrows(IllegalArgumentException.class, () -> files.pdf(new AiFiles.Reference("../样本.pdf")));
            var folder = Files.createDirectory(pdf.getParent().getParent().resolve("资料"));
            Files.copy(pdf, folder.resolve("原件.pdf"));
            Files.write(folder.resolve("演示.pptx"), data);
            var original = new AiFiles.Reference("ENGINE", null, "资料/演示.pptx");
            assertArrayEquals(data, files.officeSource(null, original));
            assertArrayEquals(Files.readAllBytes(pdf),files.pdf(new AiFiles.Reference("ENGINE", null, "资料/原件.pdf")));
            assertThrows(IllegalArgumentException.class, () -> files.saveOffice(original.path(),"pptx",data));
            scope.id = 8L;
            assertThrows(IllegalArgumentException.class, () -> files.pdf(sample));
            assertThrows(IllegalArgumentException.class, () -> files.officeSource(null, slide));
            assertThrows(IllegalArgumentException.class, () -> files.officeSource(null, original));
            scope.id = 9L;
            assertThrows(ConsoleAccessDeniedException.class, () -> files.pdf(sample));
        }
    }
    private static byte[] example(String format) throws Exception {
        return OfficeDocument.create(new OfficeDocument.Draft("分析", format, List.of(
                new OfficeDocument.Block("heading", "合成测试", null),
                new OfficeDocument.Block("table", null, List.of(List.of("名称","通过率","样本"),
                        List.of("=1+1", "88%", "120"))),
                new OfficeDocument.Block("heading", "措施", null),
                new OfficeDocument.Block("text", "继续复核", null))));
    }

    @Test public void generatesReadableOfficeDocumentsAndNeverEvaluatesModelText() throws Exception {
        for (String format : List.of("xlsx","docx","pptx")) OfficeDocument.validate(format, example(format));
        try (var book = new XSSFWorkbook(new ByteArrayInputStream(example("xlsx")))) {
            var row = book.getSheetAt(0).getRow(2);
            assertEquals(CellType.STRING, row.getCell(0).getCellType());
            assertEquals("=1+1", row.getCell(0).getStringCellValue());
            assertEquals(.88, row.getCell(1).getNumericCellValue(), .0001);
            assertEquals(120, row.getCell(2).getNumericCellValue(), 0);
        }
        try (var doc = new XWPFDocument(new ByteArrayInputStream(example("docx")))) {
            assertEquals("合成测试", doc.getParagraphs().get(0).getText());
            assertEquals("88%", doc.getTables().get(0).getRow(1).getCell(1).getText());
        }
        try (var deck = new XMLSlideShow(new ByteArrayInputStream(example("pptx")))) {
            assertEquals(2, deck.getSlides().size());
            assertTrue(deck.getSlides().get(1).getShapes().stream()
                    .anyMatch(shape -> shape instanceof XSLFTextShape text && text.getText().equals("继续复核")));
        }
    }
    @Test public void validatesConfiguredOfficeBounds() throws Exception {
        var data = example("xlsx");
        OfficeDocument.validate("xlsx", data, 50 << 20);
        assertEquals(10 << 20, OfficePolicy.maxBytes(null));
        assertEquals(30, OfficePolicy.cleanupMinutes(null));
        assertThrows(IllegalArgumentException.class, () -> OfficePolicy.maxBytes(51 << 20));
        assertThrows(IllegalArgumentException.class, () -> OfficePolicy.cleanupMinutes(4));
    }
    @Test public void rejectsWrongTypesAndActiveContentAndUnscopedGatewayRoutes() throws Exception {
        var doc = example("docx");
        assertThrows(IllegalArgumentException.class, () -> OfficeDocument.validate("xlsx", doc));
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            for (String entry : List.of("[Content_Types].xml","word/document.xml","word/vbaProject.bin")) {
                zip.putNextEntry(new ZipEntry(entry));
                zip.closeEntry();
            }
        }
        assertThrows(IllegalArgumentException.class, () -> OfficeDocument.validate("docx", bytes.toByteArray()));
        assertFalse(AiOfficeController.allowed("/universer-api/../other","GET"));
        assertFalse(AiOfficeController.allowed("/universer-api/%2e%2e/other","POST"));
        assertFalse(AiOfficeController.allowed("/worktrees","POST"));
        assertFalse(AiOfficeController.allowed("/uf/other","GET"));
        assertTrue(AiOfficeController.allowed("/units","GET"));
    }
}
