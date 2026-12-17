package com.hengshucredit.rule.model.security;

import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;

import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.function.UnaryOperator;

/** 每个 SqlSessionFactory 注册自己的加解密实例，密钥不进入共享 model 或静态状态。 */
public class EncryptedCredentialTypeHandler extends BaseTypeHandler<String> {
    /** 当前会话工厂提供的写入转换，将非空凭据转换为列存储值。 */
    private final UnaryOperator<String> encrypt;
    /** 读取非空列时用于还原凭据的转换。 */
    private final UnaryOperator<String> decrypt;

    /** 为框架保留无参构造。未注册专用实例时读写非空凭据将抛出异常，防止直接写入明文。 */
    public EncryptedCredentialTypeHandler() {
        this(value -> { throw new IllegalStateException("凭据加密器未配置"); },
                value -> { throw new IllegalStateException("凭据解密器未配置"); });
    }

    /**
     * 为一个 MyBatis 会话工厂绑定成对的凭据转换函数，仅在标注此处理器的列上使用。
     *
     * @param encrypt 把待写入的原文转换为密文
     * @param decrypt 从数据库密文还原原文
     */
    public EncryptedCredentialTypeHandler(UnaryOperator<String> encrypt, UnaryOperator<String> decrypt) {
        this.encrypt = encrypt;
        this.decrypt = decrypt;
    }

    /**
     * 加密非空凭据后绑定到预编译语句，由调用方执行语句。
     *
     * @param statement 正在填充参数的 JDBC 语句
     * @param index 从 1 开始的参数位置
     * @param value 准备持久化的非空凭据
     * @param type MyBatis 提供的 JDBC 类型，本处理器固定按字符串写入
     * @throws SQLException JDBC 无法绑定参数
     */
    @Override public void setNonNullParameter(PreparedStatement statement, int index, String value, JdbcType type) throws SQLException {
        statement.setString(index, encrypt.apply(value));
    }
    /**
     * 按列名取出查询结果，并对非空值解密。
     *
     * @param result 已定位到当前行的查询结果
     * @param column 凭据列的名称或别名
     * @return 还原后的凭据，SQL NULL 对应 null
     * @throws SQLException 无法读取指定列
     */
    @Override public String getNullableResult(ResultSet result, String column) throws SQLException { return decode(result.getString(column)); }
    /**
     * 按列序号读取当前行，保留数据库空值。
     *
     * @param result 已定位到当前行的查询结果
     * @param column 从 1 开始的列序号
     * @return 解密后的凭据或 null
     * @throws SQLException 无法读取指定列
     */
    @Override public String getNullableResult(ResultSet result, int column) throws SQLException { return decode(result.getString(column)); }
    /**
     * 读取存储过程返回的凭据并解密。
     *
     * @param statement 已执行的存储过程语句
     * @param column 从 1 开始的输出参数位置
     * @return 输出参数原文或 null
     * @throws SQLException 无法读取输出参数
     */
    @Override public String getNullableResult(CallableStatement statement, int column) throws SQLException { return decode(statement.getString(column)); }
    /**
     * 统一查询列与存储过程输出的空值处理。
     *
     * @param value 数据库返回的列值，可为空
     * @return 空值原样保留，非空值交给会话工厂的解密器还原
     */
    private String decode(String value) { return value == null ? null : decrypt.apply(value); }
}
