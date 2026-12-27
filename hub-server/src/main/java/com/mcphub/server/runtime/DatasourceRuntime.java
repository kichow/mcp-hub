package com.mcphub.server.runtime;

import com.mcphub.core.Connector;
import com.mcphub.core.ConnectorHandle;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.ToolUserException;
import com.mcphub.server.HubProperties;
import com.mcphub.server.store.DatasourceRepository;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 数据源运行时：内存里保存启用数据源的快照，按编码缓存连接句柄，定时刷新并回收旧句柄和空闲句柄。
 * 容器初始化完成时（Web 服务开始接请求之前）同步刷新一次；最近一次刷新是否成功由就绪探针反映。
 */
@Component
public class DatasourceRuntime implements SmartInitializingSingleton {

    private static final Logger LOG = LoggerFactory.getLogger(DatasourceRuntime.class);
    // 停机时等待句柄关闭的总时长上限
    static final Duration SHUTDOWN_CLOSE_TIMEOUT = Duration.ofSeconds(20);

    /**
     * 最近一次刷新的结果。
     *
     * @param ok          最近一次刷新是否成功（从未刷新过时为 false）
     * @param lastSuccess 最近一次成功的时间，从未成功时为空
     * @param error       最近一次失败的异常类型，成功时为空。健康检查不返回平台库异常原文。
     */
    public record RefreshStatus(boolean ok, Instant lastSuccess, String error) {
    }

    private final DatasourceRepository repository;
    private final Map<String, Connector> connectors;
    private final HubProperties props;
    private final Clock clock;
    // 关闭句柄可能很慢，放到别的线程执行，不阻塞刷新
    private final Executor closer;
    // 同时发布按编码查找和有序遍历的视图，避免每次列目录时重复排序。
    private record Snapshot(Map<String, DatasourceDef> byCode, List<DatasourceDef> ordered) {
        static Snapshot from(List<DatasourceDef> definitions) {
            var ordered = definitions.stream().filter(DatasourceDef::enabled)
                    .sorted(Comparator.comparing(DatasourceDef::code)).toList();
            return new Snapshot(ordered.stream().collect(Collectors.toUnmodifiableMap(
                    DatasourceDef::code, Function.identity())), ordered);
        }
    }

    private static final Snapshot EMPTY = new Snapshot(Map.of(), List.of());
    private static final DatasourceRepository.Enabled INITIAL = new DatasourceRepository.Enabled(Map.of(), List.of());
    private volatile Snapshot snapshot = EMPTY;
    // 只在锁内发布快照、登记和移除句柄。读库、建连、等待、关闭均在锁外进行。
    private final Object lifecycle = new Object();
    private DatasourceRepository.Enabled loaded = INITIAL;
    private boolean stopping;
    private final Map<String, Entry> handles = new HashMap<>();
    private final List<Retired> retired = new ArrayList<>();
    private final Set<CompletableFuture<Void>> closing = new HashSet<>();
    // 最近一次刷新的结果
    private volatile RefreshStatus status = new RefreshStatus(false, null, "尚未刷新");

    /**
     * 生产用构造：系统 UTC 时钟，虚拟线程关闭句柄。
     *
     * @param repository 数据源存取
     * @param connectors 容器里的全部连接器
     * @param props      平台配置，取空闲时间和退役宽限期
     */
    @Autowired
    public DatasourceRuntime(DatasourceRepository repository, List<Connector> connectors, HubProperties props) {
        this(repository, connectors, props, Clock.systemUTC(), Thread::startVirtualThread);
    }

    /**
     * 可注入时钟和关闭执行器的构造，供测试使用。
     *
     * @param repository 数据源存取
     * @param connectors 连接器
     * @param props      平台配置
     * @param clock      时钟
     * @param closer     执行句柄关闭的执行器
     */
    DatasourceRuntime(DatasourceRepository repository, List<Connector> connectors, HubProperties props, Clock clock,
                      Executor closer) {
        this.repository = repository;
        this.connectors = connectors.stream().collect(Collectors.toMap(Connector::type, Function.identity()));
        this.props = props;
        this.clock = clock;
        this.closer = closer;
    }

    /**
     * 按编码查启用的数据源。
     *
     * @param code 数据源编码
     * @return 数据源定义，不存在或已停用时为空
     */
    public Optional<DatasourceDef> find(String code) {
        return Optional.ofNullable(snapshot.byCode().get(code));
    }

    /**
     * 全部启用的数据源。
     *
     * @return 数据源列表，按编码排序
     */
    public List<DatasourceDef> list() {
        return snapshot.ordered();
    }

