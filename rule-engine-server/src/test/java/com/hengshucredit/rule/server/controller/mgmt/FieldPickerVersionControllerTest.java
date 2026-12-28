package com.hengshucredit.rule.server.controller.mgmt;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.hengshucredit.rule.core.engine.ResourceVersionCall;
import com.hengshucredit.rule.server.service.ResourceVersionService;
import org.junit.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

public class FieldPickerVersionControllerTest {
    @Test public void wholeObjectAndChildWithTheSameIdKeepDistinctVersionBindings() throws Exception {
        var controller = new FieldPickerVersionController();
        ReflectionTestUtils.setField(controller, "versions", new ResourceVersionService() {
            @Override public JSONObject snapshot(ResourceVersionCall call, Long projectId) {
                assertEquals("BUSINESS_VERSION", call.versionSource());
                assertEquals(Long.valueOf(81), call.versionId());
                assertEquals(Long.valueOf(10), call.refId());
                return JSON.parseObject("""
                        {"ownerId":10,"version":5,"displayVersion":2,"payload":{
                          "objectCode":"Application","objectLabel":"Request",
                          "fields":[{"id":10,"varCode":"amount","scriptName":"amount","varType":"NUMBER"}]}}
                        """);
            }
        });
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        for (String type : new String[]{"DATA_OBJECT_ROOT", "DATA_OBJECT", null}) {
            var request = get("/api/rule/dataobject/picker-version/81")
                    .param("refId", "10").param("versionSource", "BUSINESS_VERSION");
            if (type != null) request.param("refType", type);
            var data = JSON.parseObject(mvc.perform(request).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString()).getJSONObject("data");
            boolean root = "DATA_OBJECT_ROOT".equals(type);
            assertEquals(root ? "DATA_OBJECT_ROOT" : "DATA_OBJECT", data.getString("refType"));
            assertEquals(root ? "Application" : "Application.amount", data.getString("code"));
            assertEquals(root ? "OBJECT" : "NUMBER", data.getString("valueType"));
            assertEquals("10", data.getString("versionOwnerId"));
            assertEquals("81", data.getString("versionId"));
        }
        assertThrows(IllegalArgumentException.class, () -> controller.object(81L, 10L, "MODEL", "BUSINESS_VERSION"));
    }
}
