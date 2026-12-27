package com.mcphub.nacos;

import com.mcphub.core.ToolUserException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 访问 Nacos HTTP 接口的客户端：多地址按顺序故障转移、超时、登录与令牌缓存、响应读取上限。
 * 令牌放在 Authorization 头里，密码只出现在登录请求的表单里，二者都不进地址、日志和异常信息。
 */
final class NacosHttp implements AutoCloseable {

    // 单个配置的读取上限 1 MB，超过即停止读取
    static final int CONFIG_LIMIT = 1024 * 1024;

    // 列表等 JSON 响应的读取上限；解析时跳过配置内容，内存不随响应变大，上限只挡住异常的超大响应
    static final int JSON_LIMIT = 32 * 1024 * 1024;

    // 错误响应和登录响应只读这么多
    private static final int SMALL_LIMIT = 64 * 1024;

    // 关闭响应前最多再读这么多剩余字节，读到结尾连接才能复用；更多时直接断开
    private static final int DRAIN_LIMIT = 64 * 1024;

    // 网关或负载均衡返回的这些状态码说明该地址暂不可用，换下一个地址重试
    private static final Set<Integer> GATEWAY_ERRORS = Set.of(502, 503, 504);

    // 重新登录后仍被 403 拒绝时返回给调用方的文案
    static final String NO_ACCESS = "账号无权访问该命名空间或资源";

    // 返回给调用方的 Nacos 错误描述最长字符数
    private static final int MAX_DETAIL = 300;

    // 抹地址前先把错误描述截到这么多字符，抹完再按 MAX_DETAIL 截断
    private static final int SCRUB_WINDOW = 2048;

    // 令牌在过期前 1 分钟就不再使用
    private static final long EXPIRY_MARGIN_NANOS = TimeUnit.MINUTES.toNanos(1);

    // 登录响应没有有效期时按 Nacos 默认的 5 小时处理
    private static final long DEFAULT_TTL_SECONDS = 18000;

    // 消息里的 IPv4 地址（可带端口）
    private static final Pattern IPV4 =
            Pattern.compile("(?<![\\d.])\\d{1,3}(?:\\.\\d{1,3}){3}(?::\\d{1,5})?(?![\\d.])");

    // 消息里的 IPv6 地址：完整的 8 段写法或带 :: 的缩写；12:30:45 这类时间不会命中
    private static final Pattern IPV6 = Pattern.compile("(?<![\\w:.])(?:(?:[0-9A-Fa-f]{1,4}:){7}[0-9A-Fa-f]{1,4}"
            + "|(?:[0-9A-Fa-f]{1,4}(?::[0-9A-Fa-f]{1,4})*)?::(?:[0-9A-Fa-f]{1,4}(?::[0-9A-Fa-f]{1,4})*)?)"
            + "(?:%[\\w.]+)?(?![\\w:])");

    // 主机名在消息里的边界：前后不能紧挨着主机名字符
    private static final String HOST_CHARS = "[A-Za-z0-9._-]";

    // 故障转移时每个地址至少给这么多时间等响应头
    private static final long MIN_ATTEMPT_NANOS = TimeUnit.MILLISECONDS.toNanos(200);

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    // 各个地址的根路径，形如 http://host:port/nacos，由连接器按校验过的部分构造
    private final List<URI> bases;
    // 未配置账号时为 null，不登录
    private final String username;
    private final String password;
    // 登录接口路径，2.x 和 3.x 不同
    private final String loginPath;
    private final int timeoutSeconds;
    private final HttpClient client;
    // 上次请求成功的地址下标，下次从它开始
    private final AtomicInteger preferred = new AtomicInteger();
    // 登录串行进行，避免并发请求同时登录
    private final ReentrantLock loginLock = new ReentrantLock();
    private volatile Token token;
    // 已确认无权限的令牌：用它再收到 403 时直接返回无权限，不再重新登录，换了令牌后失效。
    // 代价：Nacos 对失效的令牌也可能返回 403（如服务端重启后换了签名密钥），这个令牌被记住后，
    // 在本地缓存到期（登录响应里的有效期，默认 5 小时，提前 1 分钟换）或遇到 401 重登之前，
    // 调用都会得到「无权访问」而不会自动恢复；账号补授权后不受影响（请求直接成功，不经过这里）
    private volatile Token forbidden;
    // 要从错误信息里抹掉的主机名、IP 和端口
    private final List<String> addressParts = new ArrayList<>();
    // 当前线程这次工具调用的截止时刻（System.nanoTime），没有时每个请求单独计时
    private final ThreadLocal<Long> deadline = new ThreadLocal<>();

