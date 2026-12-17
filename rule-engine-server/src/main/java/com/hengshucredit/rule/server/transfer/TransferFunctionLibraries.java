package com.hengshucredit.rule.server.transfer;

import com.hengshucredit.rule.server.artifact.Sha256Digests;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.jar.JarFile;

/**
 * 仅从部署管理员指定的扩展目录采集实际使用的函数 JAR。导入时核对目标端部署内容，包中附件不会自动加载执行。
 */
@Component
public class TransferFunctionLibraries {
    private final Path directory;
    @jakarta.annotation.Resource private org.springframework.context.ApplicationContext context;
    /**
     * 配置允许导出已部署函数扩展的本地目录。
     *
     * @param directory 扩展 JAR 所在目录
     */
    public TransferFunctionLibraries(@Value("${RULE_FUNCTION_EXTENSION_DIRECTORY:./extensions/functions}") String directory) {
        this.directory = Path.of(directory).toAbsolutePath().normalize();
    }

    /**
     * 本轮导出缓存的一份实际部署的函数扩展，同一文件可以服务多个函数。
     *
     * @param digest 完整 JAR 的 SHA-256 摘要
     * @param bytes 扩展文件原始字节
     */
    record Library(String digest, byte[] bytes) {}
    /**
     * 包内函数对已部署扩展的要求，供目标环境检查实现是否存在且内容相同。
     *
     * @param className Java 实现类名或 Bean 名
     * @param digest 要求匹配的 JAR 摘要
     */
    record Requirement(String className, String digest) {
        /**
         * 按扩展摘要定位迁移归档中的共享 JAR。
         *
         * @return 以摘要命名的函数库路径
         */
        String path() { return "function-jars/" + digest + ".jar"; }
    }

    /**
     * 从 Java 类或 Bean 的真实代码来源定位扩展目录下的 JAR，验证类文件后缓存字节与摘要。
     *
     * @param config 资源业务配置
     * @param cache 本次打包按真实路径复用的扩展缓存
     * @return 已部署的扩展，非本机扩展时为 null
     */
    Library deployed(Map<String,Object> config, Map<Path,Library> cache) {
        boolean javaFunction = "JAVA".equals(config.get("implType"));
        if (!javaFunction && !"BEAN".equals(config.get("implType"))) return null;
        if (!(config.get(javaFunction ? "implClass" : "implBeanName") instanceof String name)) return null;
        try {
            Class<?> implementation;
            if (javaFunction) {
                implementation = Class.forName(name, false, getClass().getClassLoader());
            } else {
                if (context == null || !context.containsBean(name)) return null;
                implementation = context.getType(name, false);
            }
            if (implementation == null) return null;
            implementation = org.springframework.util.ClassUtils.getUserClass(implementation);
            var origin = implementation.getProtectionDomain().getCodeSource();
            if (origin == null || !"file".equals(origin.getLocation().getProtocol()) || !Files.isDirectory(directory)) return null;
            Path file = Path.of(origin.getLocation().toURI()).toRealPath();
            if (!Files.isRegularFile(file) || !directory.toRealPath().equals(file.getParent())
                    || !file.getFileName().toString().endsWith(".jar")) return null;
            try (var jar = new JarFile(file.toFile())) {
                if (jar.getJarEntry(implementation.getName().replace('.', '/') + ".class") == null) throw new IllegalArgumentException("扩展文件不包含函数类：" + name);
            }
            Library cached = cache.get(file);
            if (cached != null) return cached;
            byte[] bytes = Files.readAllBytes(file);
            Library library = new Library(Sha256Digests.bytes(bytes), bytes);
            cache.put(file, library);
            return library;
        } catch (ClassNotFoundException unavailable) {
            return null;
        } catch (IOException | URISyntaxException | LinkageError e) {
            throw new IllegalArgumentException("无法核对已部署的函数扩展：" + name,e);
        }
    }

    /**
     * 对照目标已部署的函数库摘要检查迁移要求，不自动安装附件。
     *
     * @param required 包内实现名称及扩展摘要
     * @param config 资源业务配置
     * @param cache 本轮已查验的本机扩展
     * @return 缺少或不匹配时的部署提示，匹配时为 null
     */
    String issue(Requirement required, Map<String,Object> config, Map<Path,Library> cache) {
        Library installed = deployed(config, cache);
        if (installed == null || !installed.digest().equals(required.digest())) {
            return required.className() + " 需要部署包内 " + required.path() + " 并重启执行节点；现有扩展不会被覆盖";
        }
        return null;
    }
}
