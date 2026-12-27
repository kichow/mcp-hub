package com.mcphub.server.admin;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.mcphub.core.Connector;
import com.mcphub.core.ConnectorHandle;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.Env;
import com.mcphub.core.FieldSpec;
import com.mcphub.core.GuardOverrides;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.MaskRule;
import com.mcphub.server.HubConfigValidation;
import com.mcphub.server.HubProperties;
import com.mcphub.server.SecretRedaction;
import com.mcphub.server.runtime.ConnectorRegistry;
import com.mcphub.server.runtime.DatasourceRuntime;
import com.mcphub.server.store.AdminLogRepository;
import com.mcphub.server.store.AdminRow;
import com.mcphub.server.store.DatasourceRepository;
import com.mcphub.server.store.PermissionRepository;
import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 数据源管理：按连接器的字段描述校验、保留未改动的密文、写操作日志，并让本实例立即生效。
 */
@Service
public class DatasourceService {

    private static final Logger LOG = LoggerFactory.getLogger(DatasourceService.class);
    private static final Pattern CODE = Pattern.compile("^[a-z0-9][a-z0-9-]{1,63}$");
    private static final int MAX_NAME = 128;
    private static final int MAX_REMARK = 512;
    // 数据源可覆盖的行数上限的最大值
    private static final int MAX_ROWS_CAP = HubConfigValidation.MAX_ROWS_CAP;
    // 数据源可覆盖的超时秒数的最大值，hub.retire-grace、hub.idle-timeout 按它留足余量
    private static final int MAX_TIMEOUT_SECONDS = HubConfigValidation.MAX_TIMEOUT_SECONDS;
    // 测试连接（打开并探测）的超时
    private static final int TEST_TIMEOUT_SECONDS = 10;
    // 连通之后检查账号权限的时限，单独计算，不占用连接的超时；超时只是放弃检查，连接结果仍是成功
    static final int PRIVILEGE_CHECK_TIMEOUT_SECONDS = 5;
    // 操作日志只记录动作，不记录密文值。
    private static final String SECRET_CHANGED = "已修改";
    private static final String SECRET_CLEARED = "已清除";
    private static final String SECRET_REENTRY = "该数据源的密码需要重新填写";
    private static final String ENDPOINT_CHANGED = "修改了连接地址或账号，请重新填写密码";
    private static final String CONFLICT = "数据源已被他人修改，请刷新后重试";
    // 操作日志里数据源的对象类型
    private static final String TARGET_TYPE = "DATASOURCE";

    /** 修改时 version 必填。clearSecrets 仅用于明确移除已保存的可选凭据，留空仍沿用旧值。 */
    public record DatasourceRequest(String code, String name, String type, String env, String remark,
                                    Map<String, String> config, Map<String, String> secrets, List<String> clearSecrets,
                                    GuardOverrides guard, Long version) {
    }

    /** 测试连接按保存时相同的规则合并凭据，clearSecrets 只影响本次测试。 */
    public record TestRequest(Long id, String type, String env, Map<String, String> config,
                              Map<String, String> secrets, List<String> clearSecrets, GuardOverrides guard) {
    }

    /** 测试连接的结果；warnings 是连接成功时给管理员的提示（如账号有写权限），没有或连接失败时为空数组。 */
    public record TestResult(boolean ok, String message, long elapsedMs, List<String> warnings) {

        static TestResult failed(String message, long elapsedMs) {
            return new TestResult(false, message, elapsedMs, List.of());
        }
    }

    /** 数据源的对外视图，不含任何密文值；loadError 不为空表示库里这一行读不出来，需要重新填写全部字段后保存。 */
    public record DatasourceView(long id, String code, String name, String type, String env, String remark,
                                 Map<String, String> config, Map<String, Boolean> secretsSet, GuardOverrides guard,
                                 boolean enabled, boolean needsSecretReentry, long version, Instant createdAt,
                                 Instant updatedAt, String loadError) {
    }

    /** 数据源详情：列表视图的字段平铺在同一层，另带 updatedBy（最近一次操作该数据源的管理员登录名，没有记录时为 null）。 */
    public record DatasourceDetail(@JsonUnwrapped DatasourceView view, String updatedBy) {
    }

