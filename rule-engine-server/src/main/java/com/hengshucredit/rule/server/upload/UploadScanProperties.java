package com.hengshucredit.rule.server.upload;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 上传安全检测的部署配置，提供 ClamD 连接地址、端口与超时设置，缺少扫描地址时文件保持待检。
 */
@Data
@Component
@ConfigurationProperties(prefix = "rule-engine.upload")
public class UploadScanProperties {
    /** 仅部署配置可设置扫描服务地址；不能由上传请求指定。空地址保持待检。 */
    private String antivirusHost = "";
    private int antivirusPort = 3310;
    private int antivirusTimeoutMs = 10000;
}
