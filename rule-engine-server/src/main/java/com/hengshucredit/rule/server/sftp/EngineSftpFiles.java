package com.hengshucredit.rule.server.sftp;

import com.hengshucredit.rule.server.security.ConsoleProjectAccess;
import com.hengshucredit.rule.server.security.ConsoleAccessDeniedException;
import com.hengshucredit.rule.server.auth.ProjectAuthContext;
import com.hengshucredit.rule.server.upload.UploadSecurity;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/** 项目和个人收件目录使用同一远程连接，路径按真实身份限定。 */
@Service
public class EngineSftpFiles {
    private final DefaultSftpClient client;
    private final ConsoleProjectAccess access;
    private final EngineSftpAccounts accounts;

    /**
     * 复用服务连接，同时按控制台账户或调用凭据核验收件区。
     *
     * @param client 持有服务账户的默认文件客户端
     * @param access 控制台项目权限服务
     * @param accounts SFTP账户与权限查询服务
     */
    public EngineSftpFiles(DefaultSftpClient client, ConsoleProjectAccess access, EngineSftpAccounts accounts) {
        this.client = client;
        this.access = access;
        this.accounts = accounts;
    }

    /**
     * 检查执行项目与上传账户目录，控制台读取还需核对本人身份及项目下载权限。
     *
     * @param project 登录或执行所属项目主键
     * @param path 包含上传账户目录的项目内路径
     * @return 授权项目下经过校验的相对路径
     */
    public String projectPath(Long project, String path) {
        if (project == null || project <= 0) throw new IllegalArgumentException("读取项目 SFTP 文件需要确定执行项目");
        String relative = DefaultSftpClient.relative(path);
        int slash = relative.indexOf('/');
        if (slash < 0 || !relative.substring(0,slash).matches("u[1-9][0-9]{0,17}")) throw new IllegalArgumentException("请提供带上传账户的项目文件路径");
        var scope = access == null ? null : access.current();
        if (scope != null) access.requirePermission("builtin-sftp:download", project);
        if (scope != null && (!scope.allowsProject(project) || scope.userId() == null || !relative.startsWith("u" + scope.userId() + "/")))
            throw new com.hengshucredit.rule.server.security.ConsoleAccessDeniedException("仅可读取本人在授权项目中的文件");
        return relative;
    }

    /**
     * 从指定项目下的上传者目录读取非空文件，上限 10 MiB。
     *
     * @param project 登录或执行所属项目主键
     * @param path 包含上传账户目录的项目内路径
     * @return 完整的文件字节
     */
    public byte[] readProject(Long project, String path) {
        return client.read("/projects/" + project + "/" + projectPath(project,path), 10L << 20);
    }

    /**
     * 仅从可信执行身份获取有效凭据，按 SSH 客户端所见根目录解析路径。
     *
     * @param auth 可信执行上下文中的鉴权身份
     * @param relative 相对于凭据收件目录的路径
     * @return 受项目或机构凭据约束的完整远端路径
     */
    public String credentialPath(ProjectAuthContext auth, String relative) {
        if (auth == null || auth.getAuthId() == null || auth.getAuthId() <= 0)
            throw new ConsoleAccessDeniedException("读取鉴权收件目录需要有效的调用身份");
        Long project = auth.isInstitutionAccess() ? null : auth.getProjectId();
        var credential = accounts.activeCredential(auth.getAuthId(), project, auth.getInstitutionId());
        if (credential == null) throw new ConsoleAccessDeniedException("此凭据的 SFTP 收件目录未启用");
        return "/" + credential.directory() + "/" + DefaultSftpClient.relative(relative);
    }

    /**
     * 从当前凭据独占目录读取文件，上限 10 MiB。
     *
     * @param auth 可信执行上下文中的鉴权身份
     * @param relative 相对于凭据收件目录的路径
     * @return 与鉴权身份匹配的文件内容
     */
    public byte[] readCredential(ProjectAuthContext auth, String relative) {
        return client.read(credentialPath(auth, relative), 10L << 20);
    }

    /**
     * 在直接上传与个人收件区中选择唯一来源，个人目录由当前控制台账户确定。
     *
     * @param uploaded 可选的表单上传文件
     * @param address 可选的个人SFTP路径
     * @return 可交给统一上传扫描流程的文件
     */
    public MultipartFile input(MultipartFile uploaded, String address) {
        if (address == null || address.isBlank()) {
            if (uploaded == null) throw new IllegalArgumentException("请选择文件或填写个人 SFTP 文件路径");
            return uploaded;
        }
        if (uploaded != null) throw new IllegalArgumentException("请选择一种文件来源");
        var scope = access.current();
        if (scope == null || scope.userId() == null) throw new IllegalArgumentException("需要已登录的控制台账户");
        access.requirePermission("builtin-sftp:download",null);
        String path = "/private/u" + scope.userId() + "/" + DefaultSftpClient.relative(address);
        return new InboxFile(client, path, client.size(path));
    }

    /**
     * 将个人收件区的远端文件适配为按需读取的表单文件。
     *
     * @param client 持有服务账户的默认文件客户端
     * @param path 个人收件区的完整远端路径
     * @param size 读取属性时的文件字节数
     */
    private record InboxFile(DefaultSftpClient client, String path, long size) implements MultipartFile {
        /**
         * 供表单接收器识别文件参数。
         *
         * @return 固定表单字段名 file
         */
        public String getName() { return "file"; }
        /**
         * 对外仅提供文件名，隐藏收件目录。
         *
         * @return 远端路径的最后一个片段
         */
        public String getOriginalFilename() { return path.substring(path.lastIndexOf('/') + 1); }
        /**
         * 避免依赖扩展名推测文件类型。
         *
         * @return 通用二进制媒体类型
         */
        public String getContentType() { return "application/octet-stream"; }
        /**
         * 上传校验前判断原件是否为空。
         *
         * @return 登记大小是否为零
         */
        public boolean isEmpty() { return getSize() == 0; }
        /**
         * 供上传流程检查文件限额。
         *
         * @return 登记的原件大小，单位字节
         */
        public long getSize() { return size; }
        /**
         * 延迟打开远端文件，调用方使用完毕后关闭通道。
         *
         * @return 绑定专属 SFTP 通道的输入流
         * @throws IOException 读取或传输SFTP文件失败
         */
        public InputStream getInputStream() throws IOException { return client.open(path); }
        /**
         * 需要完整字节时复用上传限长检查。
         *
         * @return 不超过 256 MiB 的文件字节
         * @throws IOException 读取或传输SFTP文件失败
         */
        public byte[] getBytes() throws IOException { return UploadSecurity.read(this, 268435456); }
        /**
         * 将远端内容复制到指定本地文件，目标存在时替换并在结束时关闭输入流。
         *
         * @param target 接收内容的本地目标文件
         * @throws IOException 读取或传输SFTP文件失败
         */
        public void transferTo(File target) throws IOException {
            try (var input = getInputStream()) { Files.copy(input, target.toPath(), StandardCopyOption.REPLACE_EXISTING); }
        }
    }
}
