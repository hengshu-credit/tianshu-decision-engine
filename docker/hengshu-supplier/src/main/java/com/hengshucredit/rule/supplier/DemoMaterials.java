package com.hengshucredit.rule.supplier;

import java.io.IOException;
import java.nio.file.*;
import java.util.List;
import java.util.Map;

/** 仅限内置模拟机构，固定读取随模拟器交付的两份合成材料。 */
final class DemoMaterials {
    private static final List<String> DOCUMENTS = List.of("authorization.pdf", "guarantee.pdf");

    private DemoMaterials() {}

    static boolean enabled() {
        return Boolean.parseBoolean(System.getenv().getOrDefault("SUPPLIER_DEMO_MATERIALS", "true"));
    }

    static boolean recoverable(String tenant, Map<String,String> request, String error) {
        return "demo".equals(tenant)
                && ("AUTHORIZATION_SFTP_FILE_MISSING".equals(error) || "GUARANTEE_SFTP_FILE_MISSING".equals(error))
                && "samples/authorization.pdf".equals(request.get("authorization_path"))
                && "samples/guarantee.pdf".equals(request.get("guarantee_path"));
    }

    static void install(Path base) throws IOException {
        Path directory=base;
        for (String component : List.of("demo","inbox","samples")) {
            directory=directory.resolve(component);
            if (Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) {
                try { Files.createDirectory(directory); }
                catch (FileAlreadyExistsException ignored) { /* 下方重新核对目录类型。 */ }
            }
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("模拟材料目录不可用或包含链接");
        }
        for (String name : DOCUMENTS) {
            Path target=directory.resolve(name);
            if (Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) {
                // 暂存文件在机构目录外。与 SFTP 正常提交共用硬链接的排他发布语义。
                Path temp=Files.createTempFile(base,".sample-", ".tmp");
                try (var source=DemoMaterials.class.getResourceAsStream("/fixtures/"+name)) {
                    if (source==null) throw new IOException("缺少内置模拟材料 "+name);
                    Files.copy(source,temp,StandardCopyOption.REPLACE_EXISTING);
                    try { Files.createLink(target,temp); }
                    catch (FileAlreadyExistsException ignored) { /* 并发上传先完成。 */ }
                } finally { Files.deleteIfExists(temp); }
            }
            if (!Files.isRegularFile(target,LinkOption.NOFOLLOW_LINKS))
                throw new IOException("模拟材料不是普通文件");
        }
    }
}
