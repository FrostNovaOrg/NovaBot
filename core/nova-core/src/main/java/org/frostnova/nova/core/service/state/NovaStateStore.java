package org.frostnova.nova.core.service.state;

import org.frostnova.nova.core.util.IntervalTask;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.plugin.data.StateStore;
import org.frostnova.nova.core.util.DurableFiles;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 通用运行状态存储
 * <p>
 * 存放**程序自己产生**的状态，如群内订阅名单、被禁用的命令。它们与 {@code datasource.json}
 * 的性质截然不同：后者是使用者手写的配置，程序去改会覆盖掉人的编辑意图，也会让配置文件
 * 在人与程序之间来回打架。因此这类状态单独落在自己的文件里。
 * <p>
 * 结构为「命名空间 → 键 → 值」的两层 JSON，各功能各用一个命名空间，互不干扰。
 */
@Slf4j
@Service
public class NovaStateStore implements StateStore {
    private final NovaCoreProperties properties;

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();

    /**
     * 定时存盘。调度池只有一条线程：换间隔重排时正在写的那一趟照常写完，两趟不会同时写
     */
    private final IntervalTask autoSaveTask = new IntervalTask(scheduler, () -> {
        Thread.currentThread().setName("auto-save-state");
        save();
    });

    private JSONObject cache = new JSONObject();

    /**
     * 写锁。命令与订阅的写入来自消息线程，与自动保存的序列化并发时
     * 会让 fastjson2 在遍历中途遇到结构变化
     */
    private final Object lock = new Object();

    /**
     * 写盘锁。包住取快照和写盘，避免立即保存与自动保存两个写者交错。
     * 订阅写入只拿 {@link #lock}，不拿这把锁，磁盘慢时不挡住消息线程。
     */
    private final Object writeLock = new Object();

    /**
     * 这一轮读文件时遇到 IO 错。文件可能仍是好的，只是现在读不了。
     * 内存里以空状态继续，但本轮不再写盘，免得盖掉那份好文件。
     */
    private volatile boolean diskSuspended;

    /**
     * 状态文件读过了（读到、没有、坏了或读不了，四种都算）
     * <p>
     * 网页服务先开始接请求，就绪事件后发。读入若只等就绪事件，中间来的请求看到的是空状态：
     * 账号表里查不到人、令牌一把也不认；登录时记一次最近登录时间、立即存盘，
     * 就把盘上原有的账号、令牌、订阅名单整个盖成一份空壳。所以第一次用到时就先读，
     * 不论这一次来自就绪事件还是来自请求。
     */
    private volatile boolean loaded;

    /**
     * 挂起期间「跳过保存」的提醒只记一次。
     */
    private boolean skipSaveNoted;

    /**
     * 停机时最多等自动保存这么久。磁盘卡住时不能无限等下去。
     */
    private static final int SHUTDOWN_WAIT_SECONDS = 5;

    /**
     * 已撤功能「记住的选择」用过的命名空间
     * <p>
     * 那一版把每个会话上次选过的主播记在这个命名空间里；功能撤掉后，代码里再没有谁
     * 写它，可老使用者的状态文件里那一段不会自己消失——写它的代码走了，数据还留在原地。
     * 启动时见一个清一个，见 {@link #onApplicationReadyEvent}。
     */
    private static final String RETIRED_CHOICE_NAMESPACE = "StreamerChoice";

    @Autowired
    public NovaStateStore(NovaCoreProperties properties) {
        this.properties = properties;
    }

    /**
     * 加载状态，清已撤功能的残留段，开始定时存盘
     * <p>
     * 就绪之前已有请求用到过状态的，文件那时已经读过，这里不再读第二遍：再读会把那之后写进内存的改动冲掉。
     */
    @Order(-10000)
    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReadyEvent() {
        ensureLoaded();

        if (diskSuspended) {
            return;
        }

        if (cache.containsKey(RETIRED_CHOICE_NAMESPACE)) {
            log.info("清除已撤功能「记住的选择」留在运行状态里的残留段 {}", RETIRED_CHOICE_NAMESPACE);
            remove(RETIRED_CHOICE_NAMESPACE);
        }

        autoSaveTask.start(properties.getLive().getAutoSaveLiveDataInterval());
    }

