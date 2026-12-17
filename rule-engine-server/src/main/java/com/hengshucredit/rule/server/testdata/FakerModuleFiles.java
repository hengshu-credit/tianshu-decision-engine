package com.hengshucredit.rule.server.testdata;

import java.io.IOException;
import java.net.URI;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.*;
import java.nio.file.attribute.FileAttribute;
import java.util.Map;
import java.util.Set;
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel;
import org.graalvm.polyglot.io.FileSystem;

/** 只将发行包中的本地 JavaScript 模块映射给脚本引擎，禁止写入及访问宿主机目录和网络。 */
final class FakerModuleFiles implements FileSystem {
    private static final String DIST = "/META-INF/resources/_static/at/faker-js/faker/10.6.0/dist/";
    static final Path ROOT = Path.of("tianshu-faker-modules").toAbsolutePath().normalize();

    /**
     * 将路径限定到虚拟根目录中实际存在的 js 模块，目标非法或缺失时报告文件不存在。
     *
     * @param path 脚本引擎请求的虚拟模块路径
     * @return 可从类路径读取的资源名
     * @throws IOException 访问受限的模拟数据模块文件系统失败
     */
    private String resource(Path path) throws IOException {
        Path full = toAbsolutePath(path);
        if (!full.startsWith(ROOT) || !full.toString().endsWith(".js")) throw new NoSuchFileException(path.toString());
        String name = DIST + ROOT.relativize(full).toString().replace('\\', '/');
        if (getClass().getResource(name) == null) throw new NoSuchFileException(name);
        return name;
    }

    /**
     * 将引擎给出的文本转换为路径，实际资源检查在访问前进行。
     *
     * @param path 脚本引擎请求的虚拟模块路径
     * @return 对应的模块路径对象
     */
    @Override public Path parsePath(String path) { return Path.of(path); }
    /**
     * 将模块定位地址转换为路径，供后续虚拟目录校验。
     *
     * @param uri 脚本模块的URI
     * @return 地址对应的路径对象
     */
    @Override public Path parsePath(URI uri) { return Path.of(uri); }
    /**
     * 相对于虚拟模块根解析路径并消除冗余片段。
     *
     * @param path 脚本引擎请求的虚拟模块路径
     * @return 规范化后的虚拟绝对路径
     */
    @Override public Path toAbsolutePath(Path path) { return ROOT.resolve(path).normalize(); }
    /**
     * 确认模块存在且位于合法目录后返回解析位置。
     *
     * @param path 脚本引擎请求的虚拟模块路径
     * @param options 调用方提供的路径解析选项
     * @return 已校验的模块绝对路径
     * @throws IOException 访问受限的模拟数据模块文件系统失败
     */
    @Override public Path toRealPath(Path path, LinkOption... options) throws IOException {
        resource(path);
        return toAbsolutePath(path);
    }
    /**
     * 检查模块是否存在并阻止写访问。
     *
     * @param path 脚本引擎请求的虚拟模块路径
     * @param modes 请求的文件访问模式
     * @param options 调用方提供的路径解析选项
     * @throws IOException 访问受限的模拟数据模块文件系统失败
     */
    @Override public void checkAccess(Path path, Set<? extends AccessMode> modes, LinkOption... options) throws IOException {
        if (modes.contains(AccessMode.WRITE)) throw new AccessDeniedException(path.toString());
        resource(path);
    }
    /**
     * 只接受只读选项，把类路径模块内容装入内存供引擎读取。
     *
     * @param path 脚本引擎请求的虚拟模块路径
     * @param options 请求的文件打开方式
     * @param attrs 文件系统接口附带的创建属性
     * @return 由脚本引擎关闭的可定位内存通道
     * @throws IOException 访问受限的模拟数据模块文件系统失败
     */
    @Override public SeekableByteChannel newByteChannel(Path path, Set<? extends OpenOption> options, FileAttribute<?>... attrs) throws IOException {
        if (!Set.of(StandardOpenOption.READ).containsAll(options)) throw new AccessDeniedException(path.toString());
        try (var stream = getClass().getResourceAsStream(resource(path))) {
            return new SeekableInMemoryByteChannel(stream.readAllBytes());
        }
    }
    /**
     * 为已验证的模块提供固定普通文件属性，避免暴露宿主机信息。
     *
     * @param path 脚本引擎请求的虚拟模块路径
     * @param attributes 文件系统接口请求的属性名
     * @param options 调用方提供的路径解析选项
     * @return 标识普通文件的属性映射
     * @throws IOException 访问受限的模拟数据模块文件系统失败
     */
    @Override public Map<String,Object> readAttributes(Path path, String attributes, LinkOption... options) throws IOException {
        resource(path);
        return Map.of("isRegularFile", true, "isDirectory", false, "isSymbolicLink", false, "isOther", false);
    }
    /**
     * 虚拟模块目录只读，创建目录始终报告访问拒绝。
     *
     * @param dir 引擎申请创建的目录
     * @param attrs 文件系统接口附带的创建属性
     * @throws IOException 访问受限的模拟数据模块文件系统失败
     */
    @Override public void createDirectory(Path dir, FileAttribute<?>... attrs) throws IOException { throw new AccessDeniedException(dir.toString()); }
    /**
     * 拒绝在只读发行包内删除任何路径。
     *
     * @param path 脚本引擎请求的虚拟模块路径
     * @throws IOException 访问受限的模拟数据模块文件系统失败
     */
    @Override public void delete(Path path) throws IOException { throw new AccessDeniedException(path.toString()); }
    /**
     * 禁止枚举模块目录，调用时抛出访问拒绝异常。
     *
     * @param path 脚本引擎请求的虚拟模块路径
     * @param filter 文件系统请求附带的目录筛选条件
     * @return 此实现不会提供目录流
     * @throws IOException 访问受限的模拟数据模块文件系统失败
     */
    @Override public DirectoryStream<Path> newDirectoryStream(Path path, DirectoryStream.Filter<? super Path> filter) throws IOException {
        throw new AccessDeniedException(path.toString());
    }
}
