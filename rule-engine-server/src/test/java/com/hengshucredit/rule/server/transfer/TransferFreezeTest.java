package com.hengshucredit.rule.server.transfer;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.hengshucredit.rule.model.entity.GovernedResource;
import com.hengshucredit.rule.model.entity.GovernedResourceVersion;
import com.hengshucredit.rule.model.entity.RuleVersionBinding;
import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.hengshucredit.rule.server.artifact.Sha256Digests;
import com.hengshucredit.rule.server.mapper.GovernedResourceMapper;
import com.hengshucredit.rule.server.mapper.GovernedResourceVersionMapper;
import com.hengshucredit.rule.server.security.ConsoleResourceAccess;
import com.hengshucredit.rule.server.service.RuleVersionBindingService;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.Before;
import org.junit.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Proxy;
import java.util.*;

import static org.junit.Assert.*;

public class TransferFreezeTest {
    private final TransferFreeze service = new TransferFreeze();
    private final Map<Long,GovernedResourceVersion> versions = new HashMap<>();
    private final Map<TransferKey,GovernedResource> owners = new HashMap<>();

    private GovernedResourceVersion snapshot(String type, long id, int business, long snapshot) {
        var v = new GovernedResourceVersion();
        v.setId(snapshot);
        v.setResourceId(id);
        v.setResourceType(type);
        v.setBusinessVersion(business);
        v.setVersionNo(business+2);
        v.setEffectiveStatus("ACTIVE");
        v.setSnapshotJson(CanonicalJson.write(Map.of("id",id,"value",business)));
        v.setSnapshotDigest(Sha256Digests.text(v.getSnapshotJson()));
        versions.put(snapshot,v);
        var owner = new GovernedResource();
        owner.setEffectiveVersionId(snapshot);
        owners.put(TransferKey.parse(type+":"+id),owner);
        return v;
    }