    /**
     * 第一次用到时读状态文件，之后什么也不做
     * <p>
     * 读、写、存盘都先走这里，存盘因此总是写在读入之后，盘上原有的内容不会被一份空状态盖掉。
     */
    private void ensureLoaded() {
        if (loaded) {
            return;
        }
        synchronized (lock) {
            if (loaded) {
                return;
            }
            load();
            loaded = true;
        }
    }

    /**
     * 读状态文件。调用方持有 {@link #lock}
     */
    private void load() {
        Path path = path();
        try {
            JSONObject parsed = JSONObject.parseObject(Files.readString(path));
            if (parsed == null) {
                throw new IllegalStateException("运行状态不是对象");
            }
            cache = parsed;
            log.info("运行状态已从 {} 加载", path);
        } catch (NoSuchFileException e) {
            log.info("运行状态文件 {} 不存在, 建立新文件", path);
        } catch (CharacterCodingException e) {
            // 停在一个字的中间：字节读到了，解不成文本，按坏件改名留底。
            parkBroken(path, e);
        } catch (IOException e) {
            // 读不了不等于文件坏了。权限不足或盘暂时不可读时改名挪走，修好了也读不回来。
            suspendDisk(e);
        } catch (Exception e) {
            // 读到了但解析不了：丢掉订阅名单是可接受的降级，拒绝启动会让推送整个停摆。
            // 坏件改名留底，下一次保存写的是新文件，盖不到它。
            parkBroken(path, e);
        }
    }

    /**
     * 设置页上改了保存间隔：运行状态的定时存盘与直播数据同一个间隔，一起按新间隔重排
     * <p>
     * 还没开始定时存盘的（状态文件读不了、这一轮不写）什么也不做。
     */
    public void rescheduleAutoSave() {
        autoSaveTask.reschedule(properties.getLive().getAutoSaveLiveDataInterval());
    }