    /**
     * 解析数据源的护栏策略。
     *
     * @param def 数据源定义
     * @return 平台默认值叠加数据源覆盖项后的策略
     */
    public GuardPolicy policy(DatasourceDef def) {
        return GuardPolicy.resolve(props.guard(), def.guard(), def.env(), connector(def).toolGroup());
    }

    /**
     * 取数据源的连接句柄，首次使用时打开；同一编码并发首次打开只打开一次。
     *
     * @param def 数据源定义
     * @return 连接句柄
     */
    public ConnectorHandle handle(DatasourceDef def) {
        // 密文无法解密时连不上，提示管理员重填，而不是去尝试连接
        if (def.secretsBroken()) {
            throw new ToolUserException("该数据源的密码需要管理员在后台重新填写");
        }
        String code = def.code();
        while (true) {
            Entry entry;
            DatasourceDef live;
            boolean opening;
            synchronized (lifecycle) {
                live = current(def);
                entry = handles.get(code);
                opening = entry == null;
                if (opening) {
                    entry = new Entry(live.id(), now());
                    handles.put(code, entry);
                }
            }
            if (opening) {
                open(live, entry);
            }
            ConnectorHandle handle = await(entry);
            synchronized (lifecycle) {
                // 建连期间可能已退役、回收或停机，重新核对后才能交出。
                if (handles.get(code) == entry) {
                    entry.lastUsed = now();
                    return handle;
                }
            }
        }
    }

    /**
     * 容器初始化完成时同步刷新一次，避免启动后头几秒找不到数据源；失败只记录，由定时刷新重试。
     */
    @Override
    public void afterSingletonsInstantiated() {
        refreshNow();
    }

    /**
     * 最近一次刷新的结果。
     *
     * @return 刷新状态
     */
    public RefreshStatus refreshStatus() {
        return status;
    }

    /**
     * 从平台库增量刷新数据源，退役配置已变化或已停用的句柄，关闭到期的退役句柄和空闲句柄。
     * 读库失败时保留上一次的快照，记录失败状态，不抛出。
     */
    @Scheduled(fixedDelayString = "${hub.refresh-interval:5s}")
    public synchronized void refreshNow() {
        DatasourceRepository.Enabled previous;
        synchronized (lifecycle) {
            if (stopping) {
                return;
            }
            previous = loaded;
        }
        DatasourceRepository.Enabled next = previous;
        Snapshot updated = snapshot;
        RefreshStatus result;
        try {
            next = repository.refreshEnabled(previous);
            if (next != previous) {
                updated = Snapshot.from(next.definitions());
            }
            result = new RefreshStatus(true, now(), null);
        } catch (RuntimeException e) {
            next = previous;
            result = new RefreshStatus(false, status.lastSuccess(), e.getClass().getSimpleName());
            LOG.error("刷新数据源快照失败，继续使用上一次的快照", e);
        }
        List<Entry> expired = new ArrayList<>();
        synchronized (lifecycle) {
            if (stopping) {
                return;
            }
            // 即使读库失败也要继续回收。快照替换和旧句柄的摘除必须同时完成。
            cleanUp(updated, now(), expired);
            loaded = next;
            snapshot = updated;
            status = result;
            expired.forEach(e -> closing.add(e.closed));
        }
        expired.forEach(this::close);
    }

    private void cleanUp(Snapshot updated, Instant now, List<Entry> expired) {
        Instant idleBefore = now.minus(props.idleTimeout());
        handles.entrySet().removeIf(me -> {
            Entry entry = me.getValue();
            String code = me.getKey();
            if (updated != snapshot && !reusable(snapshot.byCode().get(code), updated.byCode().get(code))) {
                retired.add(new Retired(entry, now.plus(props.retireGrace())));
                return true;
            }
            if (entry.future.isDone() && entry.lastUsed.isBefore(idleBefore)) {
                expired.add(entry);
                return true;
            }
            return false;
        });
        retired.removeIf(r -> {
            if (!r.closeAt.isAfter(now)) {
                expired.add(r.entry);
                return true;
            }
            return false;
        });
    }

