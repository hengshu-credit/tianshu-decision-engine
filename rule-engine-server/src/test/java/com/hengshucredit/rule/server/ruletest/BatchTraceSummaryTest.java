package com.hengshucredit.rule.server.ruletest;

import com.hengshucredit.rule.core.compiler.AdvancedCrossTableCompiler;
import com.hengshucredit.rule.core.compiler.AdvancedScorecardCompiler;
import com.hengshucredit.rule.core.compiler.DecisionFlowCompiler;
import com.hengshucredit.rule.core.compiler.DecisionTreeCompiler;
import com.hengshucredit.rule.core.compiler.RuleCompiler;
import com.hengshucredit.rule.core.compiler.ScorecardCompiler;
import com.hengshucredit.rule.core.engine.QLExpressEngine;
import com.hengshucredit.rule.model.dto.RuleResult;
import com.hengshucredit.rule.model.dto.RuleTraceFrame;
import org.junit.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class BatchTraceSummaryTest {
    private RuleTraceFrame frame(String type, Long id, Long revision, String site) {
        var frame = new RuleTraceFrame();
        frame.setRuleId(id);
        frame.setRevisionId(revision);
        frame.setModelType(type);
        frame.setStatus("SUCCESS");
        if (site != null) frame.getEvents().add(Map.of("type","CALL_SITE","site",site));
        return frame;
    }

    private RuleResult result(Object frame) {
        RuleResult result = new RuleResult();
        result.setSuccess(true);
        result.setTraces(List.of(frame));
        return result;
    }

    private Map<?, ?> first(Map<?, ?> tree) {
        return (Map<?, ?>) ((List<?>)tree.get("rootPaths")).get(0);
    }

    private List<?> children(Map<?, ?> node) { return (List<?>) node.get("children"); }

    private Map<?, ?> child(Map<?, ?> node, int index) { return (Map<?, ?>) children(node).get(index); }

    private long count(Map<?, ?> node, String field) { return ((Number)node.get(field)).longValue(); }

    private Map<?, ?> compiled(RuleCompiler compiler, String type, String design, int... amounts) {
        var code = compiler.compile(design);
        assertTrue(code.getErrorMessage(), code.isSuccess());
        var batch = new BatchTraceSummary();
        var engine = new QLExpressEngine();
        for (int amount : amounts) {
            var output = engine.execute(code.getCompiledScript(), new HashMap<>(Map.of("amount",amount)), true);
            assertTrue(output.getErrorMessage(), output.isSuccess());
            var frame = frame(type, 7L, 2L, null);
            frame.setModelJson(design);
            frame.setExpressionTrace(output.getTraces());
            output.setTraces(List.of(frame));
            batch.accept(output, type, null, Map.of());
        }
        var snapshot = batch.snapshot();
        assertFalse(snapshot.toString(),Boolean.TRUE.equals(snapshot.get("incomplete")));
        return first(snapshot);
    }

    private Map<?, ?> bySite(Map<?, ?> parent, String site) {
        return children(parent).stream().map(node -> (Map<?, ?>)node)
                .filter(node -> site.equals(node.get("site"))).findFirst()
                .orElseThrow(() -> new AssertionError("缺少路径 " + site + "，实际为 " + children(parent).stream()
                        .map(node -> ((Map<?, ?>)node).get("site")).toList()));
    }

    @Test public void compiledFlowMapsBranchesToActualTargetsAndCollapsesMergeGuard() {
        String model = """
                {"nodes":[{"id":"s","type":"start"},{"id":"check","name":"额度判断","type":"decision"},
                          {"id":"one","type":"task","name":"人工复核","qlExpressScript":"x=1;"},
                          {"id":"two","type":"task","name":"自动通过","qlExpressScript":"x=2;"},
                          {"id":"j","type":"join","name":"合并"},{"id":"end","type":"end","name":"完成"}],
                 "edges":[{"source":"s","target":"check"},
                          {"id":"fallback","source":"check","target":"one"},
                          {"id":"high","source":"check","target":"two","conditionExpression":"amount >= 10"},
                          {"source":"one","target":"j"},{"source":"two","target":"j"},
                          {"source":"j","target":"end"}]}
                """;
        var root = compiled(new DecisionFlowCompiler(),"FLOW",model,9,10,20);
        assertEquals(1,children(root).stream().filter(n -> "gate".equals(((Map<?, ?>)n).get("kind"))).count());
        var check = bySite(root,"check");
        assertEquals("额度判断",check.get("name"));
        assertEquals(3,count(check,"calls"));
        var high = bySite(check,"high");
        assertEquals("two",high.get("targetId"));
        assertEquals(2,count(high,"calls"));
        assertEquals("自动通过",bySite(high,"two").get("name"));
        assertEquals(1,count(bySite(check,"fallback"),"calls"));
        assertEquals(3,count(bySite(root,"j"),"calls"));
        assertEquals(3,count(bySite(root,"end"),"calls"));
        assertFalse(root.toString().contains("_tsDecisionMatched"));
        var code = new DecisionFlowCompiler().compile(model);
        var old = new BatchTraceSummary();
        old.accept(result(traced("FLOW",code.getCompiledScript(),12)),"FLOW",null,Map.of());
        assertEquals(1,children(first(old.snapshot())).stream()
                .filter(n -> "gate".equals(((Map<?, ?>)n).get("kind"))).count());
    }

    @Test public void compiledTreePreservesPriorityAndNestedDecisionPaths() {
        String model = """
                {"nodes":[{"id":"start","type":"start"},{"id":"d","type":"decision","name":"第一层"},
                          {"id":"d2","type":"decision","name":"第二层"},
                          {"id":"A","type":"end","name":"拒绝"},{"id":"B","type":"end","name":"人工"},
                          {"id":"C","type":"end","name":"降额"},{"id":"D","type":"end","name":"通过"}],
                 "edges":[{"source":"start","target":"d"},
                          {"source":"d","id":"low","target":"B","conditionExpression":"amount>3","priority":20},
                          {"source":"d","id":"high","target":"d2","conditionExpression":"amount>6","priority":10},
                          {"source":"d","id":"fallback","target":"A"},
                          {"source":"d2","id":"approve","target":"D","conditionExpression":"amount>9"},
                          {"source":"d2","id":"reduce","target":"C"}]}
                """;
        var gate = bySite(compiled(new DecisionTreeCompiler(),"TREE",model,2,4,7,10),"d");
        assertEquals(2,count(bySite(gate,"high"),"calls"));
        assertEquals(1,count(bySite(gate,"low"),"calls"));
        assertEquals(1,count(bySite(gate,"fallback"),"calls"));
        var inner = bySite(bySite(gate,"high"),"d2");
        assertEquals(2,count(inner,"rootCount"));
        assertEquals("通过",bySite(bySite(inner,"approve"),"D").get("name"));
    }

    @Test public void advancedCrossOmitsTypedEmptyCellsButRetainsLiteralZero() {
        String model = """
                {"resultVar":{"varCode":"rate","varType":"NUMBER"},
                 "rowDimensions":[{"varCode":"amount","varType":"NUMBER","segments":[{"operator":">=","value":"0"}]}],
                 "colDimensions":[{"varCode":"amount","varType":"NUMBER","segments":[
                    {"operator":"==","value":"1"},{"operator":"==","value":"2"},{"operator":"==","value":"3"}]}],
                 "cells":[[[{"kind":"LITERAL","value":null}],{"kind":"LITERAL","value":""},
                           {"kind":"LITERAL","value":0}]]}
                """;
        var root = compiled(new AdvancedCrossTableCompiler(),"CROSS_ADV",model,3);
        assertEquals(List.of("amount"),root.get("rowFields"));
        assertEquals(List.of("amount"),root.get("colFields"));
        assertEquals(1,children(root).size());
        assertEquals("第 3 列",child(root,0).get("columnLabel"));
        assertEquals(1,count(child(root,0),"hit"));
        assertEquals(1,count(root,"located"));
        assertEquals(0,count(child(root,0),"configured"));
        assertEquals(2,count(child(root,0),"columnIndex"));
        var level = (List<?>)((List<?>)root.get("colLevels")).get(0);
        assertEquals("3",((Map<?,?>)level.get(2)).get("value"));
    }

    @Test public void scoreBandReportsNestedPredicateInsteadOfUnconditionalOrFlattenedAnd() {
        String design = """
                {"resultVar":{"varCode":"score"},"dimensionGroups":[{"dimensions":[{"rules":[
                 {"score":8,"conditionRoot":{"type":"group","op":"OR","children":[
                   {"type":"leaf","varCode":"amount","operator":"<","value":"5"},
                   {"type":"group","op":"AND","children":[
                     {"type":"leaf","varCode":"amount","operator":">=","value":"10"},
                     {"type":"leaf","varCode":"amount","operator":"<","value":"15"}]}]}}]}]}]}
                """;
        var root = compiled(new AdvancedScorecardCompiler(),"SCORE_ADV",design,3,8,12,16);
        var band = child(child(child(root,0),0),0);
        assertEquals(2,count(band,"hit"));
        var tree = (Map<?,?>)band.get("predicate");
        assertEquals("OR",tree.get("op"));
        assertEquals("AND",((Map<?,?>)((List<?>)tree.get("children")).get(1)).get("op"));
    }

    @Test public void gradeSummaryUsesRealBranchesAndConfiguredNumericBounds() {
        String model = """
                {"initialScore":-5,"resultVar":{"varCode":"score"},"levelVar":{"varCode":"grade"},
                 "thresholds":[{"operator":"is_null","result":"空"},
                 {"minInfinite":true,"maxOperand":{"kind":"REFERENCE","refId":42,"refType":"VARIABLE","code":"amount","valueType":"NUMBER"},
                  "rangeBoundary":"(]","result":"低"},{"min":-5,"maxInfinite":true,"rangeBoundary":"()","result":"高"}]}
                """;
        for (String type : List.of("SCORE","SCORE_ADV")) {
            var root = compiled("SCORE".equals(type) ? new ScorecardCompiler() : new AdvancedScorecardCompiler(),
                    type,model,-5,10);
            var levels = bySite(root,"levels");
            assertTrue(child(levels,0).get("name").toString().contains("分数为空"));
            assertTrue(child(levels,1).get("name").toString().contains("(-∞, amount]"));
            assertTrue(child(levels,2).get("name").toString().contains("(-5, +∞)"));
            assertEquals(2,count(child(levels,1),"hit"));
            assertEquals(2,count(child(levels,2),"skip"));
        }
    }

    @Test public void bothCompiledScorecardsReportThresholdsWithoutCountingThemAsContributions() {
        String model = """
                {"initialScore":10,"resultVar":{"varCode":"score","varType":"NUMBER"},
                 "levelVar":{"varCode":"riskLevel","varType":"STRING"},
                 "scoreItems":[{"condVar":"amount","condOperator":">=","condValue":"10","condVarType":"NUMBER","score":10}],
                 "dimensionGroups":[{"groupLabel":"额度","dimensions":[{"varLabel":"金额","rules":[
                    {"conditions":[{"varCode":"amount","operator":">=","value":"10"}],"score":10}]}]}],
                 "thresholds":[{"min":0,"max":20,"result":"人工复核"},{"min":20,"max":30,"result":"审批通过"}]}
                """;
        for (String type : List.of("SCORE","SCORE_ADV")) {
            var root = compiled("SCORE".equals(type) ? new ScorecardCompiler() : new AdvancedScorecardCompiler(),
                    type,model,9,10);
            assertEquals(15,count(root,"avgScore"));
            var levels = bySite(root,"levels");
            assertEquals(2,count(levels,"calls"));
            assertTrue(child(levels,0).get("name").toString().contains("人工复核"));
            assertEquals(1,count(child(levels,0),"hit"));
            assertEquals(1,count(child(levels,1),"hit"));
            assertEquals(1,count(child(levels,1),"skip"));
            assertEquals(0,count(child(levels,1),"scoreCount"));
        }
    }

    @Test public void scoreProjectionOnlyIncludesConfiguredFieldsAndDoesNotMultiplyTwice() {
        String design = """
            {"initialScore":300,"resultVar":{"varCode":"score"},"dimensionGroups":[
             {"groupLabel":"偿付","weight":0.5,"dimensions":[{"varLabel":"额度","weight":2,"rules":[
              {"conditions":[{"varCode":"amount","varLabel":"申请额","varType":"NUMBER","operator":">=","value":"10",
                "script":"sensitive"}],"score":40},
              {"conditions":[],"score":0}]}]}]}
            """;
        var root = compiled(new AdvancedScorecardCompiler(),"SCORE_ADV",design,0,11);
        var group = child(root,0);
        var dim = child(group,0);
        var band = child(dim,0);
        assertEquals(300,count(root,"initialScore"));
        assertEquals(0.5d,group.get("weight"));
        assertEquals(2,count(dim,"weight"));
        assertEquals(40,count(band,"points"));
        assertEquals(20,count(dim,"avgScore"));
        assertEquals(320,count(root,"avgScore"));
        assertEquals(1,count(child(dim,1),"skip"));
        var condition = (Map<?,?>)((List<?>)band.get("conditions")).get(0);
        assertEquals("10",condition.get("threshold"));
        assertEquals("申请额",((Map<?,?>)condition.get("field")).get("varLabel"));
        assertFalse(root.toString().contains("sensitive"));
        var simple = compiled(new ScorecardCompiler(),"SCORE","""
                {"initialScore":0,"scoreItems":[{"condVar":"amount","condOperator":">","condValue":"0","score":-5,"weight":0}]}
                """,1);
        assertEquals(-5,count(child(simple,0),"points"));
        assertEquals(0,count(child(simple,0),"weight"));
        assertEquals(0,count(simple,"avgScore"));
    }

    @Test public void experimentConditionHasItsOwnStageOutsideGroupDistribution() {
        var summary = new BatchTraceSummary();
        var route = Map.of("traceKind","EXPERIMENT","experimentId","5","stage","ROUTE","groupId","12",
                "status","SUCCESS","children",List.of(frame("SCRIPT",12L,3L,null)));
        summary.accept(result(route),"EXPERIMENT",null,Map.of());
        var stage = bySite(first(summary.snapshot()),"ROUTE");
        assertEquals("分流条件",stage.get("name"));
        assertEquals("rule",child(stage,0).get("kind"));
        assertEquals("12",child(stage,0).get("ruleId"));
    }

    @Test public void configuredBaseScoreIsRecordedEvenWithoutScoringItems() {
        String model = """
                {"initialScore":30,"resultVar":{"varCode":"score","varType":"NUMBER"},"scoreItems":[],
                 "levelVar":{"varCode":"riskLevel","varType":"STRING"},
                 "thresholds":[{"min":0,"max":20,"result":"预审"}]}
                """;
        var root = compiled(new ScorecardCompiler(),"SCORE",model,10);
        assertEquals(30,count(root,"avgScore"));
        assertEquals(1,count(bySite(root,"levels"),"noHitCalls"));
    }

    @Test public void nestedSeparatesSiteRevisionAndOrderCardinalityAndDoesNotRetainRawValues() {
        var batch = new BatchTraceSummary();
        var flow = frame("FLOW",1L,7L,null);
        var once = frame("RULE_SET",2L,8L,"a");
        once.setStatus("FAILED");
        once.setTraceId("sensitive-001");
        once.getEvents().add(Map.of("type","RULE_SET_ITEM","ruleName","条件一","hit",true,"value","sensitive-002"));
        once.getEvents().add(Map.of("type","RULE_SET_ITEM","ruleName","条件二","evaluated",false));
        flow.getChildren().addAll(List.of(once,once,frame("RULE_SET",2L,8L,"a"),
                frame("RULE_SET",2L,9L,"a"),frame("RULE_SET",2L,8L,"b")));
        flow.getChildren().add(flow);
        var order = result(flow);
        batch.accept(order,"FLOW",null,Map.of("username","sensitive-003"));
        var snapshot = batch.snapshot();
        var root = first(snapshot);
        assertEquals(4, count((Map<?,?>)snapshot.get("root"),"childCalls"));
        assertEquals(3, children(root).size());
        assertEquals(0, count(root,"failed"));
        assertEquals(2, count(child(root,0),"calls"));
        assertEquals(1, count(child(root,0),"rootCount"));
        assertEquals(1, count(child(root,0),"failed"));
        assertEquals(1, count(child(child(root,0),0),"hit"));
        assertEquals(1, count(child(child(root,0),1),"skip"));
        assertFalse(snapshot.toString().contains("sensitive"));
    }

    @Test public void missingAndInvalidTracesDoNotContributeFalsePredicates() {
        var batch = new BatchTraceSummary();
        batch.accept(new RuleResult(),"TABLE",null,Map.of());
        batch.accept(result(Map.of("truncated",true)),"TABLE",null,Map.of());
        batch.accept(result("bad"),"TABLE",null,Map.of());
        var snapshot = batch.snapshot();
        var coverage = (Map<?, ?>) snapshot.get("coverage");
        assertEquals(1,count(coverage,"noTrace"));
        assertEquals(1,count(coverage,"truncated"));
        assertEquals(1,count(coverage,"invalid"));
        assertEquals(0,count(coverage,"ready"));
        assertEquals(3,count((Map<?,?>)snapshot.get("root"),"executions"));
        assertTrue(((List<?>)snapshot.get("rootPaths")).isEmpty());
    }

    @Test public void copiedFrameIsCountedOnceButTwoOfflineCallsSharingRootTraceAreDistinct() {
        var batch = new BatchTraceSummary();
        var root = frame("FLOW", 1L, 2L, null);
        root.setTraceId("root");
        for (String id : List.of("copied","copied","root","root")) {
            var child = frame("SCRIPT", 9L, 2L, "QL:5:9");
            child.setTraceId(id);
            root.getChildren().add(child);
        }
        batch.accept(result(root),"FLOW",null,Map.of());
        var summary = batch.snapshot();
        assertEquals(3,count((Map<?, ?>)summary.get("root"),"childCalls"));
        assertEquals(3,count(child(first(summary),0),"calls"));
    }

    @Test public void malformedFrameAndDepthExhaustionAreBounded() {
        var batch = new BatchTraceSummary();
        batch.accept(result(List.of("not a trace")),"TABLE",null,Map.of());
        var root = frame("FLOW",1L,2L,null);
        var current = root;
        for (long i = 0; i < 1500; i++) {
            var next = frame("FLOW",10L+i,2L,"QL:3:2");
            current.getChildren().add(next);
            current = next;
        }
        batch.accept(result(root),"FLOW",null,Map.of());
        var summary = batch.snapshot();
        assertEquals(Boolean.TRUE,summary.get("incomplete"));
        assertEquals(1,count((Map<?, ?>)summary.get("coverage"),"invalid"));
        assertEquals(1,count((Map<?, ?>)summary.get("coverage"),"ready"));
        assertTrue(count((Map<?, ?>)summary.get("root"),"childCalls") <= 48);
    }

    private RuleTraceFrame traced(String type, String script, int amount) {
        var expr = new QLExpressEngine().execute(script,new HashMap<>(Map.of("amount",amount)),true);
        assertTrue(expr.getErrorMessage(),expr.isSuccess());
        RuleTraceFrame frame = frame(type, 7L, 2L, null);
        frame.setExpressionTrace(expr.getTraces());
        return frame;
    }

    @Test public void decisionRowsShortCircuitAndCrossCellsUsePositionsNotAssignedValues() {
        String script = "if(amount>5){out=1;} else if(amount>1){out=1;}";
        for (String type : List.of("TABLE","CROSS","CROSS_ADV","TREE","FLOW","SCRIPT")) {
            var batch = new BatchTraceSummary();
            for (int value : List.of(3,8)) {
                batch.accept(result(traced(type,script,value)),type,"{\"cells\":[[1,null,1]]}",Map.of());
            }
            var root = first(batch.snapshot());
            assertEquals(2,count(root,"calls"));
            assertEquals(1,count(child(root,0),"hit"));
            assertEquals(1,count(child(root,0),"miss"));
            if ("TABLE".equals(type) || type.startsWith("CROSS")) {
                assertEquals(1,count(child(root,1),"skip"));
                assertEquals(1,count(child(root,1),"evaluated"));
            }
            if (type.startsWith("CROSS")) assertNotEquals(child(root,0).get("columnLabel"),child(root,1).get("columnLabel"));
        }
    }

    @Test public void observedScoreDifferencesAreWeightedOnceAndZeroCounts() {
        var batch = new BatchTraceSummary();
        String script = "score=0;\nif(amount>5){score=score+10;}\nreturn score;";
        for (int value : List.of(3,9)) {
            var result = result(traced("SCORE",script,value));
            result.setResult(Map.of("score",value > 5 ? 10 : 0));
            batch.accept(result,"SCORE","{\"initialScore\":0,\"scoreItems\":[{\"weight\":2,\"score\":5}]}",Map.of());
        }
        var root = first(batch.snapshot());
        assertEquals(2,count(root,"scoreCount"));
        assertEquals(5,count(root,"avgScore"));
        assertEquals(10,count(root,"scoreP95"));
        assertEquals(10,count(child(root,0),"scoreSum"));
        assertEquals(2,count(child(root,0),"scoreCount"));
    }

    @Test public void ruleSetPairingUsesEvaluationPositionsAndPreservesConfirmedSerialSkip() {
        var batch = new BatchTraceSummary();
        String script = """
            _ruleSetEval0 = amount > 4 && amount < 20;
            if (!_ruleSetEval0) {_ruleSetEval1 = amount > 2;}
            """;
        var frame = traced("RULE_SET",script,11);
        frame.getEvents().add(Map.of("type","RULE_SET_ITEM","hit",true,"ruleName","第一条"));
        frame.getEvents().add(Map.of("type","RULE_SET_SUMMARY","hit",true));
        batch.accept(result(frame),"RULE_SET","{\"rules\":[],\"executionMode\":\"SERIAL\"}",Map.of());
        var root = first(batch.snapshot());
        assertEquals("SERIAL", root.get("hitPolicy"));
        assertEquals("conditionGroup",child(child(root,0),0).get("kind"));
        assertEquals(1,count(child(root,0),"hit"));
        var skipped = children(root).stream().map(item -> (Map<?,?>) item)
                .filter(node -> "item-2".equals(node.get("site"))).findFirst().orElseThrow();
        assertEquals(0,count(skipped,"evaluated"));
        assertEquals(1,count(skipped,"skip"));
    }

    @Test public void compilationOrderBindsNestedPredicatesEvenWhenLaterItemsAreSkipped() {
        String config = """
                {"rules":[
                  {"ruleName":"次级","priority":3,"conditions":[{"varCode":"amount","operator":">=","value":3}]},
                  {"ruleName":"停用","enabled":false,"priority":99},
                  {"ruleName":"优先","priority":9,"conditionRoot":{"type":"group","op":"OR","children":[
                   {"type":"leaf","leftOperand":{"kind":"REFERENCE","refId":14,"refType":"VARIABLE","code":"amount","label":"金额"},
                     "operator":">","rightOperand":{"kind":"LITERAL","value":10}},
                   {"type":"leaf","varCode":"amount","operator":"<","value":0}]}}]}
                """;
        var frame = traced("RULE_SET","_ruleSetEval0=amount>10||amount<0;if(!_ruleSetEval0){_ruleSetEval1=amount>=3;}",12);
        frame.getEvents().add(Map.of("type","RULE_SET_ITEM","evaluated",true,"hit",true));
        var batch = new BatchTraceSummary();
        batch.accept(result(frame),"RULE_SET",config,Map.of());
        var root = first(batch.snapshot());
        assertEquals(2,children(root).size());
        var item = child(root,0);
        assertEquals("优先",item.get("name"));
        assertEquals(9,count(item,"priority"));
        var tree = (Map<?,?>)item.get("predicate");
        assertEquals("OR",tree.get("op"));
        assertEquals(10,count(child(tree,0),"threshold"));
        assertEquals("次级",child(root,1).get("name"));
        assertEquals(1,count(child(root,1),"skip"));
    }

    @Test public void matrixRatesExcludeFailuresAndKeepMissingEvidenceSeparate() {
        var batch = new BatchTraceSummary();
        String config = """
             {"rowHeaders":["A"],"colHeaders":[6,12],"cells":[[0,2]]}
             """;
        for (int value : List.of(3,8,0,12)) {
            var frame = traced("CROSS","if(amount>5){out=0;}else if(amount>1){out=2;}",value);
            if (value==12) frame.setStatus("FAILED");
            batch.accept(result(frame),"CROSS",config,Map.of());
        }
        var root = first(batch.snapshot());
        assertEquals(3,count(root,"success"));
        assertEquals(2,count(root,"located"));
        assertEquals(1,count(root,"unmatched"));
        assertEquals(2,count(child(root,0),"hit"));
        assertEquals(1,count(child(root,0),"landed"));
        assertEquals(0,count(child(root,0),"configured"));
    }

    @Test public void scriptOnlyRetainsConfirmedPositionAndOperationNotRuntimeOrLiteral() {
        var batch = new BatchTraceSummary();
        batch.accept(result(traced("SCRIPT","if(amount>995){limit=123456;}",998)),"SCRIPT",null,Map.of());
        var root = first(batch.snapshot());
        var gate = child(root,0);
        assertEquals("判断",gate.get("operation"));
        assertEquals("amount",gate.get("identifier"));
        assertEquals(">",gate.get("operator"));
        assertFalse(root.toString().contains("123456"));
        assertFalse(root.toString().contains("998"));
        assertFalse(root.toString().contains("995"));
    }

    @Test public void routeStageReportsFailureEvenWhenTheFirstConditionSucceeded() {
        var batch = new BatchTraceSummary();
        var result = new RuleResult();
        result.setTraces(List.of(
                Map.of("traceKind","EXPERIMENT","stage","ROUTE","status","SUCCESS","experimentId",1),
                Map.of("traceKind","EXPERIMENT","stage","ROUTE","status","FAILED","experimentId",1)));
        batch.accept(result,"EXPERIMENT",null,Map.of());
        var route = child(first(batch.snapshot()),0);
        assertEquals(1,count(route,"calls"));
        assertEquals(1,count(route,"failed"));
        assertEquals(0,count(route,"success"));
    }

    @Test public void tableCountsMatchedCallsIndependentlyFromTheNumberOfMatchedRows() {
        var batch = new BatchTraceSummary();
        String script = "if(amount>5){out=1;}\nif(amount>2){out=2;}";
        for (int amount : List.of(8,4,0)) {
            batch.accept(result(traced("TABLE",script,amount)),"TABLE","{\"hitPolicy\":\"ALL\"}",Map.of());
        }
        var root = first(batch.snapshot());
        assertEquals(2,count(root,"matchedCalls"));
        assertEquals(1,count(root,"multipleHitCalls"));
        assertEquals(1,count(root,"noHitCalls"));
        assertEquals(2,count(child(root,1),"hit"));
    }

    @Test public void experimentalVariantContainsActualChildOnly() {
        var batch = new BatchTraceSummary();
        var event = Map.of("traceKind","EXPERIMENT","stage","PRODUCTION","experimentId",12,
                "configDigest","frozen","groupId",33,"groupName","冠军","ratio",40,
                "children",List.of(frame("SCORE_ADV",17L,21L,null)));
        batch.accept(result(event),"EXPERIMENT",null,Map.of());
        var root = first(batch.snapshot());
        assertEquals("EXPERIMENT",root.get("modelType"));
        var variant = child(child(root,0),0);
        assertEquals("variant",variant.get("kind"));
        assertEquals(40,count(variant,"ratio"));
        assertEquals("SCORE_ADV",child(variant,0).get("modelType"));
    }

    @Test public void onlyOneRootForProductionAndMultipleTestGroupsInOneOrder() {
        var batch = new BatchTraceSummary();
        var result = new RuleResult();
        result.setSuccess(true);
        var groups = new java.util.ArrayList<Object>();
        for (int i = 0; i < 3; i++) {
            groups.add(Map.of("traceKind","EXPERIMENT","experimentId",7L,"configDigest","version",
                    "stage",i == 0 ? "PRODUCTION" : "TEST","groupId", i+1,"status","SUCCESS",
                    "children",List.of(frame("SCRIPT",9L,4L,null))));
        }
        result.setTraces(groups);
        batch.accept(result,"EXPERIMENT",null,Map.of());
        var snapshot = batch.snapshot();
        var root = first(snapshot);
        assertEquals(1,count(root,"calls"));
        assertEquals(2,children(root).size());
        assertEquals(1,count(child(root,1),"rootCount"));
        assertEquals(2,children(child(root,1)).size());
        assertEquals(3,count((Map<?,?>)snapshot.get("root"),"childCalls"));
    }

    @Test public void weightedAdvancedScoreUsesCompleteContributionsAndRejectsConflictingTotal() {
        String script = """
                score=100;
                _dim_0_0=0;
                if(amount>5){_dim_0_0=10;} else if(amount>2){_dim_0_0=0;}
                score=score+_dim_0_0*0.5;
                return score;
                """;
        String model = """
                {"initialScore":100,"dimensionGroups":[{"groupLabel":"收入","dimensions":[{"varLabel":"月收入"}]}]}
                """;
        var batch = new BatchTraceSummary();
        for (int value : List.of(10,4,3)) {
            var result = result(traced("SCORE_ADV",script,value));
            result.setResult(Map.of("score",value == 10 ? 105 : value == 4 ? 100 : 312));
            batch.accept(result,"SCORE_ADV",model,Map.of());
        }
        var root = first(batch.snapshot());
        var group = child(root,0);
        var measure = child(group,0);
        assertEquals(2,count(root,"scoreCount"));
        assertEquals(1,count(root,"unverifiedScores"));
        assertEquals(5,count(group,"scoreSum"));
        assertEquals(5,count(measure,"scoreSum"));
        assertEquals(2,count(child(measure,1),"hit"));
        assertEquals(1,count(child(measure,1),"skip"));
    }
}