    @Before public void setup() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(),"freeze"), GovernedResource.class);
        ReflectionTestUtils.setField(service,"owners",Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{GovernedResourceMapper.class},(p,m,a)->{
                    var q = (com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<?>)a[0];
                    q.getSqlSegment();
                    var values=q.getParamNameValuePairs().values();
                    return owners.entrySet().stream().filter(e -> values.contains(e.getKey().type().name())
                            && values.contains(e.getKey().id())).map(Map.Entry::getValue).findFirst().orElse(null);
                }));
        ReflectionTestUtils.setField(service,"versions",Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{GovernedResourceVersionMapper.class},(p,m,a)->versions.get(a[0])));
        ReflectionTestUtils.setField(service,"access",new ConsoleResourceAccess(null,null,null) {
            @Override public void requireExport(String type,Long id) {
                if (!owners.containsKey(TransferKey.parse(type+":"+id))) throw new IllegalArgumentException("missing");
            }
        });
        ReflectionTestUtils.setField(service,"rules",new RuleVersionBindingService() {
            @Override public RuleVersionBinding requireBusinessVersion(Long id,Integer number) {
                assertEquals(Long.valueOf(9),id);
                assertEquals(Integer.valueOf(2),number);
                var binding = new RuleVersionBinding();
                binding.setId(204L);
                return binding;
            }
        });
    }

    @Test public void zipKeepsHistoricalSnapshotAndSelectionWithoutExposingItToTheTargetDraft() {
        var old = snapshot("VARIABLE",27,1,801);
        snapshot("VARIABLE",27,4,830);
        var key = TransferKey.parse("VARIABLE:27");
        var graph = service.graph();
        var selected = graph.resolve(key,new TransferRootRequest("VARIABLE",27L,"FIXED",801L),null);
        assertEquals(old.getId(),selected.getId());
        var config=CanonicalJson.readMap(selected.getSnapshotJson());
        graph.stamp(key,config,true);
        var row = new TransferBundle.Resource(key.value(),config,List.of(),List.of());
        var codec = new TransferBundleCodec();
        var unpacked = codec.decode(codec.encode(new TransferBundle(List.of(key.value()),List.of(row),List.of()))).bundle();
        var actual=unpacked.resources().get(0).configuration();
        var preview=new HashMap<String,Object>();
        TransferFreeze.describe(actual,preview);
        assertEquals("FIXED",preview.get("sourceVersionMode"));
        assertEquals(801L,Long.parseLong(preview.get("sourceSnapshotId").toString()));
        assertEquals(old.getSnapshotDigest(),preview.get("sourceDigest"));
        TransferFreeze.strip(actual);
        assertEquals(CanonicalJson.readMap(old.getSnapshotJson()),actual);
        assertThrows(IllegalArgumentException.class,()->TransferFreeze.validate(unpacked));
    }

    @Test public void exactScriptReadsKeepWritesAndLiteralsAndPinRuleCalls() {
        snapshot("VARIABLE",13,2,177);
        snapshot("VARIABLE",15,3,183);
        snapshot("RULE",9,2,205);
        var model = new LinkedHashMap<String,Object>();
        model.put("scriptVarRefs",List.of(Map.of("refCode","amount","refType","VARIABLE","varId",13),
                Map.of("refCode","rate","refType","CONSTANT","varId",15)));
        model.put("script","// rate\namount = rate * 3; executeRuleById('9'); return 'rate';");
        service.graph().freeze(model,"modelJson","/content/modelJson");
        assertEquals("// rate\namount = resourceVersionValue('CONSTANT','15','BUSINESS_VERSION:183','') * 3; executeRuleVersionById('9', '204'); return 'rate';",model.get("script"));
        var refs=TransferVersionReferences.scan(model);
        assertEquals(2,refs.size());
        assertEquals(Long.valueOf(183),refs.get(0).versionId());
        assertEquals("RULE_BINDING",refs.get(1).versionSource());
        assertEquals(Long.valueOf(204),refs.get(1).versionId());
    }

    @Test public void historicalAndCurrentVersionsOfOneOwnerReceiveDistinctPackageKeys() {
        var old = snapshot("VARIABLE",29,1,901);
        var current = snapshot("VARIABLE",29,2,902);
        var graph = service.graph();
        var key = TransferKey.parse("VARIABLE:29");
        graph.resolve(key,null,current);
        var ref = new LinkedHashMap<String,Object>(Map.of("refType","VARIABLE","ownerId",29,
                "sourceGovernedSnapshotId",901,"versionSource","BUSINESS_VERSION"));
        var queue = new ArrayDeque<TransferKey>();
        graph.enqueue(ref,queue,true);
        graph.enqueue(ref,queue,true);
        assertEquals(1,queue.size());
        assertNotEquals(key,queue.getFirst());
        assertEquals(key,graph.original(queue.getFirst()));
        assertEquals(old,graph.selected(queue.getFirst()));
        assertEquals(current,graph.selected(key));
        assertEquals(queue.getFirst().value(),ref.get("packedResourceKey"));
    }

    @Test public void staticFunctionsAndDottedReadsArePinnedByTheirRecordedIds() {
        snapshot("FUNCTION",7,1,705);
        snapshot("MODEL",24,1,723);
        ReflectionTestUtils.setField(service,"outputs",Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{com.hengshucredit.rule.server.mapper.RuleModelOutputFieldMapper.class},(p,m,args)->{
                    assertEquals(43L,args[0]);
                    var field=new com.hengshucredit.rule.model.entity.RuleModelOutputField();
                    field.setModelId(24L);
                    return field;
                }));
        var model=new LinkedHashMap<String,Object>();
        model.put("scriptVarRefs",List.of(Map.of("refCode","scale","refType","FUNCTION","varId",7),
                Map.of("refCode","m.score","refType","MODEL_OUTPUT","varId",43)));
        model.put("script","return scale(m.score) + invokeFunctionById('7', 2);");
        service.graph().freeze(model,"modelJson","/content/modelJson");
        assertEquals("return invokeFunctionVersionById('7','BUSINESS_VERSION:705',resourceVersionValue('MODEL_OUTPUT','43','BUSINESS_VERSION:723','')) + invokeFunctionVersionById('7', 'BUSINESS_VERSION:705', 2);",model.get("script"));
        assertEquals(3,TransferVersionReferences.scan(model).size());
    }

    @Test public void stringOperandsKeepTheirModelFieldMirrorAndOriginalValuesAreLocal() {
        var ref=Map.of("kind","REFERENCE","refType","DATA_OBJECT","versionMode","FIXED",
                "versionSource","BUSINESS_VERSION","versionId",80,"refId",37);
        var input=Map.of("varId",37,"sourceOperand",CanonicalJson.write(ref));
        var output=Map.of("varId",37,"targetOperand",CanonicalJson.write(ref));
        var refs=TransferVersionReferences.scan(Map.of("inputFields",List.of(input),"outputFields",List.of(output)));
        assertEquals(2,refs.size());
        assertEquals(Set.of("/inputFields/0/varId","/outputFields/0/varId"),
                refs.stream().flatMap(r->r.aliases().stream()).collect(java.util.stream.Collectors.toSet()));
        var transform=CanonicalJson.write(Map.of("kind","FUNCTION","functionId",7,"args",List.of(
                Map.of("kind","REFERENCE","refType","MODEL_OUTPUT","refId",67))));
        var model=CanonicalJson.readMap(CanonicalJson.write(Map.of("outputFields",List.of(
                Map.of("id",67,"fieldName","score","transformOperand",transform)))));
        var graph=service.graph();
        snapshot("FUNCTION",7,1,701);
        var key=TransferKey.parse("MODEL:9");
        graph.resolve(key,null,snapshot("MODEL",9,1,702));
        graph.stamp(key,model,false);
        graph.freeze(model,"MODEL","");
        var scanned=TransferVersionReferences.scan(model);
        assertEquals(1,scanned.size());
        assertEquals("FUNCTION",scanned.get(0).refType());
        TransferModelFields.prepare(model,null);
        String json=TransferJsonPath.read(model,"/outputFields/0/transformOperand").toString();
        assertEquals(-1L,((Number)TransferJsonPath.read(CanonicalJson.readMap(json),"/args/0/refId")).longValue());
        var target=com.hengshucredit.rule.server.service.ModelLocalOutputs.rebind(json,Map.of(-1L,604L));
        assertEquals(604L,((Number)TransferJsonPath.read(CanonicalJson.readMap(target),"/args/0/refId")).longValue());
    }

    @Test public void onlyExecutableDefaultsArePinnedAndSourceSelectionsRemainDistinct() {
        snapshot("VARIABLE",24,1,770);
        snapshot("EXTERNAL_API",5,1,769);
        snapshot("FIELD_VALIDATION",8,1,761);
        var ref=Map.of("kind","REFERENCE","refType","VARIABLE","refId",24);
        var api = Map.of("requestFields",List.of(Map.of("id","age","location","BODY","path","age","defaultValue",ref)));
        var config=CanonicalJson.readMap(CanonicalJson.write(Map.of("executionConfig",CanonicalJson.write(api),
                "defaultValue",ref,"sourceConfig",CanonicalJson.write(Map.of("apiConfigId",5)),"validationRuleIds",List.of(8))));
        service.graph().freeze(config,"VARIABLE","");
        var refs=TransferVersionReferences.scan(config);
        assertEquals(Set.of(770L,769L,761L),refs.stream().map(TransferVersionReferences.Reference::versionId).collect(java.util.stream.Collectors.toSet()));
        assertFalse(((Map<?,?>)config.get("defaultValue")).containsKey("versionMode"));
        assertEquals(3,refs.size());
    }

    @Test public void frozenActionsKeepAssignableTargetsAndPinTheirCalls() {
        snapshot("FUNCTION",5,2,805);
        snapshot("EXTERNAL_API",6,3,806);
        var flow=CanonicalJson.readMap("""
                {"nodes":[{"id":"start","type":"start"},{"id":"task","type":"task","actionData":[
                {"type":"assign","targetOperand":{"kind":"REFERENCE","refType":"VARIABLE","refId":7,"code":"oldName"},
                "valueOperand":{"kind":"LITERAL","valueType":"NUMBER","value":"17"}}
                ]},{"id":"end","type":"end"}],"edges":[{"source":"start","target":"task"},{"source":"task","target":"end"}]}
                """);
        var graph=service.graph();
        graph.freeze(flow,"modelJson","/content/modelJson");
        var compiler=new com.hengshucredit.rule.core.compiler.DecisionFlowCompiler();
        var context=new com.hengshucredit.rule.core.compiler.VarContext(Map.of(),Map.of(),Map.of("VARIABLE:7","target"));
        var compiled=compiler.compile(CanonicalJson.write(flow),context);
        assertTrue(compiled.getErrorMessage(),compiled.isSuccess());
        var result=new com.hengshucredit.rule.core.engine.QLExpressEngine().execute(compiled.getCompiledScript(),new HashMap<>());
        assertTrue(result.getErrorMessage(),result.isSuccess());
        assertEquals(17,((Number)((Map<?,?>)result.getResult()).get("target")).intValue());
        var legacy=CanonicalJson.readMap("""
                {"type":"assign","_targetVarId":7,"target":"target","value":"17"}
                """);
        graph.freeze(legacy,"actionData","/content/modelJson/actions");
        assertFalse(legacy.containsKey("targetOperand"));
        var calls=com.alibaba.fastjson.JSON.parseArray("""
                [{"type":"func-call","functionId":5,"functionCode":"check","args":[]},{"type":"api-call","apiId":6}]
                """);
        graph.freeze(calls,"actionData","/content/modelJson/actions");
        var script=com.hengshucredit.rule.core.compiler.ActionDataCompiler.compile(calls,context);
        assertTrue(script,script.contains("invokeFunctionVersionById") && script.contains("BUSINESS_VERSION:805"));
        assertTrue(script,script.contains("resourceVersionValue") && script.contains("BUSINESS_VERSION:806"));
        assertEquals(Set.of("/0/functionId","/1/apiId"),TransferVersionReferences.scan(calls).stream()
                .flatMap(r->r.aliases().stream()).collect(java.util.stream.Collectors.toSet()));
        calls.getJSONObject(0).put("functionId",42);
        assertThrows(IllegalArgumentException.class,()->com.hengshucredit.rule.core.compiler.ActionDataCompiler.compile(calls,context));
    }

    @Test public void earlierReplacementsPreserveTheDeclaredPolicyOfLaterCalls() {
        snapshot("FUNCTION",7,2,77);
        snapshot("VARIABLE",3,1,80);
        var model=CanonicalJson.readMap(CanonicalJson.write(Map.of(
                "script","return scale(age) + invokeFunctionVersionById('7','BUSINESS_VERSION:98',age);",
                "scriptVarRefs",List.of(Map.of("refCode","scale","refType","FUNCTION","varId",7),
                        Map.of("refCode","age","refType","VARIABLE","varId",3)))));
        var graph=service.graph();
        graph.markOriginalPins(model);
        graph.freeze(model,"modelJson","");
        var refs=TransferVersionReferences.scan(model);
        assertEquals(4,refs.size());
        for (var ref : refs) assertEquals(ref.versionId()==98L,graph.wasFixed(ref.path()));
    }

    @Test public void activationIsSeparateAndOnlyUsesTheApprovedTargets() {
        var choice = Map.of("key","RULE:2","latestRequested",true,"targetId",16,
                "resourceType","RULE","productionVersion",7,"productionSnapshotId",60);
        var result = new LinkedHashMap<String,Object>();
        result.put("resources",List.of(Map.of("sourceKey","RULE:2","targetId",16,"businessVersion",9,"appliedSnapshotId",72),
                Map.of("sourceKey","VARIABLE:4","targetId",22,"businessVersion",8,"appliedSnapshotId",84)));
        TransferProduction.prepare(List.of(choice),result);
        var production=(Map<?,?>)result.get("production");
        assertEquals("PENDING",production.get("state"));
        var items=(List<?>)production.get("items");
        assertEquals(1,items.size());
        var item=(Map<?,?>)items.get(0);
        assertEquals(60L,item.get("previousSnapshotId"));
        assertEquals(72L,item.get("snapshotId"));
        assertThrows(IllegalStateException.class,()->TransferProduction.nextState("PENDING","activate"));
        assertEquals("VERIFIED",TransferProduction.nextState("PENDING","verify"));
        assertEquals("ACTIVE",TransferProduction.nextState("VERIFIED","activate"));
        assertEquals("ROLLED_BACK",TransferProduction.nextState("ACTIVE","rollback"));
        assertThrows(IllegalStateException.class,()->TransferProduction.nextState("ROLLED_BACK","rollback"));
    }

    @Test public void latestFlagIsNeverAnOverwriteGrant() {
        var options=new TransferImportOptions(2L,"PROJECT","REUSE","REUSE","",false,null,null,Map.of());
        var item=new TransferBundle.Resource("RULE:7",Map.of(),List.of(),List.of());
        for (String action:List.of("NEW_VERSION","OVERWRITE","OVERWRITE_FIXED")) {
            var choice=new TransferImportDecisions.Row("",item.key(),8L,"R","r",1,true,action,"PUBLISH",75L,null,null,null,null);
            var selected=options.reviewedMember("",new TransferImportDecisions(Map.of(),null,List.of(choice)));
            if ("NEW_VERSION".equals(action)) {
                selected.requireIsolatedImport();
                assertTrue(selected.fixedImport(item));
                assertEquals("NEW_FIXED",selected.normalizedResourceActions().get(item.key()));
                assertFalse(selected.overwritesFixed(item.key(),false));
            } else assertThrows(IllegalArgumentException.class,selected::requireIsolatedImport);
        }
    }
}
