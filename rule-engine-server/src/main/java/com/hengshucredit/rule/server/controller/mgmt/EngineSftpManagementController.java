package com.hengshucredit.rule.server.controller.mgmt;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.server.security.RequirePermission;
import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.service.ConsoleAccountManagementService;
import com.hengshucredit.rule.server.service.ConsoleOperatorResolver;
import com.hengshucredit.rule.server.sftp.EngineSftpAccounts;
import com.hengshucredit.rule.server.sftp.DefaultSftpClient;
import com.hengshucredit.rule.server.sftp.EngineSftpProtection;
import com.hengshucredit.rule.server.system.SystemSettingsAccess;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/** 管理引擎内置 SFTP 的连通性、账户访问、保护策略与封禁记录。系统操作另行核对全局权限。 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/rule/sftp/engine")
public class EngineSftpManagementController {
    private final EngineSftpAccounts accounts;
    private final EngineSftpProtection protection;
    private final ConsoleAccountManagementService management;
    private final ConsoleOperatorResolver operator;
    private final SystemSettingsAccess access;
    private final DefaultSftpClient client;
    private final ConsoleProjectAccess projectAccess;

    /**
     * 核对内置数据源测试权限后试连引擎 SFTP 服务。需 {@code builtin-sftp:test} 权限。
     *
     * @return 连接成功的空响应
     */
    @PostMapping("/test") @RequirePermission("builtin-sftp:test")
    public ApiResponse<Void> test() {
        projectAccess.requirePermission("builtin-sftp:test", null);
        client.testConnection();
        return ApiResponse.ok();
    }

    /**
     * 为 SFTP 管理页查询可配置的控制台账户。需 {@code system:sftp-accounts} 权限。
     *
     * @param request 用于解析当前账户和权限范围的请求
     * @param search 可选的账户搜索词
     * @param page 查询页码
     * @param size 每页显示的条数
     * @return 账户及其 SFTP 授权状态页
     */
    @GetMapping("/accounts") @RequirePermission("system:sftp-accounts")
    public ApiResponse<IPage<EngineSftpAccounts.Account>> accounts(HttpServletRequest request,
            @RequestParam(defaultValue="") String search,@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int size) {
        access.require(request,"system:sftp-accounts");
        return ApiResponse.ok(accounts.list(search,page,size));
    }

    /**
     * 设置或撤销账户 SFTP 访问，提交时携带读取到的权限版本。
     *
     * @param mode 文件访问模式
     * @param publicKey 公钥认证使用的 SSH 公钥
     * @param revoke 是否撤销访问，撤销时不再设置访问模式
     * @param revision 读取时的账户权限版本
     * @param authMode 选择控制台密码、独立密码或公钥认证
     * @param password 设置独立密码时提供的新密码
     */
    public record Access(EngineSftpAccounts.AccessMode mode, String publicKey, boolean revoke, long revision,
                         EngineSftpAccounts.AuthMode authMode, String password) {
        /**
         * 生成排除密码和公钥内容的调试文本。
         *
         * @return 仅含访问模式及认证方式的摘要
         */
        @Override public String toString() { return "Access[mode=" + mode + ", authMode=" + authMode + "]"; }
    }
    /**
     * 按账户权限版本检查并应用 SFTP 配置或撤销访问。需 {@code system:sftp-accounts} 权限。
     *
     * @param request 用于解析当前账户和权限范围的请求
     * @param id 目标控制台账户主键
     * @param data 访问模式、认证材料、撤销标记和权限版本
     * @return 授权处理完成的空响应
     */
    @PutMapping("/accounts/{id}") @RequirePermission("system:sftp-accounts")
    public ApiResponse<Void> account(HttpServletRequest request,@PathVariable long id,@RequestBody Access data) {
        access.require(request,"system:sftp-accounts");
        management.configureSftp(id, data.mode(), data.publicKey(), data.revoke(), data.revision(),
                data.authMode(), data.password(), operator.resolve());
        return ApiResponse.ok();
    }

    /**
     * 查看当前引擎 SFTP 的登录防护策略。需 {@code system:sftp-policy} 权限。
     *
     * @param request 用于解析当前账户和权限范围的请求
     * @return 已生效的保护配置
     */
    @GetMapping("/policy") @RequirePermission("system:sftp-policy")
    public ApiResponse<EngineSftpProtection.Policy> policy(HttpServletRequest request) {
        access.require(request,"system:sftp-policy");
        return ApiResponse.ok(protection.policy());
    }

    /**
     * 校验系统策略管理权限并写入新的登录防护设置。需 {@code system:sftp-policy} 权限。
     *
     * @param request 用于解析当前账户和权限范围的请求
     * @param policy 本次提交的防护配置
     * @return 保存后的保护策略
     */
    @PutMapping("/policy") @RequirePermission("system:sftp-policy")
    public ApiResponse<EngineSftpProtection.Policy> policy(HttpServletRequest request,@RequestBody EngineSftpProtection.Policy policy) {
        access.require(request,"system:sftp-policy");
        return ApiResponse.ok(protection.save(policy));
    }

    /**
     * 查询当前可管理的 SFTP 登录封禁记录。需 {@code system:sftp-unblock} 权限。
     *
     * @param request 用于解析当前账户和权限范围的请求
     * @param page 查询页码
     * @param size 每页显示的条数
     * @return 可用于核对和解除限制的封禁页
     */
    @GetMapping("/bans") @RequirePermission("system:sftp-unblock")
    public ApiResponse<IPage<EngineSftpProtection.Ban>> bans(HttpServletRequest request,
            @RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int size) {
        access.require(request,"system:sftp-unblock");
        return ApiResponse.ok(protection.bans(page,size));
    }

    /**
     * 请求解除列表中选中的一次封禁，携带原截止时间以识别过期选择。
     *
     * @param subject 被封禁的主体标识
     * @param blockedUntil 列表查询返回的原封禁截止值
     */
    public record Release(String subject,long blockedUntil) {}
    /**
     * 核对解封权限及目标封禁信息后解除限制。需 {@code system:sftp-unblock} 权限。
     *
     * @param request 用于解析当前账户和权限范围的请求
     * @param ban 被封禁主体及读取时的截止值
     * @return 请求处理成功的空响应
     */
    @PostMapping("/unblock") @RequirePermission("system:sftp-unblock")
    public ApiResponse<Void> unblock(HttpServletRequest request,@RequestBody Release ban) {
        access.require(request,"system:sftp-unblock");
        protection.unblock(ban.subject(),ban.blockedUntil());
        return ApiResponse.ok();
    }
}
