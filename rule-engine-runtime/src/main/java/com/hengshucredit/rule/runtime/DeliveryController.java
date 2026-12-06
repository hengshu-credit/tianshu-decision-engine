package com.hengshucredit.rule.runtime;

import com.hengshucredit.rule.client.delivery.ReliableRuleDelivery;
import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.model.PlatformCode;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@Profile("delivery")
@RestController
@RequestMapping("/api/rule/orders")
class DeliveryController {
    private final ReliableRuleDelivery delivery;
    private final RuntimeAccess access;

    DeliveryController(ReliableRuleDelivery delivery, Environment env) {
        this.delivery = delivery;
        access = new RuntimeAccess(env);
    }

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

    @GetMapping("/{orderKey}")
    ApiResponse<?> get(@PathVariable String orderKey, @RequestHeader(value = "Authorization", defaultValue = "") String header) {
        access.authenticate(header);
        var receipt = delivery.get(orderKey);
        access.authorize(receipt.ruleCode());
        return ApiResponse.ok(receipt);
    }

    private ResponseEntity<?> response(PlatformCode code, String detail, ReliableRuleDelivery.Receipt receipt) {
        return ResponseEntity.status(code.httpStatus()).body(ApiResponse.fail(code, detail, receipt));
    }
}
