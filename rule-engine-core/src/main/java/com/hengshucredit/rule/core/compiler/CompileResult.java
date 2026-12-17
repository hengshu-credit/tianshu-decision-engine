package com.hengshucredit.rule.core.compiler;

import lombok.Data;
import com.hengshucredit.rule.model.PlatformCode;
import com.hengshucredit.rule.model.PlatformOutcome;

/**
 * 模型转换的返回值，也是管理接口可识别的业务结果。先判断 success，再读取脚本或错误。
 * 这里没有发布状态，依赖、输入输出契约和回归用例由服务端预检处理。
 */
@Data
public class CompileResult implements PlatformOutcome {
    private boolean success;
    private String compiledScript;
    private String compiledType;
    private String errorMessage;
    private String errorPath;

    /**
     * 将诊断关联到原始模型，方便控制台定位到出错的配置项。
     *
     * @param error 说明原因的业务提示
     * @param path 模型中的位置，如 {@code $.script}，无法定位时可为空
     * @return 带路径的失败结果
     */
    public static CompileResult fail(String error, String path) {
        CompileResult result = fail(error);
        result.setErrorPath(path);
        return result;
    }

    /** {@return 编译成功或失败对应的平台码} */
    public String getCode() { return platformStatus().code(); }
    /** {@return 编译状态对应的固定提示} */
    public String getMessage() { return platformStatus().message(); }
    /** {@return 本次编译失败的原因，成功时为 null} */
    public String getDetail() { return platformDetail(); }
    /**
     * 将内部编译状态映射为管理接口可识别的状态。
     *
     * @return 成功时为 SUCCESS，失败时为 RULE_COMPILE_ERROR
     */
    @Override public PlatformCode platformStatus() {
        return success ? PlatformCode.SUCCESS : PlatformCode.RULE_COMPILE_ERROR;
    }
    /**
     * 供平台响应读取本次失败的具体原因。
     *
     * @return 编译错误详情，成功时为 null
     */
    @Override public String platformDetail() { return success ? null : errorMessage; }

    /**
     * 创建可交给下一阶段解析或执行的结果。
     *
     * @param script 生成的脚本文本
     * @param type 脚本类型，当前为 QLEXPRESS，区别于设计器的 TABLE、SCRIPT 等模型类型
     * @return 编译成功的结果，尚未执行
     */
    public static CompileResult ok(String script, String type) {
        CompileResult r = new CompileResult();
        r.setSuccess(true);
        r.setCompiledScript(script);
        r.setCompiledType(type);
        return r;
    }

    /**
     * 创建无法精确定位到字段的失败结果，保留具体错误供调用方展示。
     *
     * @param error 具体的编译诊断
     * @return 未设置 errorPath 的失败结果
     */
    public static CompileResult fail(String error) {
        CompileResult r = new CompileResult();
        r.setSuccess(false);
        r.setErrorMessage(error);
        return r;
    }
}
