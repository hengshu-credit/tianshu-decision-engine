package com.hengshucredit.rule.server.example;

import com.hengshucredit.rule.server.artifact.CanonicalJson;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.*;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;
import java.util.stream.Collectors;

/**
 * 样例部署使用的本地模拟供应商，按来源验证请求并调用样例规则，支持同步回执复用和异步征信报告。
 */
final class ExampleSupplier {
    private static final List<String> INPUTS = List.of("name","idcard_no","mobile_no","request_id");
    private static final Map<String,String> RULES = Map.of("court","COURT","black","BLACK","late","OVERDUE","multi","MULTI","income","INCOME","fraud","FRAUD","credit","CREDIT","pboc","PBOC");
    private static final Map<String,String> FLAGS = Map.of("court","matched","black","isHitData","late","located","multi","available","income","found","fraud","matched","credit","available","pboc","reportFound");
    private static final Pattern DIGEST_MEMBER = Pattern.compile("(\\w+)=(?:\"([^\"\\r\\n]*)\"|([^,\\s]+))");
    private static final Path REPORTS = Path.of("/srv/credit-example/reports");
    private final Map<String,Object> keys;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final List<String> engines =
            Arrays.stream(
                            System.getenv()
                                    .getOrDefault(
                                            "EXAMPLE_ENGINE_URLS",
                                            System.getenv("EXAMPLE_ENGINE_URL"))
                                    .split(","))
                    .map(String::trim)
                    .filter(url -> !url.isEmpty())
                    .map(url -> url.replaceAll("/+$", ""))
                    .distinct()
                    .toList();
    private final java.util.concurrent.atomic.AtomicInteger nextEngine =
            new java.util.concurrent.atomic.AtomicInteger();
    private final PublicKey fraudKey;
    private final ConcurrentMap<String,Long> tokens = new ConcurrentHashMap<>();
    private final Map<String,Job> jobs = new HashMap<>();
    /**
     * 模拟征信申请在内存中的异步处理状态及待交付文件。
     *
     * @param ready 报告可供查询的毫秒时间戳
     * @param expiry 任务失效的毫秒时间戳
     * @param billable 受理是否计费
     * @param found 是否命中报告
     * @param report 待交付的报告字节，模拟交付失败时为 null
     */
    private record Job(long ready, long expiry, boolean billable, boolean found, byte[] report) {}

    /**
     * 读取模拟供应商专用配置，并从已配套的密钥取得欺诈接口验签公钥。
     *
     * @throws Exception 无法加载凭据或解析密钥
     */
    ExampleSupplier() throws Exception {
        keys = CanonicalJson.readMap(Files.readAllBytes(Path.of("/state/supplier.json")));
        var factory = KeyFactory.getInstance("RSA");
        var der = Base64.getMimeDecoder().decode(key("fraud").replace("-----BEGIN PRIVATE KEY-----","").replace("-----END PRIVATE KEY-----",""));
        var privateKey = (RSAPrivateCrtKey)factory.generatePrivate(new PKCS8EncodedKeySpec(der));
        fraudKey = factory.generatePublic(new RSAPublicKeySpec(privateKey.getModulus(),privateKey.getPublicExponent()));
    }

    /**
     * 启动模拟供应商 HTTP 服务和受限 SFTP，定时清理过期数据，SFTP 退出时停止 HTTP。
     *
     * @throws Exception 服务初始化、监听或子进程运行失败
     */
    void run() throws Exception {
        Files.createDirectories(REPORTS);
        Files.createDirectories(Path.of("/run/sshd"));
        Files.createDirectories(Path.of("/run/credit-example"));
        ExampleCredentials.privateFile(Path.of("/run/credit-example/host.key"),bytes(key("sftp_host_key")));
        if (!key("sftp").matches("[A-Za-z0-9_-]{30,64}")) throw new IllegalArgumentException("SFTP 口令格式无效");
        var password = new ProcessBuilder("chpasswd").start();
        try (var stdin = password.getOutputStream()) { stdin.write(bytes("pboc_sftp:" + key("sftp") + "\n")); }
        if (password.waitFor()!=0) throw new IOException("无法创建 SFTP 只读账号");
        // Only the last published report files are exposed within the OpenSSH chroot.
        try (var stale = Files.newDirectoryStream(REPORTS,"*.json")) {
            for (Path path : stale) Files.delete(path);
        }
        var http = HttpServer.create(new InetSocketAddress(28084),64);
        http.createContext("/",this::handle);
        http.setExecutor(Executors.newFixedThreadPool(32));
        var ssh = new ProcessBuilder("/usr/sbin/sshd","-D","-e","-f","/etc/ssh/sshd_config_example").inheritIO().start();
        Runtime.getRuntime().addShutdownHook(new Thread(ssh::destroy));
        var cleaner = Executors.newSingleThreadScheduledExecutor();
        cleaner.scheduleWithFixedDelay(this::expire,1,1,TimeUnit.MINUTES);
        http.start();
        ssh.waitFor();
        http.stop(0);
        throw new IOException("SFTP 服务已退出");
    }

