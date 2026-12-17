package com.hengshucredit.rule.server.ruletest;

import com.hengshucredit.rule.model.dto.RuleTestExecutionSource;
import org.junit.Test;
import java.util.*;
import static org.junit.Assert.*;

public class TestRunContractTest {
    private TestRunRequest request(Map<String,Object> row, boolean batch, String digest) {
        var source = new RuleTestExecutionSource();
        source.setSourceType("WORKSPACE");
        return new TestRunRequest("RULE", 7L, 3L, source, null, "PRODUCTION", batch, List.of(row), digest);
    }

    @Test public void approvalCoversExactInputsBatchAndFileWithoutMapOrderDependency() {
        var a = request(Map.of("name","甲","money",0),true,"a".repeat(64));
        var same = new LinkedHashMap<String,Object>();
        same.put("money",0);
        same.put("name","甲");
        String digest = TestRunCodec.digest(a);
        assertEquals(digest,TestRunCodec.digest(request(same,true,a.fileDigest())));
        assertNotEquals(digest,TestRunCodec.digest(request(same,true,"b".repeat(64))));
        assertNotEquals(digest,TestRunCodec.digest(request(same,false,a.fileDigest())));
        same.put("money",1);
        assertNotEquals(digest,TestRunCodec.digest(request(same,true,a.fileDigest())));
        same.put("money",null);
        assertNotEquals(digest,TestRunCodec.digest(request(same,true,a.fileDigest())));
    }

    @Test public void forbidsOverridesAndDuplicateIdsBeforeDispatch() {
        var data = new TestRunDataService();
        var schema = new com.hengshucredit.rule.model.dto.RuleTestSchema();
        for (var name : List.of("create_time","trace_id","__route_random")) {
            var row = new LinkedHashMap<String,Object>();
            row.put(name,null);
            assertThrows(IllegalArgumentException.class, () -> data.validate(request(row,false,null),schema));
        }
        for (String path : List.of("trace_id","create_time")) {
            var field = new com.hengshucredit.rule.model.dto.ResolvedField();
            field.setScriptName(path);
            field.setValueType("STRING");
            schema.getInputs().add(field);
        }
        var same = Map.<String,Object>of("trace_id","001","create_time","2026-11-17T10:00:00");
        var duplicate = new TestRunRequest("RULE", 7L,3L,null,null,"OFFLINE",true,List.of(same,same),null);
        assertTrue(assertThrows(IllegalArgumentException.class,()->data.validate(duplicate,schema)).getMessage().contains("重复"));
        var anotherBatch = new TestRunRequest("RULE",7L,3L,null,null,"OFFLINE",true,List.of(same),null);
        data.validate(anotherBatch,schema);
        data.validate(anotherBatch,schema);
    }
}
