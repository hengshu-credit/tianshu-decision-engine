package com.hengshucredit.rule.server.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hengshucredit.rule.model.ApiResponse;
import com.hengshucredit.rule.server.auth.CredentialCipher;
import com.hengshucredit.rule.server.security.RequirePermission;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** 个人扩展按稳定账户 ID 加密保存，客户端只收到公开元数据。 */
@RestController
@RequestMapping("/api/rule/ai/extensions")
@RequirePermission(AiController.USE)
public class AiLibrary {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> APIS = Set.of("openai-completions","openai-responses","anthropic-messages");
    private static final Set<String> LEVELS = Set.of("off","minimal","low","medium","high","xhigh","max");
    private static final DefaultRedisScript<Long> WRITE = new DefaultRedisScript<>("""
        local previous = redis.call('HGET',KEYS[1],ARGV[1])
        if (previous or '') ~= ARGV[2] then return 0 end
        if ARGV[3] == '' then return redis.call('HDEL',KEYS[1],ARGV[1]) end
        if not previous and redis.call('HLEN',KEYS[1]) >= 64 then return -1 end
        redis.call('HSET',KEYS[1],ARGV[1],ARGV[3])
        return 1
        """,Long.class);
    private final StringRedisTemplate redis;
    private final CredentialCipher cipher;
    private final AiFiles files;
    private final String namespace;

