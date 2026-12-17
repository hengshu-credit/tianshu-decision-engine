package com.hengshucredit.rule.server.publish;

import com.hengshucredit.rule.model.dto.RulePushMessage;
import com.hengshucredit.rule.model.entity.RuleFunction;
import com.hengshucredit.rule.model.entity.RuleProject;
import com.hengshucredit.rule.server.service.RuleFunctionService;
import com.hengshucredit.rule.server.service.RuleProjectService;
import org.springframework.stereotype.Service;
import java.util.UUID;

import jakarta.annotation.Resource;

/**
 * 为函数变更构建带去重标识和实际项目归属的推送消息，供审批写入完成后发布。
 */
@Service
public class RuleFunctionPushService {

    @Resource
    private RuleProjectService projectService;

    @Resource
    private RulePushService pushService;

    /**
     * 准备包含完整实现与参数声明的函数变更消息，分配去重标识并检查项目归属。
     *
     * @param function 发生变更的函数定义
     * @param action 函数更新或移除动作
     * @return 可供发布的函数推送
     */
    public RulePushMessage prepare(RuleFunction function, String action) {
        if (function == null) {
            throw new IllegalArgumentException("函数不能为空");
        }
        RulePushMessage message = new RulePushMessage();
        message.setOperationId(UUID.randomUUID().toString());
        message.setAction(action);
        message.setFuncCode(function.getFuncCode());
        message.setFuncName(function.getFuncName());
        message.setFuncImplType(function.getImplType());
        message.setFuncImplScript(function.getImplScript());
        message.setFuncImplClass(function.getImplClass());
        message.setFuncImplMethod(function.getImplMethod());
        message.setFuncImplBeanName(function.getImplBeanName());
        message.setFuncParamsJson(function.getParamsJson());
        message.setPublishTime(System.currentTimeMillis());
        populateScope(function, message);
        return message;
    }

    /**
     * 将已核对项目范围的函数变更交给统一推送服务。
     *
     * @param message 待发送的函数通知
     */
    public void push(RulePushMessage message) {
        pushService.push(message);
    }

    /**
     * 全局函数清除项目路由，项目函数从真实项目记录读取订阅编码。
     *
     * @param function 提供作用域和项目 ID 的函数定义
     * @param message 接收作用域与项目编码的消息
     */
    private void populateScope(RuleFunction function,
                               RulePushMessage message) {
        if (RuleFunctionService.SCOPE_GLOBAL.equals(function.getScope())) {
            message.setScope(RuleFunctionService.SCOPE_GLOBAL);
            message.setProjectCode(null);
            return;
        }
        if (function.getScope() != null && !function.getScope().isEmpty()
                && !RuleFunctionService.SCOPE_PROJECT.equals(
                function.getScope())) {
            throw new IllegalArgumentException(
                    "函数作用域无效: " + function.getScope());
        }
        if (function.getProjectId() == null || function.getProjectId() <= 0) {
            throw new IllegalArgumentException("项目函数必须关联有效项目");
        }
        RuleProject project = projectService.getById(function.getProjectId());
        if (project == null || project.getProjectCode() == null
                || project.getProjectCode().trim().isEmpty()) {
            throw new IllegalArgumentException(
                    "项目函数所属项目不存在: " + function.getProjectId());
        }
        message.setScope(RuleFunctionService.SCOPE_PROJECT);
        message.setProjectCode(project.getProjectCode());
    }
}