    /**
     * 清理已过期的认证记录和报告任务，报告文件删除失败时保留任务供下轮重试。
     */
    private synchronized void expire() {
        long now = System.currentTimeMillis();
        tokens.values().removeIf(expiry -> expiry <= now);
        jobs.entrySet().removeIf(entry -> {
            if (entry.getValue().expiry() > now) return false;
            try { Files.deleteIfExists(REPORTS.resolve(entry.getKey()+".json")); return true; }
            catch (IOException error) { return false; }
        });
    }
    /**
     * 按模拟接口标识读取本机凭据。
     *
     * @param name 凭据配置名
     * @return 对应的服务端配置值
     */
    private String key(String name) { return (String)keys.get(name); }
    /**
     * 在认证与摘要处理前统一采用 UTF-8 编码。
     *
     * @param s 待编码的原文
     * @return 原文本的 UTF-8 字节
     */
    private static byte[] bytes(String s) { return s.getBytes(StandardCharsets.UTF_8); }
    /**
     * 对两个非空文本的 UTF-8 字节执行等值校验。
     *
     * @param a 收到的认证值
     * @param b 期望的认证值
     * @return 两侧均存在且字节相等时为 true
     */
    private static boolean eq(String a,String b) { return a!=null && b!=null && MessageDigest.isEqual(bytes(a),bytes(b)); }
    /**
     * 构造模拟供应商访问上游时使用的 Basic 认证头。
     *
     * @param user 访问账号
     * @param pass 对应口令
     * @return 可直接写入 Authorization 的文本
     */
    private static String basic(String user,String pass) { return "Basic "+Base64.getEncoder().encodeToString(bytes(user+":"+pass)); }
    /**
     * 为指定认证用途登记短期令牌并记录到期时间。
     *
     * @param prefix 区分认证用途的内部前缀
     * @param seconds 有效秒数
     * @return 对外返回的令牌原值
     */
    private String token(String prefix,long seconds) {
        String value = ExampleCredentials.token();
        tokens.put(prefix+value,System.currentTimeMillis()+1000*seconds);
        return value;
    }
    /**
     * 检查令牌是否属于指定用途且未过期。
     *
     * @param prefix 用途前缀
     * @param value 待核验令牌
     * @return 令牌仍在有效期内时为 true
     */
    private boolean valid(String prefix,String value) { return tokens.getOrDefault(prefix+value,0L)>System.currentTimeMillis(); }
    /**
     * 原子登记限时防重放标识，由定时任务清理。
     *
     * @param value 含认证用途的唯一标识
     * @return 该标识首次登记时为 true
     */
    private boolean once(String value) { return tokens.putIfAbsent("used:"+value,System.currentTimeMillis()+180000)==null; }
    /**
     * 计算 Digest 鉴权所需的 SHA-256 摘要。
     *
     * @param text 待计算的认证原文
     * @return 小写十六进制摘要
     * @throws GeneralSecurityException 运行环境无法完成认证所需的密码运算
     */
    private static String sha(String text) throws GeneralSecurityException { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes(text))); }
    /**
     * 用当前模拟来源对应的密钥计算请求认证码。
     *
     * @param source 模拟来源标识
     * @param text 待认证的 UTF-8 原文
     * @return 原始 HMAC-SHA256 字节
     * @throws GeneralSecurityException 运行环境无法完成认证所需的密码运算
     */
    private byte[] mac(String source,String text) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(bytes(key(source)),"HmacSHA256"));
        return mac.doFinal(bytes(text));
    }

    /**
     * 按已路由的模拟来源验证请求头、会话或签名，并在相应协议下检查防重放标识。
     *
     * @param source 模拟来源标识
     * @param x 当前 HTTP 请求及响应上下文
     * @param body 参与校验的请求字段
     * @return 本次请求满足该来源的认证要求时为 true
     * @throws GeneralSecurityException 运行环境无法完成认证所需的密码运算
     */
    private boolean authorized(String source,HttpExchange x,Map<String,Object> body) throws GeneralSecurityException {
        var headers=x.getRequestHeaders();
        String auth=Objects.toString(headers.getFirst("Authorization"),"");
        String path=x.getRequestURI().getRawPath();
        return switch(source) {
            case "court" -> eq(auth,basic("court_client",key("court")));
            case "black" -> eq(auth,"Bearer "+key("black"));
            case "late" -> eq(headers.getFirst("X-Supplier-Key"),key("late"));
            case "income" -> auth.startsWith("Bearer ") && valid("oauth:",auth.substring(7));
            case "credit" -> Arrays.stream(Objects.toString(headers.getFirst("Cookie"),"").split(";"))
                    .map(String::trim).anyMatch(c -> c.startsWith("hscredit_session=") && valid("cookie:",c.substring("hscredit_session=".length())));
            case "multi" -> {
                String ts=Objects.toString(headers.getFirst("X-Request-Time"),""), nonce=Objects.toString(headers.getFirst("X-Request-Nonce"),"");
                if (!ts.matches("[0-9]{13}") || Math.abs(System.currentTimeMillis()-Long.parseLong(ts))>90000 || !nonce.matches("[A-Za-z0-9_-]{16,80}")) yield false;
                String signed="POST\n"+path+"\n"+ts+"\n"+nonce+"\n"+INPUTS.stream().map(k->Objects.toString(body.get(k),"")).collect(Collectors.joining("\n"));
                yield eq(headers.getFirst("X-Request-Signature"),Base64.getEncoder().encodeToString(mac("multi",signed))) && once("multi:"+nonce);
            }
            case "fraud" -> verifyJwt(auth,body.get("request_id"));
            case "pboc" -> verifyDigest(auth,path);
            default -> false;
        };
    }

    /**
     * 校验欺诈接口 JWT 的签名、时间、签发方、受众和业务请求号，单次登记令牌标识。
     *
     * @param auth Authorization 头
     * @param req 正文中的业务请求号
     * @return 全部检查通过且未重放时为 true
     */
    private boolean verifyJwt(String auth,Object req) {
        if (!auth.startsWith("JWT ")) return false;
        try {
            String[] p=auth.substring(4).split("\\.",-1);
            if (p.length!=3 || !"RS256".equals(CanonicalJson.readMap(Base64.getUrlDecoder().decode(p[0])).get("alg"))) return false;
            Signature verifier=Signature.getInstance("SHA256withRSA");
            verifier.initVerify(fraudKey);verifier.update(bytes(p[0]+"."+p[1]));
            if (!verifier.verify(Base64.getUrlDecoder().decode(p[2]))) return false;
            var c=CanonicalJson.readMap(Base64.getUrlDecoder().decode(p[1]));
            long now=System.currentTimeMillis()/1000, iat=((Number)c.get("iat")).longValue(),exp=((Number)c.get("exp")).longValue();
            return now>=iat && now<exp && exp-iat<=120 && "demo-fraud-client".equals(c.get("iss")) && "demo-fraud".equals(c.get("aud"))
                    && req!=null && req.equals(c.get("req")) && c.get("jti") instanceof String id && !id.isBlank() && once("jwt:"+id);
        } catch (RuntimeException | GeneralSecurityException invalid) { return false; }
    }
    /**
     * 核对征信请求的摘要挑战、请求路径和响应值，拒绝重复使用的计数标记。
     *
     * @param auth Authorization 头
     * @param path 请求原始路径
     * @return Digest 验证通过时为 true
     * @throws GeneralSecurityException 运行环境无法完成认证所需的密码运算
     */
    private boolean verifyDigest(String auth,String path) throws GeneralSecurityException {
        if (!auth.startsWith("Digest ")) return false;
        Map<String,String> d=new HashMap<>();Matcher m=DIGEST_MEMBER.matcher(auth.substring(7));
        while(m.find()) d.put(m.group(1),m.group(2)==null?m.group(3):m.group(2));
        String nonce=d.get("nonce"), nc=d.getOrDefault("nc",""), cn=d.getOrDefault("cnonce","");
        if (!"pboc_client".equals(d.get("username")) || !"demo-pboc".equals(d.get("realm")) || !"SHA-256".equalsIgnoreCase(d.get("algorithm"))
                || !path.equals(d.get("uri")) || !"auth".equals(d.get("qop")) || !valid("digest:",nonce) || !nc.matches("[a-fA-F0-9]{8}") || cn.isEmpty()) return false;
        String expected=sha(String.join(":",sha("pboc_client:demo-pboc:"+key("pboc")),nonce,nc,cn,"auth",sha("POST:"+path)));
        return eq(expected,d.get("response")) && once("digest:"+nonce+":"+cn+":"+nc);
    }
    /**
     * 生成短期 Digest 挑战并写入 WWW-Authenticate 响应头。
     *
     * @param x 当前 HTTP 请求及响应上下文
     * @return 与响应头一致的挑战参数
     */
    private Map<String,Object> challenge(HttpExchange x) {
        String nonce=token("digest:",180);
        x.getResponseHeaders().set("WWW-Authenticate","Digest realm=\"demo-pboc\", nonce=\""+nonce+"\", algorithm=SHA-256, qop=\"auth\"");
        return Map.of("realm","demo-pboc","nonce",nonce,"algorithm","SHA-256","qop","auth");
    }
    /**
     * 以 UTF-8 JSON 发送模拟接口响应并禁止缓存。
     *
     * @param x 当前 HTTP 交换对象
     * @param code HTTP 状态码
     * @param obj 待序列化的业务响应
     * @throws IOException 响应写出失败
     */
    private void send(HttpExchange x,int code,Object obj) throws IOException {
        byte[] payload=CanonicalJson.writeBytes(obj);
        x.getResponseHeaders().set("Content-Type","application/json; charset=UTF-8");
        x.getResponseHeaders().set("Cache-Control","no-store");
        x.sendResponseHeaders(code,payload.length);
        x.getResponseBody().write(payload);
    }
    /**
     * 分派模拟认证、同步查询和异步征信请求，检查正文大小、身份及输入后返回协议响应。
     *
     * @param x 当前 HTTP 交换对象，处理结束后关闭
     * @throws IOException 无法读取请求或写出响应
     */
    private void handle(HttpExchange x) throws IOException {
        try {
            String path=x.getRequestURI().getPath();
            if ("/pboc/challenge".equals(path) && Set.of("GET","POST").contains(x.getRequestMethod())) { send(x,200,challenge(x));return; }
            if (!"POST".equals(x.getRequestMethod())) { send(x,405,Map.of("error","method"));return; }
            byte[] raw=x.getRequestBody().readNBytes(65537);
            if (raw.length>65536) {send(x,413,Map.of("error","payload"));return;}
            Map<String,Object> b;
            try {
                String contentType=Objects.toString(x.getRequestHeaders().getFirst("Content-Type"),"");
                if (contentType.startsWith("application/x-www-form-urlencoded") && (path.equals("/oauth/token") || path.equals("/credit/login"))) {
                    b=new LinkedHashMap<>();
                    for (String pair : new String(raw,StandardCharsets.UTF_8).split("&")) {
                        String[] field=pair.split("=",2);
                        if (field.length==2) b.put(URLDecoder.decode(field[0],StandardCharsets.UTF_8),URLDecoder.decode(field[1],StandardCharsets.UTF_8));
                    }
                } else b=CanonicalJson.readMap(raw);
            } catch(IllegalArgumentException e) {send(x,400,Map.of("error","json"));return;}
            if (path.equals("/oauth/token")) {
                if (!"client_credentials".equals(b.get("grant_type")) || !"income_client".equals(b.get("client_id")) || !eq(Objects.toString(b.get("client_secret"),""),key("income"))) {send(x,401,Map.of("error","invalid_client"));return;}
                send(x,200,Map.of("access_token",token("oauth:",300),"expires_in",300,"token_type","Bearer"));return;
            }
            if (path.equals("/credit/login")) {
                if (!"credit_client".equals(b.get("username")) || !eq(Objects.toString(b.get("password"),""),key("credit"))) {send(x,401,Map.of("error","invalid_login"));return;}
                String cookie="hscredit_session="+token("cookie:",300);
                x.getResponseHeaders().set("Set-Cookie",cookie+"; HttpOnly; SameSite=Strict; Max-Age=300; Path=/data/credit");
                send(x,200,Map.of("cookie",cookie,"expires_in",300));return;
            }
            boolean poll=path.equals("/pboc/status");
            String source=poll || path.equals("/pboc/apply") ? "pboc" : path.startsWith("/data/") ? path.substring(6) : "";
            if (!RULES.containsKey(source) || path.equals("/data/pboc")) {send(x,404,Map.of("error","path"));return;}
            if (!authorized(source,x,b)) {if (source.equals("pboc")) challenge(x);send(x,401,Map.of("error","invalid_credentials"));return;}
            if (poll) {status(x,Objects.toString(b.get("serial"),""));return;}
            if (!INPUTS.stream().allMatch(k->b.get(k) instanceof String v && !v.isBlank() && v.length()<=128)) {send(x,400,Map.of("error","missing_input"));return;}
            if (source.equals("pboc")) send(x, 200, apply(b));
            else
                send(
                        x,
                        200,
                        replayableQuery(
                                source, b, x.getRequestHeaders().getFirst("Idempotency-Key")));
        } catch (Exception error) {
            if (error instanceof InterruptedException) Thread.currentThread().interrupt();
            if (x.getResponseCode()==-1) send(x,503,Map.of("code","SUPPLIER_UNAVAILABLE"));
        } finally {x.close();}
    }

    private static final Path RECEIPTS = Path.of("/var/lib/tianshu-example-receipts");
    private final Object[] receiptLocks =
            java.util.stream.IntStream.range(0, 128).mapToObj(i -> new Object()).toArray();

    /**
     * 按来源隔离幂等回执，用业务输入摘要拒绝同键不同请求，新结果按原子文件替换保存。
     *
     * @param source 模拟来源标识
     * @param input 业务输入字段
     * @param key 可选的 Idempotency-Key
     * @return 新取得或已保存的供应商结果
     * @throws Exception 回执读写、身份核对或供应商规则执行失败
     */
    private Map<String, Object> replayableQuery(
            String source, Map<String, Object> input, String key) throws Exception {
        if (key == null) return query(source, input);
        if (!key.matches("[0-9a-fA-F-]{36}")) throw new IllegalArgumentException("无效的供应商幂等标识");
        var business = new LinkedHashMap<String, Object>();
        INPUTS.forEach(name -> business.put(name, input.get(name)));
        String digest =
                com.hengshucredit.rule.server.artifact.Sha256Digests.bytes(
                        CanonicalJson.writeBytes(business));
        // Namespace by the authenticated API. Only a fully committed receipt is returned on replay.
        Path folder = RECEIPTS.resolve(source);
        Files.createDirectories(folder);
        Path path = folder.resolve(key);
        synchronized (receiptLocks[Math.floorMod(key.hashCode(), receiptLocks.length)]) {
            if (Files.exists(path)) {
                var receipt = CanonicalJson.readMap(Files.readAllBytes(path));
                if (!digest.equals(receipt.get("digest")))
                    throw new IllegalArgumentException("供应商幂等标识的请求已变化");
                return CanonicalJson.readMap(CanonicalJson.writeBytes(receipt.get("payload")));
            }
            var payload = query(source, input);
            Path temp = Files.createTempFile(folder, "receipt-", ".tmp");
            try {
                Files.write(
                        temp,
                        CanonicalJson.writeBytes(Map.of("digest", digest, "payload", payload)));
                Files.move(temp, path, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(temp);
            }
            return payload;
        }
    }

    /**
     * 选取约定入参调用对应模拟规则，校验执行成功标记和供应商输出结构。
     *
     * @param source 模拟来源标识
     * @param b 原始业务请求
     * @return 经过协议检查的供应商业务内容
     * @throws Exception 引擎连接或业务响应校验失败
     */
    private Map<String,Object> query(String source, Map<String,Object> b) throws Exception {
        var params=new LinkedHashMap<String,Object>();
        INPUTS.forEach(k->params.put(k,b.get(k)));
        byte[] body =
                CanonicalJson.writeBytes(
                        Map.of(
                                "params",
                                params,
                                "clientAppName",
                                "本地模拟供应商",
                                "traceEnabled",
                                false));
        int start = Math.floorMod(nextEngine.getAndIncrement(), engines.size());
        HttpResponse<byte[]> response = null;
        for (int i = 0; i < engines.size(); i++) {
            String engine = engines.get((start + i) % engines.size());
            var request =
                    HttpRequest.newBuilder(
                                    URI.create(
                                            engine
                                                    + "/api/rule/sync/execute/MOCK_"
                                                    + RULES.get(source)))
                            .timeout(Duration.ofSeconds(20))
                            .header("Content-Type", "application/json")
                            .header("Authorization", basic("demo_supplier_gateway", key("engine")))
                            .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                            .build();
            try {
                response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
                break;
            } catch (java.net.ConnectException unavailable) {
                if (i + 1 == engines.size()) throw unavailable;
            }
        }
        if (response == null) throw new IOException("模拟供应商缺少引擎回调地址");
        var outer=CanonicalJson.readMap(response.body());
        if (response.statusCode()!=200 || !Boolean.TRUE.equals(outer.get("success")) || !(outer.get("data") instanceof Map<?,?> data) || !Boolean.TRUE.equals(data.get("success"))
                || !(data.get("result") instanceof Map<?,?> out) || !(out.get("supplier_payload") instanceof Map<?,?> payload) || !(payload.get(FLAGS.get(source)) instanceof Boolean))
            throw new IOException("模拟供应商规则缺少有效输出");
        return CanonicalJson.readMap(CanonicalJson.write(payload));
    }

    private final java.util.concurrent.ConcurrentMap<
                    String, java.util.concurrent.CompletableFuture<Job>>
            applying = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 将相同业务身份的征信申请合并为同一任务，保留异步结果、就绪时间和计费标记。
     *
     * @param b 待受理的业务字段
     * @return 含受理码、流水号及计费标记的回执
     * @throws Exception 底层取数或等待并发申请失败
     */
    private Map<String, Object> apply(Map<String, Object> b) throws Exception {
        String identity=List.of("request_id","name","idcard_no","mobile_no").stream().map(k->CanonicalJson.write(b.get(k))).collect(Collectors.joining(", ","[","]"));
        String serial=HexFormat.of().formatHex(mac("pboc",identity)).substring(0,32);
        var loading = new java.util.concurrent.CompletableFuture<Job>();
        var other = applying.putIfAbsent(serial, loading);
        Job job;
        if (other != null) job = other.get();
        else
            try {
                synchronized (this) {
                    job = jobs.get(serial);
                }
                if (job == null || System.currentTimeMillis() >= job.expiry()) {
                    var p = query("pboc", b);
                    if (!(p.get("billable") instanceof Boolean billable))
                        throw new IOException("缺少受理计费标志");
                    boolean found = (Boolean) p.get("reportFound");
                    var report = new LinkedHashMap<String, Object>();
                    report.put("serial", serial);
                    report.put("reportFound", found);
                    report.put("report", p.get("report"));
                    long now = System.currentTimeMillis();
                    job =
                            new Job(
                                    now
                                            + (b.get("request_id")
                                                            .toString()
                                                            .startsWith("DEMO-PBOC-RESUME-")
                                                    ? 15000
                                                    : 2500),
                                    now + 3600000,
                                    billable,
                                    found,
                                    Boolean.TRUE.equals(p.get("deliveryFailed"))
                                            ? null
                                            : CanonicalJson.writeBytes(report));
                    synchronized (this) {
                        jobs.put(serial, job);
                    }
                }
                loading.complete(job);
            } catch (Exception | Error failure) {
                loading.completeExceptionally(failure);
                throw failure;
            } finally {
                applying.remove(serial, loading);
            }
        return Map.of("code","0000","serial",serial,"billable",job.billable());
    }
    /**
     * 根据流水号检查征信任务期限和就绪时间，按可用状态返回进度与报告路径。
     *
     * @param x 接收轮询结果的 HTTP 交换对象
     * @param serial 受理返回的流水号
     * @throws IOException 无法写入轮询响应
     */
    private synchronized void status(HttpExchange x,String serial) throws IOException {
        Job job=jobs.get(serial);long now=System.currentTimeMillis();
        if (job==null || now>=job.expiry()) {send(x,404,Map.of("code","UNKNOWN_SERIAL"));return;}
        if (now<job.ready()) {send(x,200,Map.of("code","PENDING","serial",serial));return;}
        if (job.report()==null) {send(x,200,Map.of("code","REPORT_FAILED","serial",serial));return;}
        Path file=REPORTS.resolve(serial+".json");
        if (!Files.exists(file)) {
            // Stage outside the readable directory so SFTP can never observe a partial report.
            Path tmp = Files.createTempFile(REPORTS.getParent().getParent(), ".report-", ".tmp",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            try {
                Files.write(tmp, job.report());
                Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("r--r--r--"));
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE);
            } finally { Files.deleteIfExists(tmp); }
        }
        send(x,200,Map.of("code","READY","serial",serial,"reportFound",job.found(),"report_path","/reports/"+serial+".json"));
    }
}
