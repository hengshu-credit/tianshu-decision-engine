package com.hengshucredit.rule.server.billing;

import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.server.billing.BillingRecordQuery.Filter;
import com.hengshucredit.rule.server.billing.BillingRecordQuery.Page;
import com.hengshucredit.rule.server.billing.BillingRecordQuery.View;
import com.hengshucredit.rule.server.security.RequirePermission;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/rule/billing/control")
public class BillingRecordController {
    private final BillingRecordQuery records;

    public BillingRecordController(BillingRecordQuery records) {
        this.records = records;
    }

    @GetMapping("/orders")
    @RequirePermission("billing:view")
    public ApiResponse<Page> orders(@ModelAttribute Filter filter,
                                    @RequestParam(defaultValue = "1") int pageNum,
                                    @RequestParam(defaultValue = "10") int pageSize) {
        return ApiResponse.ok(records.page(View.ORDERS, filter, pageNum, pageSize));
    }

    @GetMapping("/wallets")
    @RequirePermission("billing:view")
    public ApiResponse<Page> wallets(@ModelAttribute Filter filter,
                                     @RequestParam(defaultValue = "1") int pageNum,
                                     @RequestParam(defaultValue = "10") int pageSize) {
        return ApiResponse.ok(records.page(View.WALLETS, filter, pageNum, pageSize));
    }

    @GetMapping("/entries")
    @RequirePermission("billing:view")
    public ApiResponse<Page> entries(@ModelAttribute Filter filter,
                                     @RequestParam(defaultValue = "1") int pageNum,
                                     @RequestParam(defaultValue = "10") int pageSize) {
        return ApiResponse.ok(records.page(View.ENTRIES, filter, pageNum, pageSize));
    }

    @GetMapping("/alerts")
    @RequirePermission("billing:view")
    public ApiResponse<Page> alerts(@ModelAttribute Filter filter,
                                    @RequestParam(defaultValue = "1") int pageNum,
                                    @RequestParam(defaultValue = "10") int pageSize) {
        return ApiResponse.ok(records.page(View.ALERTS, filter, pageNum, pageSize));
    }
}
