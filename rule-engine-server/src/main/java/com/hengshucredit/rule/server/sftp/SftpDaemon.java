package com.hengshucredit.rule.server.sftp;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.JdbcTemplateAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import java.nio.file.Path;

/** 单独的非 Web 进程，仅加载账户查询与 SFTP 监听器。 */
@ImportAutoConfiguration({DataSourceAutoConfiguration.class, JdbcTemplateAutoConfiguration.class, org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration.class})
@Import({EngineSftpAccounts.class, EngineSftpProtection.class})
public class SftpDaemon {
    /**
     * 以无 Web 容器模式启动 SFTP 节点，保持进程运行直到收到停服请求。
     *
     * @param args 传给Spring启动流程的命令行参数
     */
    public static void run(String[] args) {
        new SpringApplicationBuilder(SftpDaemon.class).web(WebApplicationType.NONE)
                .properties("spring.main.keep-alive=true").run(args);
    }

    /**
     * 根据节点配置装配监听器及其认证与保护策略。
     *
     * @param accounts SFTP账户与权限查询服务
     * @param protection 认证与传输限流服务
     * @param directory 包含主机密钥与文件内容的服务目录
     * @param bind 监听地址
     * @param port 服务监听端口
     * @param username 独立服务账户的登录名
     * @param password 本次认证所用密码
     * @return 交由 Spring 管理生命周期的 SFTP 服务
     */
    @Bean
    EngineSftpServer listener(EngineSftpAccounts accounts, EngineSftpProtection protection,
                              @Value("${engine.sftp.directory:./data/engine-sftp}") String directory,
                              @Value("${engine.sftp.bind-address:127.0.0.1}") String bind,
                              @Value("${engine.sftp.port:2222}") int port,
                              @Value("${engine.sftp.username:engine-storage}") String username,
                              @Value("${engine.sftp.password:}") String password) {
        return new EngineSftpServer(Path.of(directory), accounts, protection, bind, port, username, password);
    }
}
