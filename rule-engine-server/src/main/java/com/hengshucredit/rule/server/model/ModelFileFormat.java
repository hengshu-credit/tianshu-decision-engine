package com.hengshucredit.rule.server.model;

import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.zip.ZipArchiveInputStream;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

public final class ModelFileFormat {
    public static final String PYTHON = "PYTHON_PACKAGE";
    private ModelFileFormat() {}

    public static String detect(String name) {
        String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".onnx")) return "ONNX";
        if (lower.endsWith(".pmml")) return "PMML";
        if (lower.endsWith(".py") || lower.endsWith(".zip") || lower.endsWith(".tar")
                || lower.endsWith(".tar.gz") || lower.endsWith(".tgz")) return PYTHON;
        throw new IllegalArgumentException("不支持的模型文件格式，请选择 ONNX、PMML、Python 源文件或 Python 模型归档");
    }

    /** 外层格式先与文件名核对；目录树、入口和逐文件边界由隔离的模型构建流程校验。 */
    public static void checkPythonContainer(String filename, byte[] bytes) {
        String lower = filename.toLowerCase(Locale.ROOT);
        boolean valid;
        if (lower.endsWith(".py")) {
            try {
                valid = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).chars().noneMatch(c -> c == 0);
            } catch (CharacterCodingException error) { valid = false; }
        } else if (lower.endsWith(".zip")) {
            valid = ZipArchiveInputStream.matches(bytes, bytes.length);
        } else if (lower.endsWith(".tar")) {
            valid = TarArchiveInputStream.matches(bytes, bytes.length);
        } else {
            valid = bytes.length >= 10 && bytes[0] == (byte) 0x1f && bytes[1] == (byte) 0x8b && bytes[2] == 8;
        }
        if (!valid) throw new IllegalArgumentException("Python 模型文件内容与文件格式不一致");
    }
}