    /**
     * 停机后不再发布快照或创建句柄。正在打开、退役和已安排关闭的句柄共享同一个等待上限。
     */
    @PreDestroy
    void shutdown() {
        List<Entry> remaining;
        CompletableFuture<Void> done;
        synchronized (lifecycle) {
            stopping = true;
            snapshot = EMPTY;
            loaded = INITIAL;
            remaining = new ArrayList<>(handles.values());
            handles.clear();
            retired.forEach(r -> remaining.add(r.entry));
            retired.clear();
            remaining.forEach(e -> closing.add(e.closed));
            done = CompletableFuture.allOf(closing.toArray(CompletableFuture[]::new));
        }
        remaining.forEach(this::close);
        try {
            done.get(SHUTDOWN_CLOSE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            LOG.warn("停机时等待数据源句柄关闭超过 {} 秒，不再等待", SHUTDOWN_CLOSE_TIMEOUT.toSeconds());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException e) {
            LOG.warn("等待数据源句柄关闭失败", e);
        }
    }

    private Connector connector(DatasourceDef def) {
        Connector c = connectors.get(def.type());
        // 库里的类型没有对应连接器（如回滚到旧版本）时明确提示
        if (c == null) {
            throw new ToolUserException("数据源 " + def.code() + " 的类型 " + def.type() + " 暂不支持");
        }
        return c;
    }

    // 权限与护栏按调用开始时的定义计算，不能把它们沿用到已换目标的连接上。
    private DatasourceDef current(DatasourceDef requested) {
        if (stopping) {
            throw new ToolUserException("服务正在停止，无法建立数据源连接");
        }
        var live = snapshot.byCode().get(requested.code());
        if (live == null || !sameConnection(requested, live)) {
            throw new ToolUserException("数据源已停用或配置已变更，请重新查询");
        }
        return live;
    }

    private static boolean sameConnection(DatasourceDef a, DatasourceDef b) {
        return a == b || a.id() == b.id() && a.code().equals(b.code()) && a.type().equals(b.type())
                && a.env() == b.env() && a.enabled() == b.enabled() && a.secretsBroken() == b.secretsBroken()
                && Objects.equals(a.config(), b.config()) && Objects.equals(a.secrets(), b.secrets())
                && Objects.equals(a.guard(), b.guard());
    }

    private static boolean reusable(DatasourceDef old, DatasourceDef next) {
        if (next == null || !sameConnection(old, next)) {
            return false;
        }
        // 跳过中间版本可能经历停用再启用，保守重开。连续版本只改名称或备注时复用连接。
        return old.version() == next.version() || next.version() == old.version() + 1
                && (!Objects.equals(next.name(), old.name()) || !Objects.equals(next.remark(), old.remark()));
    }

    // 打开句柄并通知等待者；失败时先移出缓存再通知，下次调用会重新打开
    private void open(DatasourceDef def, Entry entry) {
        try {
            entry.future.complete(connector(def).open(def, policy(def)));
        } catch (RuntimeException | Error ex) {
            synchronized (lifecycle) {
                handles.remove(def.code(), entry);
            }
            entry.future.completeExceptionally(ex);
            throw ex;
        }
    }

    // 等待句柄打开完成，打开失败时把原始异常抛给每个等待者
    private static ConnectorHandle await(Entry e) {
        try {
            return e.future.join();
        } catch (CompletionException ex) {
            if (ex.getCause() instanceof RuntimeException re) {
                throw re;
            }
            if (ex.getCause() instanceof Error err) {
                throw err;
            }
            throw ex;
        }
    }

    // 建连还未完成时，等它成功后再关。建连失败则只需发出关闭完成信号。
    private void close(Entry entry) {
        entry.future.whenComplete((handle, failure) -> {
            if (handle == null) {
                closed(entry);
                return;
            }
            Runnable task = () -> {
                try {
                    handle.close();
                } catch (RuntimeException ex) {
                    // 退役后不再保留原配置，无法可靠地从异常里剔除旧凭据。
                    LOG.warn("关闭数据源句柄失败，id={}，异常类型={}", entry.datasourceId, ex.getClass().getName());
                } finally {
                    closed(entry);
                }
            };
            try {
                closer.execute(task);
            } catch (RuntimeException rejected) {
                // 执行器已关闭时就地关闭。
                task.run();
            }
        });
    }

    private void closed(Entry entry) {
        entry.closed.complete(null);
        synchronized (lifecycle) {
            closing.remove(entry.closed);
        }
    }

    private Instant now() {
        return clock.instant();
    }

    /**
     * 一个编码当前的句柄。
     */
    private static final class Entry {
        final long datasourceId;
        final CompletableFuture<ConnectorHandle> future = new CompletableFuture<>();
        final CompletableFuture<Void> closed = new CompletableFuture<>();
        Instant lastUsed;

        Entry(long datasourceId, Instant lastUsed) {
            this.datasourceId = datasourceId;
            this.lastUsed = lastUsed;
        }
    }

    /**
     * 等待关闭的退役句柄。
     *
     * @param entry   句柄
     * @param closeAt 到期关闭时间
     */
    private record Retired(Entry entry, Instant closeAt) {
    }
}
