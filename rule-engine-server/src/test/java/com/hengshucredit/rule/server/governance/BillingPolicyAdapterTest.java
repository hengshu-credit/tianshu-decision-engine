package com.hengshucredit.rule.server.governance;

import com.alibaba.fastjson.JSON;
import com.hengshucredit.rule.server.service.HttpExecutionReceipts;
import org.junit.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.Map;

import static org.junit.Assert.*;

public class BillingPolicyAdapterTest {
    @Test public void accountSupportsNoMailOrDistinctApprovedToAndCc() {
        BillingPolicyAdapter.validateRecipients(JSON.parseObject("{}"));
        BillingPolicyAdapter.validateRecipients(JSON.parseObject("""
                {"recipients":["finance@example.org"],"cc":["accounting@example.org","audit@example.org"]}
                """));
        assertThrows(IllegalArgumentException.class, () -> BillingPolicyAdapter.validateRecipients(
                JSON.parseObject("{\"cc\":[\"audit@example.org\"]}")));
        assertThrows(IllegalArgumentException.class, () -> BillingPolicyAdapter.validateRecipients(JSON.parseObject("""
                {"recipients":["finance@example.org"],"cc":["经理 <Finance@example.org>"]}
                """)));
    }

    @Test public void changedBusinessRequestNumberConflictsWithoutChangingLegacyReceiptDigests() {
        var original = RequestContextHolder.getRequestAttributes();
        var request = new MockHttpServletRequest();
        try {
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
            var input = Map.of("input","value");
            assertEquals(HttpExecutionReceipts.digest(input), HttpExecutionReceipts.requestDigest(input));
            request.addHeader("X-Billing-Request-No","order-1");
            String digest = HttpExecutionReceipts.requestDigest(input);
            assertEquals(digest, HttpExecutionReceipts.requestDigest(input));
            request.removeHeader("X-Billing-Request-No");
            request.addHeader("X-Billing-Request-No","order-2");
            assertNotEquals(digest,HttpExecutionReceipts.requestDigest(input));
        } finally {
            RequestContextHolder.setRequestAttributes(original);
        }
    }
}
