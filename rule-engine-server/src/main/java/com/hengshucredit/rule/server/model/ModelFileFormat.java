package com.hengshucredit.rule.server.model;

import org.apache.commons.compress.archivers.sevenz.SevenZFile;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.zip.ZipArchiveInputStream;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * 根据模型文件名识别格式，检查 Python 源文件编码或归档头，再交由相应模型处理流程继续验证。
 */
public final class ModelFileFormat {
    public static final String PYTHON = "PYTHON_PACKAGE";
    public static final long PYTHON_MAX_BYTES = 1L << 30;
    public static final String PYTHON_SIZE_PROPERTY = "${rule-engine.model.python-max-file-size-bytes:1073741824}";
    /**
     * 限制实例化，统一判断模型上传格式和 Python 文件容器。
     */
    private ModelFileFormat() {}

    /**
     * 按后缀识别 ONNX、PMML、Python 源文件与模型归档，不支持时拒绝上传。
     *
     * @param name 上传文件的原始名称
     * @return 平台使用的模型格式标识
     */
    public static String detect(String name) {
        String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".onnx")) return "ONNX";
        if (lower.endsWith(".pmml")) return "PMML";
        if (lower.endsWith(".py") || lower.endsWith(".zip") || lower.endsWith(".tar")
                || lower.endsWith(".tar.gz") || lower.endsWith(".tgz") || lower.endsWith(".7z")
                || lower.endsWith(".tar.bz2") || lower.endsWith(".tbz2")
                || lower.endsWith(".tar.xz") || lower.endsWith(".txz")) return PYTHON;
        throw new IllegalArgumentException("不支持的模型文件格式，请选择 ONNX、PMML、Python 源文件或 Python 模型归档");
    }

    /**
     * 外层格式先与文件名核对；目录树、入口和逐文件边界由隔离的模型构建流程校验。
     *
     * @param filename 上传文件名称
     * @param bytes 待核对的模型文件字节
     */
    public static void checkPythonContainer(String filename, byte[] bytes) {
        String lower = filename.toLowerCase(Locale.ROOT);
        boolean valid;
        if (lower.endsWith(".py")) {
            try {
                valid = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).chars().noneMatch(c -> c == 0);
            } catch (CharacterCodingException error) { valid = false; }
        } else if (lower.endsWith(".zip")) {
            valid = ZipArchiveInputStream.matches(bytes, bytes.length);
        } else if (lower.endsWith(".7z")) {
            valid = SevenZFile.matches(bytes, bytes.length);
        } else if (lower.endsWith(".tar.bz2") || lower.endsWith(".tbz2")) {
            valid = bytes.length >= 4 && bytes[0] == 'B' && bytes[1] == 'Z' && bytes[2] == 'h'
                    && bytes[3] >= '1' && bytes[3] <= '9';
        } else if (lower.endsWith(".tar.xz") || lower.endsWith(".txz")) {
            valid = bytes.length >= 6 && bytes[0] == (byte) 0xfd && bytes[1] == '7' && bytes[2] == 'z'
                    && bytes[3] == 'X' && bytes[4] == 'Z' && bytes[5] == 0;
        } else if (lower.endsWith(".tar")) {
            valid = TarArchiveInputStream.matches(bytes, bytes.length);
        } else {
            valid = (lower.endsWith(".tar.gz") || lower.endsWith(".tgz")) && bytes.length >= 10 && bytes[0] == (byte) 0x1f && bytes[1] == (byte) 0x8b && bytes[2] == 8;
        }
        if (!valid) throw new IllegalArgumentException("Python 模型文件内容与文件格式不一致");
    }
}