    private final DatasourceRepository datasources;
    private final ConnectorRegistry registry;
    private final DatasourceRuntime runtime;
    private final AdminLogRepository adminLog;
    private final HubProperties props;
    // 测试连接时看这个数据源是否已有人被允许写
    private final PermissionRepository permissions;
    // 变更与操作日志放在同一事务
    private final TransactionTemplate tx;
    // 测试连接放到独立线程里跑，才能限时
    private final ExecutorService tester = Executors.newVirtualThreadPerTaskExecutor();

    @PreDestroy
    void shutdown() {
        tester.shutdownNow();
    }

    public DatasourceService(DatasourceRepository datasources, ConnectorRegistry registry, DatasourceRuntime runtime,
                             AdminLogRepository adminLog, HubProperties props, PermissionRepository permissions,
                             TransactionTemplate tx) {
        this.datasources = datasources;
        this.registry = registry;
        this.runtime = runtime;
        this.adminLog = adminLog;
        this.props = props;
        this.permissions = permissions;
        this.tx = tx;
    }

    /**
     * 按类型、环境、关键字（匹配编码或名称）筛选数据源。
     */
    public List<DatasourceView> list(String type, String env, String q) {
        Env wanted = blank(env) ? null : parseEnv(env);
        String keyword = blank(q) ? null : q.trim().toLowerCase(Locale.ROOT);
        return datasources.search(blank(type) ? null : type, wanted, keyword).stream().map(this::view).toList();
    }

    public DatasourceView get(long id) {
        return view(require(id));
    }

    /**
     * 数据源详情；上次修改人取操作日志里该数据源最近一条记录，新建也算一次修改。
     */
    public DatasourceDetail detail(long id) {
        DatasourceView view = get(id);
        return new DatasourceDetail(view, adminLog.lastAdminUsername(TARGET_TYPE, id).orElse(null));
    }