    /**
     * 创建客户端，不发起连接。
     *
     * @param bases          各地址的根路径（含 contextPath），按故障转移顺序排列
     * @param username       账号，空白表示不鉴权
     * @param password       密码
     * @param loginPath      登录接口路径
     * @param timeoutSeconds 一次工具调用（含翻页、登录、重试、故障转移）的总时限秒数
     */
    NacosHttp(List<URI> bases, String username, String password, String loginPath, int timeoutSeconds) {
        if (bases == null || bases.isEmpty()) {
            throw new IllegalArgumentException("Nacos 数据源缺少 serverAddr 配置");
        }
        this.bases = List.copyOf(bases);
        this.username = username == null || username.isBlank() ? null : username.trim();
        this.password = password == null ? "" : password;
        this.loginPath = loginPath;
        this.timeoutSeconds = Math.max(1, timeoutSeconds);
        // 不跟随重定向，防止令牌被带到别的地址
        this.client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(this.timeoutSeconds))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        for (URI b : this.bases) {
            String host = b.getHost();
            // IPv6 地址同时去掉方括号的写法
            // IPv6 由通用规则抹掉
            if (!host.startsWith("[")) {
                addressParts.add(host);
            }
            addressParts.add(String.valueOf(b.getPort()));
        }
        // 先替换长的，避免短串先替换后长串匹配不上
        addressParts.sort((x, y) -> y.length() - x.length());
    }

    /**
     * 读取文本响应。状态码 401、403 已在内部处理（重新登录一次后重试），其余状态码原样交给调用方判断。
     *
     * @param path     接口路径（contextPath 之后的部分）
     * @param query    查询参数，值为 null 的不发送
     * @param maxBytes 读取上限，超过即停止读取并标记截断
     * @return 响应
     */
    Text text(String path, Map<String, String> query, int maxBytes) {
        return exchange(path, query, r -> {
            Bounded b = r.readBounded(maxBytes);
            return new Text(r.status, r.headers, decode(b.bytes(), b.truncated()), b.truncated());
        });
    }

    /**
     * 读取 JSON 响应，解析时跳过指定字段（不读入内存）。
     *
     * @param path       接口路径
     * @param query      查询参数
     * @param skipFields 跳过的字段名，如配置内容 content
     * @return 解析后的树
     * @throws ToolUserException 状态码 400（Nacos 认为参数不合法），信息为抹掉地址后的错误描述
     * @throws StatusException   其他非 2xx 状态码
     */
    JsonNode json(String path, Map<String, String> query, Set<String> skipFields) {
        return exchange(path, query, r -> {
            if (r.status / 100 != 2) {
                Bounded b = r.readBounded(SMALL_LIMIT);
                throw failure(r.status, decode(b.bytes(), b.truncated()));
            }
            try (JsonParser p = MAPPER.createParser(r.stream(JSON_LIMIT))) {
                JsonToken t = p.nextToken();
                return t == null ? NODES.missingNode() : tree(p, t, skipFields);
            } catch (JacksonException e) {
                // 超过上限或超时在流里抛出，Jackson 会把它包起来
                if (e.getCause() instanceof IOException io) {
                    throw io;
                }
                throw new IllegalStateException("Nacos 返回的 JSON 无法解析", e);
            }
        });
    }

    /**
     * 按状态码把 Nacos 的错误响应转成异常：400 是调用方参数问题，返回描述文本；其余不返回给调用方。
     *
     * @param status 状态码
     * @param body   响应正文
     * @return 待抛出的异常
     */
    RuntimeException failure(int status, String body) {
        String detail = describe(body);
        if (status == 400) {
            return new ToolUserException("Nacos 拒绝了请求：" + detail);
        }
        return new StatusException(status, detail);
    }

    /**
     * 从 Nacos 的错误响应里取描述文本：JSON 取 data 或 message，否则取原文；抹掉地址和账号，限制长度。
     *
     * @param body 响应正文
     * @return 描述文本
     */
    String describe(String body) {
        String text = body == null ? "" : body.strip();
        if (text.startsWith("{")) {
            try {
                JsonNode n = MAPPER.readTree(text);
                // 3.x 的 data 是具体原因，message 是分类；Spring 默认错误页用 message
                JsonNode d = n.get("data");
                JsonNode m = n.get("message");
                if (d != null && d.isString() && !d.asString().isBlank()) {
                    text = d.asString();
                } else if (m != null && m.isString() && !m.asString().isBlank()) {
                    text = m.asString();
                }
            } catch (JacksonException e) {
                // 不是合法 JSON 时按原文处理
            }
        }
        text = text.replaceAll("\\s+", " ").strip();
        // 先截到抹地址所需的长度再抹：超长正文（如几 KB 的 a:a:…）会让 IPv6 规则递归过深；
        // 截断处退到最近的分隔符，不留半截地址（半截的认不出来，抹不掉）
        if (text.length() > SCRUB_WINDOW) {
            int cut = SCRUB_WINDOW;
            while (cut > 0 && isAddressChar(text.charAt(cut - 1))) {
                cut--;
            }
            text = text.substring(0, cut > 0 ? cut : SCRUB_WINDOW);
        }
        text = scrub(text);
        if (text.length() > MAX_DETAIL) {
            text = text.substring(0, MAX_DETAIL) + "…";
        }
        return text.isEmpty() ? "（无错误描述）" : text;
    }

    // 可能出现在主机名、IPv4、IPv6（含方括号和 % 区域）地址里的字符
    private static boolean isAddressChar(char c) {
        return c < 128 && (Character.isLetterOrDigit(c) || ".-_:%[]".indexOf(c) >= 0);
    }

    /**
     * 抹掉文本里出现的配置地址（主机名、IP、端口）、任意 IPv4 地址和账号。
     *
     * @param text 原文
     * @return 抹掉后的文本
     */
    String scrub(String text) {
        String out = IPV6.matcher(IPV4.matcher(text).replaceAll("***")).replaceAll("***");
        for (String part : addressParts) {
            // 端口只按完整数字替换；主机名只按完整的主机名记号替换，nacos-server、nacos.core 这类不动，句末的点不算主机名的一部分
            String regex = part.chars().allMatch(Character::isDigit)
                    ? "(?<!\\d)" + Pattern.quote(part) + "(?!\\d)"
                    : "(?<!" + HOST_CHARS + ")" + Pattern.quote(part) + "(?![A-Za-z0-9_-])(?!\\.[A-Za-z0-9_-])";
            out = Pattern.compile(regex, Pattern.CASE_INSENSITIVE).matcher(out)
                    .replaceAll(Matcher.quoteReplacement("***"));
        }
        if (username != null) {
            // 账号按完整单词抹掉，避免把普通单词里的片段也替换掉
            out = Pattern.compile("(?<![\\w-])" + Pattern.quote(username) + "(?![\\w-])").matcher(out)
                    .replaceAll("***");
        }
        return out;
    }

    /**
     * 把一次工具调用里的所有请求（翻页、按集群查询、登录、重试）放进同一个总时限。可以嵌套，以最外层为准。
     *
     * @param body 一次工具调用要做的查询
     * @param <T>  结果类型
     * @return 查询结果
     */
    <T> T within(Supplier<T> body) {
        if (deadline.get() != null) {
            return body.get();
        }
        deadline.set(System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds));
        try {
            return body.get();
        } finally {
            deadline.remove();
        }
    }

    // 本次请求的截止时刻：在 within 里用调用级的，否则从现在起算
    private long deadline() {
        Long d = deadline.get();
        return d != null ? d : System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
    }

    @Override
    public void close() {
        // 立即中断进行中的请求
        client.shutdownNow();
    }

    // ---------- 请求、登录与故障转移 ----------

    // 发一次 GET：需要时先登录；401、403 时重新登录一次再试。同一令牌只因 403 重登一次：
    // 重登后仍 403 是账号没有权限，返回使用者错误并记住，直到令牌更换；仍 401 返回通用错误
    private <T> T exchange(String path, Map<String, String> query, Handler<T> handler) {
        long dl = deadline();
        Token t = username == null ? null : validToken(dl);
        Resp r = send((base, wait) -> get(base, path, query, t, wait), dl, NacosHttp::queryUnavailable);
        if (isAuthFailure(r.status)) {
            int first = r.status;
            r.discard();
            if (username == null) {
                throw new IllegalStateException("Nacos 服务端要求鉴权（HTTP " + first + "），数据源没有配置账号");
            }
            if (first == 403 && t != null && t == forbidden) {
                throw new ToolUserException(NO_ACCESS);
            }
            Token fresh = login(t, dl);
            r = send((base, wait) -> get(base, path, query, fresh, wait), dl, NacosHttp::queryUnavailable);
            if (isAuthFailure(r.status)) {
                int second = r.status;
                r.discard();
                if (second == 403) {
                    forbidden = fresh;
                    throw new ToolUserException(NO_ACCESS);
                }
                throw new IllegalStateException("Nacos 鉴权失败（HTTP " + second + "），重新登录后仍被拒绝，请检查账号权限");
            }
        }
        try (Resp resp = r) {
            return handler.handle(resp);
        } catch (IOException e) {
            throw readFailure(r, e);
        }
    }

    // 401 是令牌无效或过期；Nacos 在令牌无效和无权限时也会返回 403
    private static boolean isAuthFailure(int status) {
        return status == 401 || status == 403;
    }

    // 取未到过期前 1 分钟的缓存令牌，没有就登录
    private Token validToken(long dl) {
        Token t = token;
        if (t != null && System.nanoTime() - t.expiresAt() < 0) {
            return t;
        }
        return login(t, dl);
    }

    // 登录并缓存令牌；stale 是已失效的令牌，其他线程已经换成新令牌时直接用新的
    private Token login(Token stale, long dl) {
        // 翻页或重试可能已经用掉一部分预算，等待其他调用登录也只能用剩余时间。
        long remaining = dl - System.nanoTime();
        try {
            if (remaining <= 0 || !loginLock.tryLock(remaining, TimeUnit.NANOSECONDS)) {
                throw timeout();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Nacos 请求被中断", e);
        }
        try {
            Token cur = token;
            if (cur != null && cur != stale && System.nanoTime() - cur.expiresAt() < 0) {
                return cur;
            }
            String form = "username=" + URLEncoder.encode(username, StandardCharsets.UTF_8)
                    + "&password=" + URLEncoder.encode(password, StandardCharsets.UTF_8);
            // 登录请求的任何 5xx 都换下一个地址，全部失败时报服务不可用，而不是提示检查账号密码
            Resp r = send((base, wait) -> HttpRequest.newBuilder(uri(base, loginPath, Map.of()))
                    .timeout(wait)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(form))
                    .build(), dl, resp -> resp.statusCode() / 100 == 5);
            Bounded b;
            try (r) {
                b = r.readBounded(SMALL_LIMIT);
            } catch (IOException e) {
                throw readFailure(r, e);
            }
            if (r.status != 200) {
                // 登录失败的原文可能带账号，不放进异常
                throw new IllegalStateException("Nacos 登录失败（HTTP " + r.status + "），请检查账号和密码");
            }
            String value;
            long ttl;
            try {
                JsonNode n = MAPPER.readTree(b.bytes());
                JsonNode at = n.get("accessToken");
                value = at == null || !at.isString() ? null : at.asString();
                JsonNode tt = n.get("tokenTtl");
                ttl = tt != null && tt.canConvertToLong() ? tt.asLong() : DEFAULT_TTL_SECONDS;
            } catch (JacksonException e) {
                throw new IllegalStateException("Nacos 登录响应无法解析");
            }
            if (value == null || value.isBlank()) {
                throw new IllegalStateException("Nacos 登录响应里没有令牌");
            }
            // 有效期不足 1 分钟的令牌只用于本次请求，下次重新登录
            long expiresAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(Math.max(0, ttl)) - EXPIRY_MARGIN_NANOS;
            Token fresh = new Token(value, expiresAt);
            token = fresh;
            return fresh;
        } finally {
            loginLock.unlock();
        }
    }

    // 构造 GET 请求，令牌放在 Authorization 头里
    private HttpRequest get(URI base, String path, Map<String, String> query, Token t, Duration wait) {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri(base, path, query))
                .timeout(wait)
                .GET();
        if (t != null) {
            b.header("Authorization", "Bearer " + t.value());
        }
        return b.build();
    }

    // 根路径加接口路径加编码后的查询串；查询值逐个编码，不能拼出额外参数
    private static URI uri(URI base, String path, Map<String, String> query) {
        StringJoiner q = new StringJoiner("&");
        for (Map.Entry<String, String> e : query.entrySet()) {
            if (e.getValue() != null) {
                q.add(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "="
                        + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
            }
        }
        String s = base + path + (q.length() == 0 ? "" : "?" + q);
        return URI.create(s);
    }

    /**
     * 查询请求的响应是否说明该地址暂不可用：网关错误 502、503、504，或网关返回 200 的网页（如维护页、登录页）。
     * Nacos 自己的接口不会返回 text/html（2.x 的配置内容即使是 html 类型也按 text/plain 返回）。
     *
     * @param resp 响应
     * @return 是否换下一个地址
     */
    static boolean queryUnavailable(HttpResponse<?> resp) {
        int status = resp.statusCode();
        if (GATEWAY_ERRORS.contains(status)) {
            return true;
        }
        return status / 100 == 2 && resp.headers().firstValue("Content-Type")
                .map(v -> v.toLowerCase(java.util.Locale.ROOT).startsWith("text/html")).orElse(false);
    }

    // 从上次成功的地址开始依次尝试；连不上、等不到响应或服务端暂不可用都换下一个（都是只读请求，重发无副作用），
    // 剩余时间在还没试的地址间平分；失败的地址不再作为下次的首选
    private Resp send(BiFunction<URI, Duration, HttpRequest> request, long dl,
                      Predicate<HttpResponse<?>> unavailable) {
        int n = bases.size();
        int start = preferred.get();
        Exception last = null;
        boolean timedOut = false;
        // 最后一个暂不可用的响应的说明，只进异常信息，不含响应内容
        String unavailableStatus = null;
        for (int i = 0; i < n; i++) {
            long remaining = dl - System.nanoTime();
            if (remaining <= 0) {
                throw timeout();
            }
            int idx = (start + i) % n;
            long share = Math.min(remaining, Math.max(remaining / (n - i), MIN_ATTEMPT_NANOS));
            try {
                HttpResponse<InputStream> resp = client.send(request.apply(bases.get(idx), Duration.ofNanos(share)),
                        HttpResponse.BodyHandlers.ofInputStream());
                if (unavailable.test(resp)) {
                    unavailableStatus = resp.statusCode() / 100 == 2 ? "返回了网页而不是接口数据"
                            : "HTTP " + resp.statusCode();
                    // 已根据响应头决定换地址，不等待网关传完错误页，以免耗尽其余地址的时间。
                    resp.body().close();
                } else {
                    preferred.set(idx);
                    return new Resp(resp, dl);
                }
            } catch (HttpConnectTimeoutException | ConnectException e) {
                last = e;
            } catch (HttpTimeoutException e) {
                timedOut = true;
                last = e;
            } catch (IOException e) {
                last = e;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Nacos 请求被中断", e);
            }
            preferred.compareAndSet(idx, (idx + 1) % n);
        }
        if (timedOut) {
            throw timeout();
        }
        if (unavailableStatus != null) {
            throw new IllegalStateException("Nacos 服务暂不可用（" + unavailableStatus + "），请稍后重试或联系 Nacos 管理员");
        }
        // 原始异常只作为 cause 进服务端日志
        throw new IllegalStateException("Nacos 所有地址都连接失败", last);
    }

    private ToolUserException timeout() {
        return new ToolUserException("Nacos 请求超时（超过 " + timeoutSeconds + " 秒）");
    }

    // 读取响应体失败：超时返回用户错误，其他按连接问题处理
    private RuntimeException readFailure(Resp r, IOException e) {
        if (r.timedOut()) {
            return timeout();
        }
        if (e instanceof LimitExceeded) {
            return new ToolUserException("Nacos 返回的数据超过 " + JSON_LIMIT / 1024 / 1024 + " MB，请缩小查询范围或减小 size");
        }
        return new IllegalStateException("读取 Nacos 响应失败", e);
    }

    // ---------- 响应读取 ----------

    // 按 UTF-8 解码；截断时丢掉末尾不完整的多字节字符
    private static String decode(byte[] bytes, boolean truncated) {
        int end = bytes.length;
        if (truncated) {
            end = completeUtf8Length(bytes);
        }
        return new String(bytes, 0, end, StandardCharsets.UTF_8);
    }

    // 末尾完整字符的字节数：找到最后一个起始字节，看它的后续字节是否齐全
    private static int completeUtf8Length(byte[] b) {
        int n = b.length;
        for (int i = n - 1; i >= 0 && i >= n - 4; i--) {
            int c = b[i] & 0xFF;
            // 后续字节 10xxxxxx，继续往前找
            if ((c & 0xC0) == 0x80) {
                continue;
            }
            int need = c < 0x80 ? 1 : (c & 0xE0) == 0xC0 ? 2 : (c & 0xF0) == 0xE0 ? 3 : (c & 0xF8) == 0xF0 ? 4 : 1;
            return i + need <= n ? n : i;
        }
        return n;
    }

    // 递归构造 JSON 树，跳过指定字段的值（字符串值不会被读入内存）
    private static JsonNode tree(JsonParser p, JsonToken t, Set<String> skip) {
        switch (t) {
            case START_OBJECT -> {
                ObjectNode o = NODES.objectNode();
                for (JsonToken k = p.nextToken(); k == JsonToken.PROPERTY_NAME; k = p.nextToken()) {
                    String name = p.currentName();
                    JsonToken v = p.nextToken();
                    if (skip.contains(name)) {
                        p.skipChildren();
                        continue;
                    }
                    o.set(name, tree(p, v, skip));
                }
                return o;
            }
            case START_ARRAY -> {
                ArrayNode a = NODES.arrayNode();
                for (JsonToken v = p.nextToken(); v != JsonToken.END_ARRAY; v = p.nextToken()) {
                    a.add(tree(p, v, skip));
                }
                return a;
            }
            case VALUE_STRING -> {
                return NODES.stringNode(p.getString());
            }
            case VALUE_NUMBER_INT -> {
                return p.getNumberType() == JsonParser.NumberType.BIG_INTEGER
                        ? NODES.numberNode(p.getBigIntegerValue()) : NODES.numberNode(p.getLongValue());
            }
            case VALUE_NUMBER_FLOAT -> {
                return NODES.numberNode(p.getDoubleValue());
            }
            case VALUE_TRUE, VALUE_FALSE -> {
                return NODES.booleanNode(t == JsonToken.VALUE_TRUE);
            }
            default -> {
                return NODES.nullNode();
            }
        }
    }

    /**
     * 文本响应。
     *
     * @param status    状态码
     * @param headers   响应头
     * @param body      正文（截断时已去掉末尾不完整的字符）
     * @param truncated 是否因超过读取上限而截断
     */
    record Text(int status, HttpHeaders headers, String body, boolean truncated) {
    }

    /**
     * Nacos 返回了 400、401、403 以外的错误状态码，信息只进服务端日志。
     */
    static final class StatusException extends IllegalStateException {

        private final int status;
        private final String detail;

        StatusException(int status, String detail) {
            super("Nacos 返回 HTTP " + status + "：" + detail);
            this.status = status;
            this.detail = detail;
        }

        int status() {
            return status;
        }

        String detail() {
            return detail;
        }
    }

    // 令牌和它不再使用的时刻（System.nanoTime）
    record Token(String value, long expiresAt) {

        // 不输出令牌本身
        @Override
        public String toString() {
            return "Token[******]";
        }
    }

    // 读到上限内的字节
    private record Bounded(byte[] bytes, boolean truncated) {
    }

    // 处理一个已拿到状态码的响应
    @FunctionalInterface
    private interface Handler<T> {
        T handle(Resp r) throws IOException;
    }

    // JSON 响应超过读取上限
    private static final class LimitExceeded extends IOException {
        LimitExceeded() {
            super("响应超过读取上限");
        }
    }

    // 一个响应：读取响应体受调用的总时限约束，到点由定时任务关闭流，读取方据此报超时
    private static final class Resp implements AutoCloseable {

        final int status;
        final HttpHeaders headers;
        private final InputStream in;
        // 正常关闭完成为 false，超时完成为 true。先完成的一方负责关流。
        private final CompletableFuture<Boolean> expired = new CompletableFuture<>();
        // 响应体太大、只读了一部分时为 true，关闭时不再读剩余内容
        private volatile boolean abandoned;

        Resp(HttpResponse<InputStream> resp, long deadline) {
            this.status = resp.statusCode();
            this.headers = resp.headers();
            this.in = resp.body();
            long wait = Math.max(0, deadline - System.nanoTime());
            // 正常读完时取消定时任务，避免长超时下每个已完成的请求仍持有响应流和缓冲区。
            expired.completeOnTimeout(true, wait, TimeUnit.NANOSECONDS).thenAccept(timeout -> {
                if (timeout) {
                    CompletableFuture.runAsync(this::closeStream);
                }
            });
        }

        private boolean timedOut() {
            return expired.getNow(false);
        }

        // 读到上限为止，超过上限的部分不再读取
        Bounded readBounded(int max) throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(max, 64 * 1024));
            byte[] buf = new byte[16 * 1024];
            boolean truncated = false;
            while (true) {
                int r = in.read(buf);
                checkTimeout();
                if (r < 0) {
                    break;
                }
                int room = max - out.size();
                if (r > room) {
                    out.write(buf, 0, room);
                    truncated = true;
                    abandoned = true;
                    break;
                }
                out.write(buf, 0, r);
            }
            return new Bounded(out.toByteArray(), truncated);
        }

        // 带上限和时限的流，超过上限抛出 LimitExceeded
        InputStream stream(long max) {
            return new InputStream() {
                private long count;

                @Override
                public int read() throws IOException {
                    byte[] one = new byte[1];
                    int r = read(one, 0, 1);
                    return r < 0 ? -1 : one[0] & 0xFF;
                }

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    int r = in.read(b, off, len);
                    checkTimeout();
                    if (r > 0) {
                        count += r;
                        if (count > max) {
                            abandoned = true;
                            throw new LimitExceeded();
                        }
                    }
                    return r;
                }
            };
        }

        private void checkTimeout() throws IOException {
            if (timedOut()) {
                throw new IOException("读取 Nacos 响应超时");
            }
        }

        @Override
        public void close() {
            if (expired.isDone()) {
                return;
            }
            // 读到结尾连接才能复用：剩余内容在小上限内就读完（如 JSON 之后的换行和分块传输的结束块），
            // 超过上限或响应体本来就很大时直接断开
            if (!abandoned) {
                drain();
            }
            discard();
        }

        // 鉴权失败时直接放弃正文，把剩余时间留给重登和重试。
        private void discard() {
            if (expired.complete(false)) {
                closeStream();
            }
        }

        // 读掉剩余内容，最多 DRAIN_LIMIT 字节；超时由定时任务关闭流打断
        private void drain() {
            byte[] buf = new byte[8 * 1024];
            long left = DRAIN_LIMIT;
            try {
                for (int r; left > 0 && (r = in.read(buf, 0, (int) Math.min(buf.length, left))) >= 0; ) {
                    left -= r;
                }
            } catch (IOException ignored) {
                // 读不下去就直接关闭
            }
        }

        private void closeStream() {
            try {
                // 没读完就关闭会断开连接，剩余内容不再传输
                in.close();
            } catch (IOException ignored) {
                // 关闭失败不影响结果
            }
        }
    }

    // 仅供调试时查看配置的地址数量，不含地址本身
    @Override
    public String toString() {
        return "NacosHttp[" + bases.size() + " 个地址, 鉴权=" + (username != null) + "]";
    }

    // 查询参数按插入顺序保存，值为 null 的不发送
    static Map<String, String> query(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return m;
    }
}
