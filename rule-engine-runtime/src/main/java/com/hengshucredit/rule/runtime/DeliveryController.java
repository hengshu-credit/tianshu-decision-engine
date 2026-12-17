package com.hengshucredit.rule.runtime;

import com.hengshucredit.rule.client.delivery.ReliableRuleDelivery;
import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.model.PlatformCode;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 运行时订单受理与查询接口，核验接入令牌和规则范围后返回本机持久化回执。
 */
@Profile("delivery")
@RestController
@RequestMapping("/api/rule/orders")
class DeliveryController {
    private final ReliableRuleDelivery delivery;
    private final RuntimeAccess access;

    /**
     * 为订单提交和查询共用同一套运行时访问限制。
     *
     * @param delivery 负责持久受理和异步投递的客户端
     * @param env 提供下游接入令牌和规则范围的环境
     */
    DeliveryController(ReliableRuleDelivery delivery, Environment env) {
        this.delivery = delivery;
        access = new RuntimeAccess(env);
    }

    /**
     * 验证接入令牌和规则范围后持久受理订单。重复提交须沿用原订单号和请求内容。
     *
     * @param ruleCode 路径中保留原大小写的规则编码
     * @param key Idempotency-Key 请求头中的订单号
     * @param header 携带运行时接入令牌的 Bearer 请求头
     * @param body 待投递的原始请求体
     * @return 含订单回执的响应，区分成功、失败、待核对和处理中
     */
    @PostMapping("/{ruleCode}")
    ResponseEntity<?> submit(@PathVariable String ruleCode, @RequestHeader("Idempotency-Key") String key,
                             @RequestHeader(value = "Authorization", defaultValue = "") String header,
                             @RequestBody Map<String, Object> body) {
        access.authenticate(header);
        access.authorize(ruleCode);
        var receipt = delivery.submit(key, ruleCode, body);
        return switch (receipt.status()) {
            case "SUCCEEDED" -> ResponseEntity.ok(ApiResponse.ok(receipt));
            case "FAILED" -> response(PlatformCode.RESULT_ERROR, receipt.detail(), receipt);
            case "REVIEW" -> response(PlatformCode.EXECUTION_UNKNOWN, receipt.detail(), receipt);
            default -> response(PlatformCode.RESULT_PENDING, "订单已在客户端持久受理，可按原订单号查询", receipt);
        };
    }

    /**
     * 使用原订单号查询本地回执，并按回执中的规则编码检查访问权限。
     *
     * @param orderKey 提交时的幂等键
     * @param header 携带运行时接入令牌的 Bearer 请求头
     * @return 当前订单状态和已有执行结果
     */
    @GetMapping("/{orderKey}")
    ApiResponse<?> get(@PathVariable String orderKey, @RequestHeader(value = "Authorization", defaultValue = "") String header) {
        access.authenticate(header);
        var receipt = delivery.get(orderKey);
        access.authorize(receipt.ruleCode());
        return ApiResponse.ok(receipt);
    }

    /**
     * 将未成功完成的订单按平台状态封装，保留回执供调用方继续核对。
     *
     * @param code 决定 HTTP 状态的标准结果码
     * @param detail 订单失败原因或后续查询提示
     * @param receipt 本地记录的当前回执
     * @return 包含平台错误信息和回执的响应
     */
    private ResponseEntity<?> response(PlatformCode code, String detail, ReliableRuleDelivery.Receipt receipt) {
        return ResponseEntity.status(code.httpStatus()).body(ApiResponse.fail(code, detail, receipt));
    }
}
