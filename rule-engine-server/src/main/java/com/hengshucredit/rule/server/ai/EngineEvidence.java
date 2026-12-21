package com.hengshucredit.rule.server.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.util.regex.Pattern;

import static com.hengshucredit.rule.server.ai.EngineGuide.JSON;

/** 对送给模型的证据限制深度、体积和敏感字段。只读当前记录的轨迹，不用最新设计回填。 */
final class EngineEvidence {
    private static final Pattern PRIVATE = Pattern.compile("(?i)password|passwd|token(?!Count)|secret|keyEnv|api[-_]?key|authorization|cookie|credential|privateKey|passphrase|certificat|authConfig|headerConfig|identityCard|idCard|mobile|phone|bankCard|address|email|密码|手机号|身份证|银行卡");
    private static final Pattern PII = Pattern.compile("(?<!\\d)(?:\\d{17}[0-9Xx]|\\d{15,19}|1[3-9]\\d{9})(?!\\d)|[\\w.+-]+@[\\w.-]+");
    static String text(String value) {
        if(value==null) return "";
        return PII.matcher(AiHistory.redact(value)).replaceAll("[已隐藏]");
    }
    static JsonNode clean(Object source) {
        return clean(source instanceof JsonNode n?n:JSON.valueToTree(source),0,new int[]{0});
    }
    private static JsonNode clean(JsonNode src,int depth,int[] budget) {
        if(depth>16 || budget[0]>34000) return TextNode.valueOf("[已截断]");
        budget[0]+=5;
        if(src.isArray()) {
            var result=JSON.createArrayNode();
            for(var child:src) {
                if(result.size()>=150 || budget[0]>34000) {result.add("[已截断]");break;}
                result.add(clean(child,depth+1,budget));
            }
            return result;
        }
        if(src.isObject()) {
            var result=JSON.createObjectNode();
            boolean sensitive=src.path("sensitive").asBoolean(false) ||
                    List.of("key","field","name","varCode","token","scriptName","path").stream()
                    .anyMatch(k->PRIVATE.matcher(src.path(k).asText("")).find());
            for(var pair:src.properties()) {
                String k=pair.getKey();
                if(budget[0]>34000){result.put("_truncated",true);break;}
                if(k.length()>120 || k.equals("__proto__") || k.equals("constructor") || k.equals("prototype"))continue;
                budget[0]+=k.length();
                boolean variableToken=k.equals("token") && (src.has("type") || src.has("operator")) &&
                        pair.getValue().asText("").matches("[A-Za-z_][A-Za-z0-9_.]{0,63}|[!=&|<>+*/-]{1,3}");
                if((PRIVATE.matcher(k).find() && !variableToken) || (sensitive && !Set.of("type","key","field","name","varCode","token","scriptName").contains(k)))
                    result.put(k,"[已隐藏]");
                else if((k.equals("id") || k.endsWith("Id")) && (pair.getValue().isIntegralNumber()
                        || (!Set.of("traceId","rootTraceId","ruleTraceId","orderId","requestId","callId").contains(k)
                        && pair.getValue().asText("").matches("[1-9][0-9]{0,18}")))) result.put(k,pair.getValue().asText());
                else result.set(k,clean(pair.getValue(),depth+1,budget));
            }
            return result;
        }
        if(src.isTextual()) {
            String str=src.asText();
            if((str.startsWith("{") || str.startsWith("[")) && str.length()<500000) {
                try { return clean(JSON.readTree(str),depth+1,budget); } catch(Exception ignored) { /* 普通文本 */ }
            }
            String filtered=text(str.length()>1000?str.substring(0,1000)+"…":str);
            budget[0]+=filtered.length();
            return TextNode.valueOf(filtered);
        }
        return src;
    }