    /**
     * 退出前保存状态
     */
    @Order(0)
    @EventListener(ContextClosedEvent.class)
    public void onContextClosedEvent() {
        scheduler.shutdownNow();
        boolean interrupted = awaitScheduler();
        if (!loaded) {
            // 从没读过也就从没写过（写之前必先读）。这时去存盘要先读一遍文件再原样写回，
            // 候命接手前停下的那一份会因此去碰仍归上一份所有的文件
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
            return;
        }
        try {
            save();
        } finally {
            // 写盘通道见中断标记会当场关掉。收尾保存做完再把标记恢复回去。
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * 等在途的自动保存停下。已经在写的那一趟被打断后，收尾保存再写一份完整的。
     * @return 当前线程是否带中断标记。标记在这里取走，交给调用方在收尾保存之后恢复
     */
    private boolean awaitScheduler() {
        try {
            if (!scheduler.awaitTermination(SHUTDOWN_WAIT_SECONDS, TimeUnit.SECONDS)) {
                log.warn("运行状态的自动保存在 {} 秒内没有停下来", SHUTDOWN_WAIT_SECONDS);
            }
            // 调度池若在调用之前已经停了，等待会直接返回，不看也不清中断标记。
            // 标记留着会让随后的写盘通道当场关掉。这里先取走。
            return Thread.interrupted();
        } catch (InterruptedException e) {
            log.warn("等待运行状态自动保存停下时被打断");
            return true;
        }
    }

    /**
     * 读的时候出了 IO 错。不改名，这一轮也不写盘。
     */
    private void suspendDisk(IOException cause) {
        cache = new JSONObject();
        diskSuspended = true;
        log.error("状态文件读不了（{}），本次运行不写盘，修好后重启即恢复。常见原因是文件权限", cause.toString(), cause);
    }

    /**
     * 坏文件改名留底后以空状态继续。留底失败也要起来，只是原文件还在原处。
     */
    private void parkBroken(Path path, Exception cause) {
        cache = new JSONObject();
        try {
            Path kept = DurableFiles.quarantine(path);
            log.error("读取运行状态 {} 异常, 坏件留在 {}, 将以空状态启动", path, kept, cause);
        } catch (Exception parkError) {
            log.error("读取运行状态 {} 异常, 坏件改名留底失败, 将以空状态启动", path, cause);
            log.error("坏件 {} 留底失败", path, parkError);
        }
    }

    /**
     * 读取某个命名空间下的值
     * @param namespace 命名空间
     * @param key 键
     * @param reader 从 JSON 取值的方式
     * @return 值，不存在时为空
     * @param <T> 值类型
     */
    @Override
    public <T> Optional<T> read(@NonNull String namespace, @NonNull String key, @NonNull Function<JSONObject, T> reader) {
        ensureLoaded();
        synchronized (lock) {
            return Optional.ofNullable(cache.getJSONObject(namespace))
                    .filter(data -> data.containsKey(key))
                    .map(reader);
        }
    }

    /**
     * 修改某个命名空间
     * @param namespace 命名空间
     * @param writer 修改方式，入参为该命名空间的 JSON 对象
     */
    @Override
    public void write(@NonNull String namespace, @NonNull Consumer<JSONObject> writer) {
        ensureLoaded();
        synchronized (lock) {
            cache.putIfAbsent(namespace, new JSONObject());
            writer.accept(cache.getJSONObject(namespace));
        }
    }

    /**
     * 某个命名空间在不在、却不是对象（被手改成字符串、数组、数字之类）
     * <p>
     * {@link #namespace} 对数组、数字静默给空对象，分不出「没有」与「坏了」，要 warn 的调用方先问这里
     * @param namespace 命名空间
     * @return 在且不是对象时返回 true
     */
    public boolean isMalformed(@NonNull String namespace) {
        ensureLoaded();
        synchronized (lock) {
            return cache.containsKey(namespace) && !(cache.get(namespace) instanceof Map);
        }
    }

    /**
     * 取得某个命名空间的快照
     * <p>
     * <b>必须是拷贝而不是本体。</b>调用方拿到之后会在锁外遍历 {@code keySet()}，
     * 而写入来自消息线程：群里有人发「开播@我」的同时开播推送正在读订阅名单，
     * 遍历中途结构发生变化就会抛 {@link java.util.ConcurrentModificationException}——
     * 偏偏是在最要紧的那一刻把推送打断。
     * <p>
     * 拷贝必须是深的：订阅名单是「会话 → 订阅者集合」的两层结构，
     * 浅拷贝只换掉外层，真正被遍历的内层还是那个活对象。
     * @param namespace 命名空间
     * @return 该命名空间的独立快照，不存在时为空对象
     */
    public JSONObject namespace(@NonNull String namespace) {
        ensureLoaded();
        synchronized (lock) {
            return Optional.ofNullable(cache.getJSONObject(namespace))
                    .map(NovaStateStore::deepCopy)
                    .orElseGet(JSONObject::new);
        }
    }

    /**
     * 深拷贝一个 JSON 对象
     * <p>
     * 只有 JSONObject 与 JSONArray 需要递归，其余值都是不可变的标量
     */
    private static JSONObject deepCopy(JSONObject source) {
        JSONObject copy = new JSONObject(source.size());
        for (Map.Entry<String, Object> entry : source.entrySet()) {
            copy.put(entry.getKey(), deepCopyValue(entry.getValue()));
        }
        return copy;
    }

    private static Object deepCopyValue(Object value) {
        if (value instanceof JSONObject nested) {
            return deepCopy(nested);
        }
        if (value instanceof JSONArray array) {
            JSONArray copy = new JSONArray(array.size());
            for (Object item : array) {
                copy.add(deepCopyValue(item));
            }
            return copy;
        }
        return value;
    }

    /** 在同一份状态上读取切换结果并补入选定的值。copyValue 返回 null 时略过，成功写盘后才更新缓存。 */
    public <T> T copyMissingKeyAndSave(String from, String to, Collection<String> namespaces,
                                      Function<String, Object> copyValue, Function<List<String>, T> describe) {
        ensureLoaded();
        synchronized (writeLock) {
            synchronized (lock) {
                if (diskSuspended) throw new IllegalStateException("运行状态文件目前无法读取，请检查后重启");
                JSONObject updated = new JSONObject(cache);
                List<String> skipped = new ArrayList<>();
                boolean changed = false;
                for (String namespace : namespaces) {
                    if (isMalformed(namespace)) throw new IllegalStateException("运行状态中的会话设置格式不正确");
                    JSONObject section = cache.getJSONObject(namespace);
                    if (section == null || !section.containsKey(from)) continue;
                    if (section.containsKey(to)) {
                        skipped.add(namespace);
                        continue;
                    }
                    Object value = copyValue.apply(namespace);
                    if (value == null) continue;
                    JSONObject copy = new JSONObject(section);
                    copy.put(to, deepCopyValue(value));
                    updated.put(namespace, copy);
                    changed = true;
                }
                T result = describe.apply(List.copyOf(skipped));
                if (changed) {
                    if (!write(updated.toJSONString())) throw new IllegalStateException("运行状态文件写入失败");
                    cache = updated;
                }
                return result;
            }
        }
    }

    /**
     * 删除一个命名空间并立即落盘
     * <p>
     * 给「功能撤掉后清残留」用的口：{@link #write} 只会越写越多，一段被撤功能留下的数据
     * 没有别的途径离开这个文件。段不存在时不写盘。
     * <p>
     * 删到一份不剩也要落盘——{@link #save()} 那条「空了不写」的规矩在这里恰恰是坑：
     * 它一跳过，盘上留着的还是带着死段的旧文件，下次启动会把刚删的又读回来，
     * 删除只在内存里成立过。所以这里连空对象也照写。
     * @param namespace 命名空间
     */
    public void remove(@NonNull String namespace) {
        tryRemove(namespace);
    }

    /**
     * 删除一个命名空间并立即落盘，报告是否写进了磁盘
     * <p>
     * 与 {@link #remove} 同一件事，多交回一个结果。磁盘写不进时内存里照样已经删掉。
     * @param namespace 命名空间
     * @return 写进了磁盘，或段本来就不在、无须写盘时为 true；本轮停写或写盘出错时为 false
     */
    public boolean tryRemove(@NonNull String namespace) {
        ensureLoaded();
        synchronized (writeLock) {
            String content;
            synchronized (lock) {
                if (cache.remove(namespace) == null) {
                    return true;
                }
                content = cache.toJSONString();
            }
            return write(content);
        }
    }

    /**
     * 立即落盘
     */
    @Override
    public void save() {
        trySave();
    }

    /**
     * 立即落盘，报告是否写进了磁盘
     * <p>
     * 与 {@link #save} 同一件事，多交回一个结果。写不进时内存不动，之后的自动保存照常再试。
     * @return 写进了磁盘，或从没写过东西、无须写盘时为 true；本轮停写或写盘出错时为 false
     */
    @Override
    public boolean trySave() {
        ensureLoaded();
        synchronized (writeLock) {
            String content;
            synchronized (lock) {
                if (cache.isEmpty()) {
                    // 从没写过东西的机器上不该凭空多出一个只有 {} 的文件
                    return true;
                }
                content = cache.toJSONString();
            }
            return write(content);
        }
    }

    /** 本次启动未能读取状态文件时，不得将空缓存当作已经完成设置迁移。 */
    public boolean isDiskSuspended() {
        ensureLoaded();
        return diskSuspended;
    }

    /**
     * 这一轮不写盘。第一次跳过时记一条，免得之后的保存一声不响。
     */
    private void noteSkippedSave() {
        synchronized (writeLock) {
            if (skipSaveNoted) {
                return;
            }
            skipSaveNoted = true;
        }
        log.warn("这次运行里的改动都不会存盘，修好后重启才恢复");
    }

    /**
     * 把序列化好的内容写进状态文件
     * <p>
     * 序列化在调用方的锁内、写盘在锁外：磁盘慢时不应阻塞消息线程上的订阅写入
     * @return 是否写进了磁盘
     */
    private boolean write(String content) {
        if (diskSuspended) {
            noteSkippedSave();
            return false;
        }
        try {
            DurableFiles.replace(path(), content);
            return true;
        } catch (Exception e) {
            log.error("保存运行状态至 {} 异常", path(), e);
            return false;
        }
    }

    /**
     * 状态文件路径，与直播数据同目录
     */
    private Path path() {
        Path liveData = Path.of(properties.getLive().getLiveDataPath());
        Path parent = liveData.getParent();
        return parent == null ? Path.of("state.json") : parent.resolve("state.json");
    }
}