    /**
     * 新增数据源。
     */
    public DatasourceView create(DatasourceRequest req, AdminRow admin) {
        String code = req.code();
        // 编码格式限定后才可能进入工具调用和审计
        if (code == null || !CODE.matcher(code).matches()) {
            throw ApiException.badRequest("编码只能由小写字母、数字和连字符组成，以字母或数字开头，长度 2 到 64");
        }
        Connector connector = connector(req.type());
        Env env = parseEnv(req.env());
        String name = checkName(req.name());
        String remark = checkRemark(req.remark());
        GuardOverrides guard = checkGuard(req.guard());
        Map<String, String> config = checkConfig(connector, req.config());
        var secrets = mergeSecrets(connector, req.secrets(), null, config, req.clearSecrets());
        // 编码永不复用：只要库里出现过就冲突
        if (datasources.existsByCode(code)) {
            throw ApiException.conflict("数据源编码 " + code + " 已存在");
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("code", code);
        detail.put("name", name);
        detail.put("type", connector.type());
        detail.put("env", env.code());
        detail.put("remark", remark);
        detail.put("config", config);
        detail.put("secrets", secrets.marks());
        detail.put("guard", guard);
        long id = tx.execute(status -> {
            long newId = datasources.insert(new DatasourceDef(0, code, name, connector.type(), env, remark, config,
                    secrets.values(), guard, true, false, 0));
            adminLog.insert(admin.id(), admin.operatorName(), "DATASOURCE_CREATE", TARGET_TYPE, newId, detail);
            return newId;
        });
        refreshAfterCommit();
        return get(id);
    }

    /**
     * 修改数据源；编码和类型不可改，密文字段留空表示保留原值。
     */
    public DatasourceView update(long id, DatasourceRequest req, AdminRow admin) {
        DatasourceRepository.Stored stored = require(id);
        DatasourceDef old = stored.def();
        if (!old.code().equals(req.code())) {
            throw ApiException.badRequest("数据源编码不可修改");
        }
        if (!old.type().equals(req.type())) {
            throw ApiException.badRequest("数据源类型不可修改");
        }
        // 乐观锁：必须带上读取时的版本号，与库里不一致说明期间被别人改过
        if (req.version() == null) {
            throw ApiException.badRequest("缺少 version（读取数据源时返回的版本号）");
        }
        if (req.version() != old.version()) {
            throw ApiException.versionConflict(CONFLICT);
        }
        Connector connector = connector(old.type());
        Env env = parseEnv(req.env());
        String name = checkName(req.name());
        String remark = checkRemark(req.remark());
        GuardOverrides guard = checkGuard(req.guard());
        Map<String, String> config = checkConfig(connector, req.config());
        // 仓库的 update 在密文为空时会清空密文列，所以这里必须传合并后的完整密文
        var secrets = mergeSecrets(connector, req.secrets(), old, config, req.clearSecrets());
        Map<String, Object> detail = new LinkedHashMap<>();
        diff(detail, "name", old.name(), name);
        diff(detail, "env", old.env() == null ? stored.rawEnv() : old.env().code(), env.code());
        diff(detail, "remark", old.remark(), remark);
        diff(detail, "guard", old.guard(), guard);
        Map<String, Object> configDiff = new LinkedHashMap<>();
        Set<String> keys = new LinkedHashSet<>(old.config().keySet());
        keys.addAll(config.keySet());
        for (String k : keys) {
            diff(configDiff, k, old.config().get(k), config.get(k));
        }
        if (!configDiff.isEmpty()) {
            detail.put("config", configDiff);
        }
        if (!secrets.marks().isEmpty()) {
            detail.put("secrets", secrets.marks());
        }
        tx.executeWithoutResult(status -> {
            // 启停状态不随修改写回；版本不符时整个事务回滚
            boolean updated = datasources.update(new DatasourceDef(id, old.code(), name, old.type(), env, remark,
                    config, secrets.values(), guard, old.enabled(), false, req.version()));
            if (!updated) {
                throw ApiException.versionConflict(CONFLICT);
            }
            adminLog.insert(admin.id(), admin.operatorName(), "DATASOURCE_UPDATE", TARGET_TYPE, id, detail);
        });
        refreshAfterCommit();
        return get(id);
    }

    /**
     * 启用或停用数据源。
     */
    public void setEnabled(long id, boolean enabled, long version, AdminRow admin) {
        DatasourceDef d = require(id).def();
        tx.executeWithoutResult(status -> {
            if (!datasources.setEnabled(id, enabled, version)) {
                throw ApiException.versionConflict(CONFLICT);
            }
            adminLog.insert(admin.id(), admin.operatorName(), enabled ? "DATASOURCE_ENABLE" : "DATASOURCE_DISABLE",
                    TARGET_TYPE, id, Map.of("code", d.code()));
        });
        refreshAfterCommit();
    }

    /**
     * 用请求里的配置临时连接并探测，原始驱动信息返回给管理员，但会抹掉其中出现的密文值。
     */
    public TestResult test(TestRequest req) {
        Connector connector = connector(req.type());
        Env env = parseEnv(req.env());
        DatasourceDef stored = null;
        if (req.id() != null) {
            stored = require(req.id()).def();
            if (!stored.type().equals(connector.type())) {
                throw ApiException.badRequest("数据源类型不可修改");
            }
        }
        Map<String, String> config = checkConfig(connector, req.config());
        var secrets = mergeSecrets(connector, req.secrets(), stored, config, req.clearSecrets()).values();
        GuardOverrides guard = checkGuard(req.guard());
        DatasourceDef def = new DatasourceDef(0, "connection-test", "connection-test", connector.type(), env, null,
                config, secrets, guard, true, false, 0);
        GuardPolicy policy = GuardPolicy.resolve(props.guard(), guard, env, connector.toolGroup());
        // 已有人被允许写这个数据源时，账号有写权限是有意为之，不再检查也不提示
        boolean checkPrivileges = req.id() == null || !permissions.anyWrite(req.id());
        long start = System.nanoTime();
        // 探测成功时完成；打开或探测失败时带着原因异常完成
        CompletableFuture<Void> connected = new CompletableFuture<>();
        Future<List<String>> task = tester.submit(() -> {
            // 临时句柄用完立即关闭，不进运行时缓存
            try (ConnectorHandle handle = connector.open(def, policy)) {
                try {
                    handle.ping();
                    connected.complete(null);
                    // 连通后再检查账号权限，与连接分开计时。
                    return checkPrivileges && !Thread.currentThread().isInterrupted()
                            ? handle.privilegeWarnings() : List.<String>of();
                } finally {
                    // 探测和权限检查都可能被中断。先清除临时线程的中断标志，确保连接池完整关闭。
                    Thread.interrupted();
                }
            } catch (Throwable t) {
                // 已经连通后才出的错（检查或关闭句柄）不会改变已完成的结果
                connected.completeExceptionally(t);
                throw t;
            }
        });
        try {
            connected.get(TEST_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            // 耗时只算打开和探测
            long elapsed = elapsedMs(start);
            return new TestResult(true, "连接成功", elapsed, privilegeWarnings(task, connector.type()));
        } catch (TimeoutException e) {
            task.cancel(true);
            return TestResult.failed("连接超时（" + TEST_TIMEOUT_SECONDS + " 秒）", elapsedMs(start));
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            LOG.warn("测试连接失败，type={}\n{}", connector.type(), SecretRedaction.trace(cause, secrets));
            return TestResult.failed(SecretRedaction.scrub(failureMessage(cause), secrets), elapsedMs(start));
        } catch (InterruptedException e) {
            task.cancel(true);
            Thread.currentThread().interrupt();
            return TestResult.failed("测试被中断", elapsedMs(start));
        }
    }

    /**
     * 库名候选：启用的数据源用运行时的只读连接，停用的临时打开一个只读连接，用完关闭。
     *
     * @param id 数据源 ID
     * @return 库名，按名称排序，不含系统库
     */
    public List<String> schemas(long id) {
        DatasourceDef def = require(id).def();
        if (def.secretsBroken()) {
            throw ApiException.badRequest(SECRET_REENTRY);
        }
        Connector connector = connector(def.type());
        // 只有 SQL 数据源有库，其他类型不去连接
        if (!"sql".equals(connector.toolGroup())) {
            throw ApiException.badRequest("该数据源不支持读取库列表");
        }
        try {
            if (def.enabled() && runtime.find(def.code()).isPresent()) {
                // 传入管理端刚读到的定义，避免刷新间隙误用相同编码下的旧连接。
                return runtime.handle(def).schemas();
            }
            GuardPolicy policy = GuardPolicy.resolve(props.guard(), def.guard(), def.env(), connector.toolGroup());
            try (ConnectorHandle handle = connector.open(def, policy)) {
                return handle.schemas();
            }
        } catch (UnsupportedOperationException e) {
            throw ApiException.badRequest("该数据源不支持读取库列表");
        } catch (RuntimeException e) {
            LOG.warn("读取库列表失败，id={}\n{}", id, SecretRedaction.trace(e, def.secrets()));
            throw ApiException.badRequest("读取库列表失败，请先测试连接");
        }
    }

    /**
     * 等待连通后的账号权限检查。检查出错、超时或被中断时放弃检查，返回空列表，不影响已经成功的连接结果。
     */
    private static List<String> privilegeWarnings(Future<List<String>> task, String type) {
        try {
            List<String> warnings = task.get(PRIVILEGE_CHECK_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            return warnings == null ? List.of() : List.copyOf(warnings);
        } catch (TimeoutException e) {
            // 中断检查线程，临时句柄随之关闭
            task.cancel(true);
            LOG.warn("测试连接已成功，账号权限检查超过 {} 秒，已放弃: type={}", PRIVILEGE_CHECK_TIMEOUT_SECONDS, type);
        } catch (ExecutionException e) {
            LOG.debug("测试连接已成功，账号权限检查失败，type={}，{}", type, e.getCause().getClass().getSimpleName());
        } catch (InterruptedException e) {
            task.cancel(true);
            Thread.currentThread().interrupt();
        }
        return List.of();
    }

    /**
     * 提交后让本实例立即生效；失败只记日志，变更已经落库，定时刷新会补上。
     */
    private void refreshAfterCommit() {
        try {
            runtime.refreshNow();
        } catch (RuntimeException e) {
            LOG.warn("变更已保存，但刷新本实例的数据源快照失败，等待定时刷新", e);
        }
    }

    private DatasourceView view(DatasourceRepository.Stored stored) {
        DatasourceDef d = stored.def();
        // 只告诉前端哪些密文字段有值，不给出值本身
        Map<String, Boolean> set = new LinkedHashMap<>();
        Connector connector = registry.find(d.type()).orElse(null);
        if (connector != null) {
            for (FieldSpec f : connector.configFields()) {
                if (f.secret()) {
                    set.put(f.key(), has(d.secrets(), f.key()));
                }
            }
        } else {
            d.secrets().keySet().forEach(k -> set.put(k, true));
        }
        return new DatasourceView(d.id(), d.code(), d.name(), d.type(),
                d.env() == null ? stored.rawEnv() : d.env().code(), d.remark(), d.config(), set,
                d.guard(), d.enabled(), d.secretsBroken(), d.version(), stored.createdAt(), stored.updatedAt(),
                stored.loadError());
    }

    private DatasourceRepository.Stored require(long id) {
        return datasources.findStored(id).orElseThrow(() -> ApiException.notFound("数据源不存在"));
    }

    private Connector connector(String type) {
        return registry.find(type == null ? "" : type)
                .orElseThrow(() -> ApiException.badRequest("未知的连接器类型 " + type));
    }

    private static Env parseEnv(String env) {
        try {
            return Env.of(env);
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("环境必须是 dev、test、pre、prod 之一");
        }
    }

    private static String checkName(String name) {
        if (blank(name)) {
            throw ApiException.badRequest("名称不能为空");
        }
        if (name.trim().length() > MAX_NAME) {
            throw ApiException.badRequest("名称不能超过 " + MAX_NAME + " 个字符");
        }
        return name.trim();
    }

    private static String checkRemark(String remark) {
        if (remark != null && remark.length() > MAX_REMARK) {
            throw ApiException.badRequest("备注不能超过 " + MAX_REMARK + " 个字符");
        }
        return blank(remark) ? null : remark;
    }

    private GuardOverrides checkGuard(GuardOverrides g) {
        if (g == null) {
            return GuardOverrides.none();
        }
        positive("defaultRows", g.defaultRows());
        positive("maxRows", g.maxRows());
        positive("timeoutSeconds", g.timeoutSeconds());
        positive("fullScanThreshold", g.fullScanThreshold());
        positive("maxAffectedRows", g.maxAffectedRows());
        // 行数上限过大时单次查询会占用大量内存
        if (g.maxRows() != null && g.maxRows() > MAX_ROWS_CAP) {
            throw ApiException.badRequest("护栏 maxRows 不能超过 " + MAX_ROWS_CAP);
        }
        // 默认行数不能超过生效的行数上限：未覆盖 maxRows 时按平台默认值比较
        int maxRows = g.maxRows() != null ? g.maxRows() : props.guard().maxRows();
        if (g.defaultRows() != null && g.defaultRows() > maxRows) {
            throw ApiException.badRequest("护栏 defaultRows 不能大于 maxRows（" + maxRows + "）");
        }
        // 超时不能超过旧句柄的延迟关闭时间所能覆盖的范围
        if (g.timeoutSeconds() != null && g.timeoutSeconds() > MAX_TIMEOUT_SECONDS) {
            throw ApiException.badRequest("护栏 timeoutSeconds 不能超过 " + MAX_TIMEOUT_SECONDS + " 秒");
        }
        // 脱敏规则的正则写错会让运行时出错，保存前就拦下
        if (g.extraMaskRules() != null) {
            for (MaskRule r : g.extraMaskRules()) {
                if (r == null || r.strategy() == null || r.columnPattern() == null) {
                    throw ApiException.badRequest("脱敏规则必须包含 columnPattern 和 strategy");
                }
                try {
                    Pattern.compile(r.columnPattern());
                } catch (PatternSyntaxException e) {
                    throw ApiException.badRequest("脱敏规则的列名正则不合法");
                }
            }
        }
        return g;
    }

    private static void positive(String name, Number v) {
        if (v != null && v.longValue() < 1) {
            throw ApiException.badRequest("护栏 " + name + " 必须大于 0");
        }
    }

    /**
     * 校验并整理普通配置：只允许连接器声明的非密文字段，空值视为未填，类型按字段描述检查。
     */
    private static Map<String, String> checkConfig(Connector c, Map<String, String> in) {
        Map<String, FieldSpec> specs = specs(c);
        Map<String, String> out = new LinkedHashMap<>();
        if (in == null) {
            return out;
        }
        for (Map.Entry<String, String> e : in.entrySet()) {
            FieldSpec spec = specs.get(e.getKey());
            if (spec == null) {
                throw ApiException.badRequest("未知的配置项 " + e.getKey());
            }
            if (spec.secret()) {
                throw ApiException.badRequest("字段 " + spec.key() + " 是密文字段，只能放在 secrets 中");
            }
            if (blank(e.getValue())) {
                continue;
            }
            String v = e.getValue().trim();
            checkType(spec, v);
            out.put(spec.key(), v);
        }
        // 字段组合由连接器校验（如 Redis 关闭主机名校验时必须填 CA 证书）
        try {
            c.validateConfig(out);
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest(e.getMessage());
        }
        return out;
    }

    /**
     * 校验并整理请求里的密文：只允许密文字段，空值视为未填（表示保留原值）。
     */
    private static Map<String, String> checkSecrets(Connector c, Map<String, String> in) {
        Map<String, FieldSpec> specs = specs(c);
        Map<String, String> out = new LinkedHashMap<>();
        if (in == null) {
            return out;
        }
        for (Map.Entry<String, String> e : in.entrySet()) {
            FieldSpec spec = specs.get(e.getKey());
            if (spec == null) {
                throw ApiException.badRequest("未知的配置项 " + e.getKey());
            }
            if (!spec.secret()) {
                throw ApiException.badRequest("字段 " + spec.key() + " 不是密文字段，请放在 config 中");
            }
            if (!blank(e.getValue())) {
                out.put(spec.key(), e.getValue());
            }
        }
        return out;
    }

    private record MergedSecrets(Map<String, String> values, Map<String, String> marks) {}

    /** 解析清除请求时先核对字段和原值。禁止把拼错的键或相互冲突的操作静默当成留空复用。 */
    private static Set<String> checkClears(Connector c, List<String> clear, DatasourceDef stored,
                                           Map<String, String> supplied) {
        if (clear == null || clear.isEmpty()) {
            return Set.of();
        }
        if (stored == null) {
            throw ApiException.badRequest("只有编辑已有数据源时才能清除凭据");
        }
        if (stored.secretsBroken()) {
            throw ApiException.badRequest(SECRET_REENTRY);
        }
        var fields = specs(c);
        var keys = new LinkedHashSet<String>();
        for (String key : clear) {
            var field = fields.get(key);
            if (field == null || !field.secret() || field.required() || !has(stored.secrets(), key)) {
                throw ApiException.badRequest("只能清除已保存的可选密文字段");
            }
            if (!keys.add(key) || supplied.containsKey(key)) {
                throw ApiException.badRequest("不能重复清除或同时填写和清除同一凭据");
            }
        }
        return keys;
    }

    private static MergedSecrets mergeSecrets(Connector c, Map<String, String> input, DatasourceDef stored,
                                              Map<String, String> config, List<String> clear) {
        var supplied = checkSecrets(c, input);
        var cleared = checkClears(c, clear, stored, supplied);
        Map<String, String> merged = new LinkedHashMap<>();
        boolean broken = stored != null && stored.secretsBroken();
        // 连接地址或账号变了，库里的密码不能再沿用，防止把旧密码带到别的主机；哪些字段属于连接地址由连接器声明。
        // 两边都按字段默认值补齐再比较：没填与填了默认值视为相同
        boolean endpointChanged = stored != null && c.configFields().stream()
                .filter(FieldSpec::endpoint)
                .anyMatch(f -> !Objects.equals(effective(f, stored.config()), effective(f, config)));
        for (FieldSpec f : c.configFields()) {
            if (!f.secret() || cleared.contains(f.key())) {
                continue;
            }
            String v = supplied.get(f.key());
            if (v != null) {
                merged.put(f.key(), v);
            } else if (broken) {
                // 解不开就不知道原来哪些有值，保守地要求每个密文字段都重填
                throw ApiException.badRequest(SECRET_REENTRY);
            } else if (stored != null && has(stored.secrets(), f.key())) {
                if (endpointChanged) {
                    throw ApiException.badRequest(ENDPOINT_CHANGED);
                }
                merged.put(f.key(), stored.secrets().get(f.key()));
            }
        }
        // 可选凭据仍可能被当前认证模式要求，例如 SASL 密码或 ACL 的 SecretKey。
        checkRequired(c, config, merged);
        Map<String, String> marks = new LinkedHashMap<>();
        supplied.keySet().forEach(key -> marks.put(key, SECRET_CHANGED));
        cleared.forEach(key -> marks.put(key, SECRET_CLEARED));
        return new MergedSecrets(merged, marks);
    }

    // 字段的生效值：没填时取默认值，默认值也没有时为 null
    private static String effective(FieldSpec f, Map<String, String> config) {
        String v = config.get(f.key());
        if (!blank(v)) {
            return v.trim();
        }
        return blank(f.defaultValue()) ? null : f.defaultValue().trim();
    }

    private static void checkRequired(Connector c, Map<String, String> config, Map<String, String> secrets) {
        for (FieldSpec f : c.configFields()) {
            boolean present = f.secret() ? has(secrets, f.key()) : has(config, f.key());
            if (f.required() && !present) {
                throw ApiException.badRequest("缺少必填项 " + f.key() + "（" + f.label() + "）");
            }
        }
        try {
            c.validateSecrets(config, secrets);
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest(e.getMessage());
        }
    }

    private static void checkType(FieldSpec spec, String v) {
        switch (spec.type()) {
            case INT -> {
                try {
                    Long.parseLong(v);
                } catch (NumberFormatException e) {
                    throw ApiException.badRequest("字段 " + spec.key() + " 必须是整数");
                }
            }
            case BOOLEAN -> {
                if (!v.equals("true") && !v.equals("false")) {
                    throw ApiException.badRequest("字段 " + spec.key() + " 必须是 true 或 false");
                }
            }
            case SELECT -> {
                if (spec.options() == null || !spec.options().contains(v)) {
                    throw ApiException.badRequest("字段 " + spec.key() + " 必须是 " + spec.options() + " 之一");
                }
            }
            default -> {
                // STRING 和 LIST 不限制格式
            }
        }
    }

    private static Map<String, FieldSpec> specs(Connector c) {
        Map<String, FieldSpec> m = new LinkedHashMap<>();
        c.configFields().forEach(f -> m.put(f.key(), f));
        return m;
    }

    private static void diff(Map<String, Object> out, String key, Object from, Object to) {
        if (!Objects.equals(from, to)) {
            Map<String, Object> change = new LinkedHashMap<>();
            change.put("from", from);
            change.put("to", to);
            out.put(key, change);
        }
    }

    // 连接器会把驱动异常包一层通用提示，所以沿异常链取驱动自己的信息：优先第一个 SQLException，否则取最深的非空信息
    private static String failureMessage(Throwable t) {
        String deepest = null;
        int depth = 0;
        for (Throwable x = t; x != null && depth < 20; x = x.getCause(), depth++) {
            if (x instanceof java.sql.SQLException && !blank(x.getMessage())) {
                return x.getMessage();
            }
            if (!blank(x.getMessage())) {
                deepest = x.getMessage();
            }
        }
        return deepest != null ? deepest : t.getClass().getSimpleName();
    }

    private static long elapsedMs(long startNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    }

    private static boolean has(Map<String, String> m, String key) {
        return m != null && !blank(m.get(key));
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