    public record Builtin(String id,String name,String description,List<String> keywords,List<String> tools,String guide) {}
    static final List<Builtin> BUILTINS = EngineGuide.BOOK.skills();
    public record Library(List<ObjectNode> entries,List<Builtin> builtins,List<AiCatalog.ModelOption> models) {}
    private record Stored(long owner,ObjectNode item,String secret) {}
    public AiLibrary(StringRedisTemplate redis, CredentialCipher cipher, AiFiles files,
                     @Value("${spring.session.redis.namespace:tianshu:session}") String namespace) {
        this.redis=redis; this.cipher=cipher; this.files=files; this.namespace=namespace;
    }
    private String key(long owner) { return namespace + ":ai:library:" + owner; }
    private Stored read(long owner,String id,String raw) {
        try {
            var stored=JSON.readValue(cipher.decrypt(raw),Stored.class);
            if(stored.owner()!=owner || !id.equals(stored.item().path("id").asText())) throw new IOException();
            return stored;
        } catch(IOException | RuntimeException e) {
            throw new IllegalStateException("助手连接解密失败，请检查部署凭据");
        }
    }
    private String raw(long owner,String id) {
        if (!id.matches("[a-f0-9]{32}")) throw new IllegalArgumentException("连接标识无效");
        var value=redis.<String,String>opsForHash().get(key(owner),id);
        if(value==null) throw new IllegalArgumentException("配置已移除，请刷新");
        return value;
    }
    private void write(long owner,String id,String before,Stored next) throws IOException {
        String value=next==null?"":cipher.encrypt(JSON.writeValueAsString(next));
        var result=redis.execute(WRITE,List.of(key(owner)),id,before,value);
        if(Long.valueOf(-1).equals(result)) throw new IllegalArgumentException("每个账户最多添加 64 项扩展");
        if(!Long.valueOf(1).equals(result)) throw new IllegalArgumentException("配置已变化，请刷新重试");
    }
    private static String text(ObjectNode row,String k,int max) {
        String value=row.path(k).asText("").strip();
        if(!row.path(k).isTextual() || value.isBlank() || value.length()>max || value.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("请检查配置项 " + k);
        return value;
    }
    static boolean validModel(String name) { return name.matches("[^\\s\\p{Cntrl}]{1,256}"); }

    private static List<String> strings(ObjectNode row,String k,int max) {
        var list=row.path(k);
        if(!list.isArray() || list.size()>max) throw new IllegalArgumentException("配置数量无效");
        var result=new LinkedHashSet<String>();
        for(var item:list) {
            if(!item.isTextual() || !validModel(item.textValue())) throw new IllegalArgumentException("名称或 ID 无效");
            result.add(item.textValue());
        }
        return List.copyOf(result);
    }
    private static List<AiCatalog.Model> models(ObjectNode row) {
        String id=row.path("id").asText();
        String base=row.path("url").asText(), api=row.path("api").asText();
        var efforts=strings(row,"efforts",7);
        return strings(row,"models",100).stream().map(name -> {
            String identity=UUID.nameUUIDFromBytes((api+"\n"+base+"\n"+name).getBytes(StandardCharsets.UTF_8)).toString();
            return new AiCatalog.Model("personal:"+id+":"+identity,name,base,api,null,row.path("maxTokens").asInt(),
                    row.path("name").asText(),efforts,efforts.contains("low")?"low":null,null);
        }).toList();
    }
    @GetMapping
    public ApiResponse<Library> list(jakarta.servlet.http.HttpServletResponse response) {
        response.setHeader("Cache-Control","no-store");
        long owner=files.owner();
        var entries=new ArrayList<ObjectNode>();
        var models=new ArrayList<AiCatalog.ModelOption>();
        redis.<String,String>opsForHash().entries(key(owner)).forEach((id,raw)->{
            var stored=read(owner,id,raw);
            var row=stored.item().deepCopy();
            row.remove("manifest");
            row.put("hasSecret",!stored.secret().isEmpty());
            entries.add(row);
        });
        entries.sort(Comparator.comparing(a -> a.path("name").asText()));
        for(var row:entries) if("provider".equals(row.path("kind").asText()) && row.path("enabled").asBoolean())
            models.addAll(models(row).stream().map(AiCatalog.Model::option).toList());
        return ApiResponse.ok(new Library(entries,BUILTINS,models));
    }

    static String resolveSecret(String oldUrl,String oldApi,String saved,String url,String api,String replacement,boolean clear) {
        if(clear && !replacement.isEmpty()) throw new IllegalArgumentException("不能同时清除和替换密钥");
        if(clear) return "";
        if(!replacement.isEmpty()) {
            if(replacement.length()>4096 || replacement.chars().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException("密钥格式无效");
            return replacement;
        }
        if(!saved.isBlank() && (!oldUrl.equals(url) || !oldApi.equals(api)))
            throw new IllegalArgumentException("更改地址或协议后请重新输入密钥，或明确勾选清除");
        return saved;
    }
    private static String provider(ObjectNode input,ObjectNode item,Stored old,String key) {
        String url=AiProviderHttp.baseUrl(text(input,"url",1024)), api=text(input,"api",32);
        if(!APIS.contains(api)) throw new IllegalArgumentException("不支持该协议");
        item.put("url",url).put("api",api);
        return resolveSecret(old==null?"":old.item().path("url").asText(),old==null?"":old.item().path("api").asText(),
                old==null?"":old.secret(),url,api,key,input.path("clearSecret").asBoolean());
    }
    @PostMapping("/models")
    public ApiResponse<List<String>> discover(@RequestBody ObjectNode input,
            @RequestHeader(value="X-AI-Provider-Key",defaultValue="") String key) {
        long owner=files.owner();
        String id=input.path("id").asText("");
        var old=id.isEmpty()?null:read(owner,id,raw(owner,id));
        if(old!=null && !"provider".equals(old.item().path("kind").asText())) throw new IllegalArgumentException("请选择模型连接");
        var row=JSON.createObjectNode();
        var secret=provider(input,row,old,key);
        return ApiResponse.ok(AiProviderHttp.discover(row.get("url").asText(),row.get("api").asText(),secret));
    }

    @PostMapping
    public ApiResponse<String> save(@RequestBody ObjectNode input,
            @RequestHeader(value="X-AI-Provider-Key",defaultValue="") String key) throws IOException {
        long owner=files.owner();
        String id=input.path("id").asText("");
        String before=id.isEmpty()?"":raw(owner,id);
        Stored old=before.isEmpty()?null:read(owner,id,before);
        if(old==null) id=UUID.randomUUID().toString().replace("-","");
        String kind=text(input,"kind",16);
        if(old!=null && !kind.equals(old.item().path("kind").asText())) throw new IllegalArgumentException("不能更改扩展类型");
        String name=text(input,"name",96);
        var row=JSON.createObjectNode().put("id",id).put("kind",kind).put("name",name)
                .put("enabled",input.path("enabled").asBoolean(true));
        String secret="";
        switch(kind) {
            case "provider" -> {
                secret=provider(input,row,old,key);
                var choices=strings(input,"models",100);
                var levels=strings(input,"efforts",7);
                int max=input.path("maxTokens").asInt(4096);
                if(choices.isEmpty() || max<1 || max>131072 || !LEVELS.containsAll(levels)
                        || levels.equals(List.of("off")) || ("api.deepseek.com".equalsIgnoreCase(URI.create(row.get("url").asText()).getHost())
                        && !Set.of("off","low","high","max").containsAll(levels)))
                    throw new IllegalArgumentException("请检查模型、输出上限和思考强度");
                row.put("maxTokens",max);
                row.set("models",JSON.valueToTree(choices));
                row.set("efforts",JSON.valueToTree(levels));
            }
            case "skill" -> {
                String md=input.path("manifest").asText("");
                if(old!=null || !name.matches("[a-z0-9]+(-[a-z0-9]+)*") || name.length()>64 || md.length()>120000
                        || !md.startsWith("---\n") || !md.contains("\n---\n") || md.indexOf(0)>=0)
                    throw new IllegalArgumentException("请提供有效的 SKILL.md");
                files.scan(md.getBytes(StandardCharsets.UTF_8));
                row.put("manifest",md).put("description",text(input,"description",1024))
                        .put("source",text(input,"source",1024)).put("version",text(input,"version",48));
            }
            case "mcp" -> {
                String url=text(input,"url",1024),auth=text(input,"auth",10);
                var address=URI.create(url);
                if(address.getUserInfo()!=null || address.getHost()==null || address.getQuery()!=null || address.getFragment()!=null
                        || !("https".equals(address.getScheme()) || ("http".equals(address.getScheme()) &&
                        Set.of("127.0.0.1","localhost","[::1]").contains(address.getHost()))) ||
                        !Set.of("none","bearer","oauth").contains(auth)) throw new IllegalArgumentException("MCP 地址或认证方式无效");
                row.put("url",url).put("auth",auth);
                if("oauth".equals(auth)) row.put("clientId",text(input,"clientId",256)).put("scope",input.path("scope").asText("").strip());
                var tools=strings(input,"tools",128);
                if(tools.isEmpty()) throw new IllegalArgumentException("请先发现并选择只读工具");
                row.set("tools",JSON.valueToTree(tools));
            }
            default -> throw new IllegalArgumentException("不支持该扩展类型");
        }
        for(var entry:redis.<String,String>opsForHash().entries(key(owner)).entrySet()) {
            var other=read(owner,entry.getKey(),entry.getValue()).item();
            if(!id.equals(entry.getKey()) && kind.equals(other.path("kind").asText())
                    && name.equalsIgnoreCase(other.path("name").asText())) throw new IllegalArgumentException("已存在同名配置");
        }
        write(owner,id,before,new Stored(owner,row,secret));
        return ApiResponse.ok(id);
    }

    @PostMapping("/{id}/enabled")
    public ApiResponse<Void> toggle(@PathVariable String id,@RequestParam boolean enabled) throws IOException {
        long owner=files.owner();
        String before=raw(owner,id);
        var old=read(owner,id,before);
        old.item().put("enabled",enabled);
        write(owner,id,before,old);
        return ApiResponse.ok(null);
    }
    @DeleteMapping("/{id}")
    public ApiResponse<Void> remove(@PathVariable String id) throws IOException {
        long owner=files.owner();
        write(owner,id,raw(owner,id),null);
        return ApiResponse.ok(null);
    }
    private Stored enabled(String id,String kind) {
        long owner=files.owner();
        var saved=read(owner,id,raw(owner,id));
        if(!kind.equals(saved.item().path("kind").asText()) || !saved.item().path("enabled").asBoolean())
            throw new IllegalArgumentException("所选扩展已停用或类型不符");
        return saved;
    }
    AiCatalog.ModelAccess personalModel(String id,String effort) {
        var saved=enabled(id.split(":",-1)[1],"provider");
        var model=models(saved.item()).stream().filter(m->m.id().equals(id)).findFirst()
                .orElseThrow(()->new IllegalArgumentException("模型已变更，请重新选择"));
        var option=model.option();
        String level=effort==null?option.defaultEffort():effort;
        if(level!=null && !option.efforts().contains(level)) throw new IllegalArgumentException("不支持此思考强度");
        return new AiCatalog.ModelAccess(id,model.model(),model.baseUrl(),model.api(),model.maxTokens(),
                saved.secret(),option.efforts(),level,model.format());
    }
    AiFiles.Attachment skill(String key) {
        if(key.startsWith("builtin/")) {
            var spec=BUILTINS.stream().filter(item->key.equals("builtin/"+item.id())).findFirst()
                    .orElseThrow(()->new IllegalArgumentException("未找到内置技能"));
            return new AiFiles.Attachment(key+".md","text/plain","---\nname: "+spec.id()+"\ndescription: "+
                    spec.description()+"\n---\n"+spec.guide());
        }
        var row=enabled(key.substring("installed/".length()),"skill").item();
        return new AiFiles.Attachment(key+".md","text/plain",row.path("manifest").asText());
    }
}