    static Map<String,Object> trace(String raw,int offset,int limit) {
        if(raw==null || raw.isBlank())return Map.of("traceAvailable",false,"reason","未记录或轨迹已清理，不能推断未命中");
        if(raw.length()>8000000)return Map.of("traceAvailable",true,"reason","轨迹超过分析上限，请在执行日志按节点核查");
        JsonNode frames;
        try {frames=JSON.readTree(raw);}catch(Exception error){return Map.of("traceAvailable",false,"reason","历史轨迹不能解析");}
        TracePage page=new TracePage(frames,offset,limit);
        page.walk(frames,"$","frame",0);
        var result=new LinkedHashMap<String,Object>();
        result.put("traceAvailable",true);
        result.put("totalVisited",page.index);
        result.put("incomplete",page.stopped);
        result.put("offset",offset);
        result.put("nextOffset",page.index>offset+page.rows.size()?offset+page.rows.size():null);
        result.put("hotspots",page.slowest.stream().sorted(Comparator.comparingDouble(Timing::ms).reversed()).toList());
        result.put("firstError",page.firstError);
        result.put("steps",page.rows);
        return result;
    }
    record Timing(String path,double ms,String label) {}
    private static final class TracePage {
        private final List<ObjectNode> rows=new ArrayList<>();
        private final PriorityQueue<Timing> slowest=new PriorityQueue<>(Comparator.comparingDouble(Timing::ms));
        private final int offset,limit;
        private final JsonNode root;
        private int index,bytes;
        private boolean stopped;
        private ObjectNode firstError;
        TracePage(JsonNode root,int offset,int limit) {
            this.root=root;this.offset=Math.max(0,offset);this.limit=Math.max(1,Math.min(100,limit));
        }
        private JsonNode resolve(JsonNode value) {
            if(!value.isObject() || !value.has("$ref")) return value;
            String path=value.path("$ref").asText();
            if(!path.matches("\\$(?:\\.[a-zA-Z0-9_]+|\\[[0-9]{1,7}]){1,32}") || PRIVATE.matcher(path).find()) return value;
            JsonNode cursor=root;
            for(String part:path.substring(1).replace("[",".").replace("]","").split("\\.")) {
                if(part.isBlank())continue;
                cursor=cursor.isArray() && part.matches("[0-9]{1,7}")?cursor.path(Integer.parseInt(part)):cursor.path(part);
            }
            return cursor.isMissingNode()?value:cursor;
        }
        void walk(JsonNode node,String path,String kind,int depth) {
            if(stopped)return;
            if(index>=50000 || depth>42) {stopped=true;return;}
            if(node.isArray()){
                int i=0;
                for(var item:node){walk(item,path+"["+(i++)+"]",kind,depth+1);if(stopped)break;}
                return;
            }
            if(!node.isObject())return;
            var selected=JSON.createObjectNode().put("index",index++).put("path",path).put("tree",kind);
            for(String k:List.of("ruleId","ruleName","ruleVersion","revisionId","type","eventType","nodeId","nodeName","label",
                    "name","token","operator","expression","condition","status","outcome","matched","hit","skipped","success",
                    "result","value","output","durationMs","elapsedMs","costTimeMs","executeTimeMs","error","errorMessage","reason"))
                if(node.has(k))selected.set(k,resolve(node.get(k)));
            for(String k:List.of("durationMs","elapsedMs","costTimeMs","executeTimeMs")){
                if(!node.path(k).isNumber())continue;
                slowest.add(new Timing(path,node.get(k).asDouble(),text(node.path("nodeName").asText(node.path("type").asText(kind)))));
                if(slowest.size()>5)slowest.poll();
                break;
            }
            if(firstError==null && (node.hasNonNull("error") || node.hasNonNull("errorMessage")
                    || !node.path("success").asBoolean(true) || Set.of("FAILED","ERROR","TIMEOUT","INTERRUPTED").contains(node.path("status").asText())))
                firstError=selected;
            if(index>offset && rows.size()<limit && bytes<22000){
                int length=selected.toString().length();
                if(length>2500) {
                    for(String key:List.of("value","result","output","condition","expression"))
                        if(selected.has(key) && selected.get(key).toString().length()>420)selected.put(key,"[较大结果请在原轨迹查看]");
                }
                rows.add(selected);bytes+=Math.min(length,2500);
            }
            for(String key:List.of("events","expressionTrace","children","steps")) if(node.has(key))
                walk(node.get(key),path+"."+key,key.equals("expressionTrace")?"expression":key.equals("events")?"event":kind,depth+1);
        }
    }
}
