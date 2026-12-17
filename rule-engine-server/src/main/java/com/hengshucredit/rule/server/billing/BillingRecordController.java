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

/** 处理客户计费明细相关的HTTP请求，接口统一以 {@code /api/rule/billing/control} 为前缀。 */
@RestController
@RequestMapping("/api/rule/billing/control")
public class BillingRecordController {
    private final BillingRecordQuery records;

    /**
     * 初始化计费明细的运行参数。
     *
     * @param records 记录
     */
    public BillingRecordController(BillingRecordQuery records) {
        this.records = records;
    }

    /**
     * 分页查询当前访问范围内的客户计费订单。通过 {@code GET /api/rule/billing/control/orders} 调用。
     *
     * @param filter 筛选条件
     * @param pageNum 查询参数，查询页码，默认 {@code 1}
     * @param pageSize 查询参数，每页返回的记录数，默认 {@code 10}
     * @return 分页结果
     */
    @GetMapping("/orders")
    @RequirePermission("billing:view")
    public ApiResponse<Page> orders(@ModelAttribute Filter filter,
                                    @RequestParam(defaultValue = "1") int pageNum,
                                    @RequestParam(defaultValue = "10") int pageSize) {
        return ApiResponse.ok(records.page(View.ORDERS, filter, pageNum, pageSize));
    }

    /**
     * 按账户查看通用资金和方案专款余额。通过 {@code GET /api/rule/billing/control/wallets} 调用。
     *
     * @param filter 筛选条件
     * @param pageNum 查询参数，查询页码，默认 {@code 1}
     * @param pageSize 查询参数，每页返回的记录数，默认 {@code 10}
     * @return 分页结果
     */
    @GetMapping("/wallets")
    @RequirePermission("billing:view")
    public ApiResponse<Page> wallets(@ModelAttribute Filter filter,
                                     @RequestParam(defaultValue = "1") int pageNum,
                                     @RequestParam(defaultValue = "10") int pageSize) {
        return ApiResponse.ok(records.page(View.WALLETS, filter, pageNum, pageSize));
    }

    /**
     * 查看指定条件下的资金变动流水。通过 {@code GET /api/rule/billing/control/entries} 调用。
     *
     * @param filter 筛选条件
     * @param pageNum 查询参数，查询页码，默认 {@code 1}
     * @param pageSize 查询参数，每页返回的记录数，默认 {@code 10}
     * @return 分页结果
     */
    @GetMapping("/entries")
    @RequirePermission("billing:view")
    public ApiResponse<Page> entries(@ModelAttribute Filter filter,
                                     @RequestParam(defaultValue = "1") int pageNum,
                                     @RequestParam(defaultValue = "10") int pageSize) {
        return ApiResponse.ok(records.page(View.ENTRIES, filter, pageNum, pageSize));
    }

    /**
     * 查询账户额度预警和计费异常。通过 {@code GET /api/rule/billing/control/alerts} 调用。
     *
     * @param filter 筛选条件
     * @param pageNum 查询参数，查询页码，默认 {@code 1}
     * @param pageSize 查询参数，每页返回的记录数，默认 {@code 10}
     * @return 分页结果
     */
    @GetMapping("/alerts")
    @RequirePermission("billing:view")
    public ApiResponse<Page> alerts(@ModelAttribute Filter filter,
                                    @RequestParam(defaultValue = "1") int pageNum,
                                    @RequestParam(defaultValue = "10") int pageSize) {
        return ApiResponse.ok(records.page(View.ALERTS, filter, pageNum, pageSize));
    }
}
