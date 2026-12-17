package com.hengshucredit.rule.server.config;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.OptimisticLockerInnerInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import org.apache.ibatis.reflection.MetaObject;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.LocalDateTime;

/** 配置凭据列转换、控制台读写权限、乐观锁、分页及账户与时间字段自动填充。 */
@Configuration
public class MybatisPlusConfig {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private com.hengshucredit.rule.server.security.ConsoleRecordOwnership recordOwnership;
    /**
     * 凭据迁移组件初始化后，向当前会话工厂注册专用类型处理器。
     *
     * @param codec 负责注册文本和 JSON 凭据处理器的组件
     * @param migration 保证历史凭据迁移先于配置注册的初始化依赖
     * @return MyBatis 配置回调
     */
    @Bean
    public com.baomidou.mybatisplus.autoconfigure.ConfigurationCustomizer credentialTypeHandlers(
            com.hengshucredit.rule.server.auth.StoredCredentialCodec codec,
            com.hengshucredit.rule.server.auth.CredentialStorageMigration migration) {
        return codec::register;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private com.hengshucredit.rule.server.security.ConsoleDataPermissionHandler consoleDataPermissionHandler;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private com.hengshucredit.rule.server.security.ConsoleDataWriteInterceptor consoleDataWriteInterceptor;

    /**
     * 依次接入可用的写入校验和数据权限，再追加乐观锁与 MySQL 分页处理。
     *
     * @return 按上述顺序执行的插件链
     */
    @Bean
    public MybatisPlusInterceptor mybatisPlusInterceptor() {
        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
        if (consoleDataWriteInterceptor != null) interceptor.addInnerInterceptor(consoleDataWriteInterceptor);
        if (consoleDataPermissionHandler != null) interceptor.addInnerInterceptor(
                new com.hengshucredit.rule.server.security.ConsoleDataPermissionInterceptor(consoleDataPermissionHandler));
        interceptor.addInnerInterceptor(new OptimisticLockerInnerInterceptor());
        interceptor.addInnerInterceptor(new PaginationInnerInterceptor(DbType.MYSQL));
        return interceptor;
    }

    /**
     * 为业务记录提供插入和更新时的自动填充规则。
     *
     * @return 负责账户归属及时间字段的元信息处理器
     */
    @Bean
    public MetaObjectHandler metaObjectHandler() {
        return new MetaObjectHandler() {
            /**
             * 插入审计实体时采集账户归属，同时按字段填充策略写入创建和更新时间。
             *
             * @param metaObject MyBatis 当前待插入实体的元数据包装
             */
            @Override
            public void insertFill(MetaObject metaObject) {
                if (recordOwnership != null && metaObject.getOriginalObject() instanceof com.hengshucredit.rule.model.entity.AccountOwnedRecord record) {
                    recordOwnership.capture(record);
                }
                this.strictInsertFill(metaObject, "createTime", LocalDateTime.class, LocalDateTime.now());
                this.strictInsertFill(metaObject, "updateTime", LocalDateTime.class, LocalDateTime.now());
            }

            /**
             * 更新时按字段策略补充最近修改时间。
             *
             * @param metaObject 当前待更新实体的元数据包装
             */
            @Override
            public void updateFill(MetaObject metaObject) {
                this.strictUpdateFill(metaObject, "updateTime", LocalDateTime.class, LocalDateTime.now());
            }
        };
    }
}
