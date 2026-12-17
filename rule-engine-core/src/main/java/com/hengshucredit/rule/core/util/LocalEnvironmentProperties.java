package com.hengshucredit.rule.core.util;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 按服务名加载单行环境变量文件，供源码启动、JAR 运行和容器部署共用同一套配置。
 */
public final class LocalEnvironmentProperties {
    /**
     * 限制实例化，本地服务配置文件通过静态入口读取。
     */
    private LocalEnvironmentProperties() {
    }

    /**
     * 先读取父目录，再读取当前目录下的同名服务环境文件，同名键以后者为准。
     *
     * @param directory 启动时的工作目录
     * @param serviceFile 本服务使用的文件名，如 .env.client
     * @return 合并的配置映射，文件均不存在时为空
     */
    public static Map<String, Object> load(Path directory, String serviceFile) {
        Path current = directory.toAbsolutePath().normalize();
        Map<String, Object> values = new LinkedHashMap<>();
        if (current.getParent() != null) read(current.getParent().resolve(serviceFile), values);
        read(current.resolve(serviceFile), values);
        return values;
    }

    /**
     * 按 UTF-8 逐行解析环境配置，识别 export、引号及注释，文件不存在时跳过。
     *
     * @param file 待加载的环境文件
     * @param values 接收配置的映射，同名键覆盖旧值
     * @throws IllegalStateException 文件不可读或单行格式非法
     */
    private static void read(Path file, Map<String, Object> values) {
        if (!Files.exists(file)) return;
        try {
            int number = 0;
            for (String raw : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                number++;
                String line = raw.strip();
                if (number == 1 && line.startsWith("\uFEFF")) line = line.substring(1).strip();
                if (line.isEmpty() || line.startsWith("#")) continue;
                if (line.startsWith("export ")) line = line.substring(7).stripLeading();
                int separator = line.indexOf('=');
                if (separator < 1) throw invalid(file, number);
                String key = line.substring(0, separator).strip();
                if (!key.matches("[A-Za-z_][A-Za-z0-9_.-]*")) throw invalid(file, number);
                String value = line.substring(separator + 1).strip();
                if (value.startsWith("'") || value.startsWith("\"")) {
                    char quote = value.charAt(0);
                    int end = value.indexOf(quote, 1);
                    if (end < 0) throw invalid(file, number);
                    String remainder = value.substring(end + 1).strip();
                    if (!remainder.isEmpty() && !remainder.startsWith("#")) throw invalid(file, number);
                    value = value.substring(1, end);
                } else {
                    int comment = value.indexOf('#');
                    if (comment >= 0) value = value.substring(0, comment).stripTrailing();
                }
                values.put(key, value);
            }
        } catch (IOException error) {
            throw new IllegalStateException("Unable to read local configuration: " + file, error);
        }
    }

    /**
     * 报告环境配置错误位置，避免在启动日志中拼入配置值。
     *
     * @param file 出错文件
     * @param line 从一开始的行号
     * @return 仅包含文件和行号的格式异常
     */
    private static IllegalStateException invalid(Path file, int line) {
        // Never include a credential's value in startup errors.
        return new IllegalStateException("Invalid single-line dotenv setting: " + file + ":" + line);
    }
}
