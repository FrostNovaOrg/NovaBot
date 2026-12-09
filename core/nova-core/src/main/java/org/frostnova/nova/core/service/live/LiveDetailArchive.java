package org.frostnova.nova.core.service.live;

import org.frostnova.nova.core.plugin.report.LiveHighlight;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.core.protocol.StandbyPhases;
import org.frostnova.nova.core.plugin.report.LiveDetail;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.lang.JsonlFiles;
import org.frostnova.nova.core.model.DanmuRecord;
import org.frostnova.nova.core.model.LiveGap;
import org.frostnova.nova.core.plugin.data.LiveGiftTotal;
import org.frostnova.nova.core.model.RoomInfoSnapshot;
import org.frostnova.nova.core.model.SeriesPeak;
import org.frostnova.nova.core.model.UserScore;
import org.frostnova.nova.core.util.DurableFiles;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 每场直播的全量明细留档
 * <p>
 * <b>场次归档留的是「这一场发生过」，本留档留的是「这一场的原始数据」。</b>
 * 曲线、排行榜、词频表、弹幕原文此前全都只活在本场数据里，
 * 画完那张报告图就随下一次开播清零——不是算不出来，是当时就没留。
 * <p>
 * <b>一场一个目录</b>，而不是像场次归档那样一行一条：明细动辄几十上百 KB，
 * 塞进同一个追加式文件会让「读某一场」变成扫全表；分目录之后，
 * 想看哪一场就只读那一场，也方便整场删除与整场导出。
 * <p>
 * 目录里两份，分开的理由是<b>写入时机不同</b>：
 * <ul>
 *     <li>{@code danmu.jsonl} —— 弹幕原文，<b>直播过程中逐条追加</b>。
 *         {@code SUPER_CHAT} 行可带 {@code val}（金额，元，与本场醒目留言金额同口径）；
 *         旧行缺少金额表示未知，读取不改写，也不补零。其他类型不写金额。
 *         追加写没有读改写周期，程序崩在中途也只丢最后一条，
 *         而攒在内存里等下播一起写，崩一次就是整场原文没了。</li>
 *     <li>{@code detail.json} —— 曲线、排行、词频、高能、标题、缺口，<b>下播时整份落盘</b>。
 *         这些在直播中一直在变，只有下播那一刻的值才是「这一场的」。</li>
 * </ul>
 * <p>
 * 同目录另有 {@code events.jsonl}：非弹幕事件的逐条流水，与弹幕原文同一把写锁、
 * 同一道封存闸、同一条数上限（各自 50 万行，互不占额）；失败只记日志。一行 JSON 以 {@code at}、{@code t} 打头，
 * 其余字段按调用方插入顺序附上。
 * <p>
 * <b>{@code detail.json} 的存在同时是「本场已封存」的标记</b>：它落盘之后，
 * 这一场的弹幕原文不再接收新的追加。没有这道闸的话，下播到次日开播之间的零星弹幕
 * 会继续追加进已归档的那一场——那些弹幕在统计里本就该被丢弃（开播清零时一并丢），
 * 而留档这一侧不丢，结果是<b>原文条数比场次里的弹幕数多出一截，且看不出多在哪</b>。
 * <p>
 * 例外是断线重连：下播后在重连间隔内再开播，算同一场接着播，见 {@link #reopen}。
 * 续上之后这道闸让开，真下播再落一次明细时重新关上。
 * <p>
 * 与 {@code details/} 同级的 {@code offair/<平台>-<uid>/<yyyy-MM-dd>.jsonl} 保存场外的上舰与续费
 * （{@code guard}）、付费礼物（{@code gift}）和盲盒（{@code box}）。文件名取事件 {@code at} 的 UTC 日期，
 * 每行与场内 {@code events.jsonl} 的字段、值和顺序相同。保留期沿用 {@code novabot.core.live.detail-retention-days}。
 * 设为 0 时永久保存。设为 N 天时，启动清理会删除文件名日期的次日 UTC 零点早于当前时刻减 N 天的文件。
 * 下播后若旧场目录已清理，仍按场外收录这三种流水，弹幕与其他事件也不会重建旧场目录。
 * <p>
 * ⚠️ <b>保留期默认永久</b>（{@code novabot.core.live.detail-retention-days} 为 0）：
 * 明细是唯一一份原始数据，删掉之后<b>连报告图都重画不出来</b>。
 * 要设上限得先想清楚「过期的那一场在界面上怎么表示」——
 * 一行点开是 404 与「这一场从来没有过报告」在使用者眼里长得一样。
 */
@Slf4j
@Service
public class LiveDetailArchive implements SmartLifecycle {
    /**
     * 留档根目录名，与场次归档同目录下的一个子目录
     */
    private static final String DIRECTORY_NAME = "details";

    /**
     * 明细本体的文件名
     */
    private static final String DETAIL_FILE = "detail.json";

    /**
     * 弹幕原文的文件名
     */
    private static final String DANMU_FILE = "danmu.jsonl";
    private static final String EVENT_FILE = "events.jsonl";

    /**
     * 续场标记。断线重连续上的那一场，在它之前落下的 {@code detail.json} 不算封存，
     * 直到真下播再落一次明细时删掉
     */
    private static final String RESUMED_FILE = "resumed";

    /**
     * 旁路文件名。只许一层文件名，避免写成目录或跑到这场外面
     */
    private static final Pattern SIDECAR_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");

    /**
     * 允许的平台名形状
     * <p>
     * 平台名会成为目录名的一部分，
     * 而查看明细那一支是从<b>请求路径</b>里取它的。白名单里容不下一个点号，
     * 路径穿越连拼都拼不出来。
     */
    private static final Pattern PLATFORM = Pattern.compile("[A-Za-z0-9_-]{1,32}");
    private static final Pattern OFFAIR_STREAMER = Pattern.compile("(.+?)-(0|-?[1-9][0-9]{0,18})");
    private static final Set<String> OFFAIR_TYPES = Set.of("guard", "gift", "box");

    /**
     * 一份 jsonl 文件最多留多少行
     * <p>
     * 每个 jsonl 文件各自 50 万行（弹幕、事件各算各的）。
     * 一场 12 小时、每秒 5 条是 216000 条，此为其上界再留余量。
     * 到顶之后不再收录并记一条日志，<b>而不是继续写</b>：
     * 无上界的追加写在异常场次（如没有正确下播、一直在收）下会把磁盘写满，
     * 而磁盘写满会连累的是整个程序，不只是这一份留档。
     */
    private static final int LINE_LIMIT = 500_000;

    private final NovaCoreProperties properties;

    private volatile boolean running;

    /**
     * 写锁。多个直播间可能同时下播，各写各的目录，但建目录与过期清理这两步会撞
     */
    private final Object writeLock = new Object();

    /**
     * 旁路文件的写锁。不跟某个留档对象走：同一场可能两处各拿各的对象同时写，
     * 后写的不能把先写完的那一份顶掉。
     */
    private static final Object SIDECAR_LOCK = new Object();

    /**
     * 各 jsonl 文件已留档的行数，按文件路径计（弹幕原文与事件流水各记各的）
     * <p>
     * 只服务于上限判定。<b>它不是行数的权威出处</b>——那一份是落盘的 JSONL 本身，
     * {@link #readDanmu} 与 {@link #readEvents} 数出来的才作数。两处若不一致，以文件为准：
     * 这份计数在进程重启后从文件重建，本就是文件的一个影子。
     */
    private final java.util.concurrent.ConcurrentHashMap<String, AtomicLong> lineCounts =
            new java.util.concurrent.ConcurrentHashMap<>();

    @Autowired
    public LiveDetailArchive(NovaCoreProperties properties) {
        this.properties = properties;
    }

    /**
     * 追加一条弹幕原文
     * <p>
     * <b>失败只记日志，绝不向上抛。</b>调用点在直播间消息线程上，
     * 留档写不进去不该连累事件分发本身。
     * <p>
     * 本场已经封存（{@code detail.json} 已落盘）时直接跳过，理由见类注释。
     * @param platform 直播平台
     * @param uid 主播 UID
     * @param startTime 本场开播时刻（毫秒），与场次归档里的 {@code startTime} 同值
     * @param record 一条弹幕原文
     */
    public void appendDanmu(@NonNull String platform, @NonNull Long uid, long startTime,
                            @NonNull DanmuRecord record) {
        appendDanmu(platform, uid, startTime, true, record);
    }

    /** 下播后仍可向尚未封存的目录追加原文，只有在播时才为首条原文建目录。 */
    public void appendDanmu(@NonNull String platform, @NonNull Long uid, long startTime, boolean live,
                            @NonNull DanmuRecord record) {
        Optional<Path> dir = directory(platform, uid, startTime);
        if (dir.isEmpty()) {
            return;
        }

        Path path = dir.get().resolve(DANMU_FILE);
        synchronized (writeLock) {
            if (closedForAppend(dir.get(), live)) {
                log.debug("{} 的这一场不再收录弹幕原文", uid);
                return;
            }

            // 条数记在内存里，而不是每条都去数一遍文件行数：那是每条弹幕一次全文件扫描，
            // 一场几万条就是几亿行的读——上限本是防磁盘写满的，别让它自己成为性能事故。
            // 首次遇到这一场时数一遍（进程中途重启后接着数），此后只加一
            long count = lineCounts.computeIfAbsent(path.toString(), key -> new AtomicLong(countLines(path))).get();
            if (count >= LINE_LIMIT) {
                if (count == LINE_LIMIT) {
                    log.warn("主播 {} 本场弹幕原文已达上限 {} 条, 后续不再留档", uid, LINE_LIMIT);
                    lineCounts.get(path.toString()).incrementAndGet();
                }
                return;
            }

            try {
                if (live) {
                    Files.createDirectories(dir.get());
                }
                // 上一行没写完时先补一个换行，把坏的半行隔开——半行不该连累下一句弹幕
                JsonlFiles.separateTruncatedTail(path);
                Files.writeString(path, toJson(record).toJSONString() + System.lineSeparator(),
                        StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                lineCounts.get(path.toString()).incrementAndGet();
            } catch (IOException e) {
                log.debug("留档弹幕原文失败: {}", e.getMessage());
            }
        }
    }

    /** 追加一条事件流水；本场已封存时按场外规则留档。 */
    public void appendEvent(@NonNull String platform, @NonNull Long uid, long startTime, long at,
                            @NonNull String type, @NonNull Map<String, Object> fields) {
        appendEvent(platform, uid, Optional.of(startTime), at, type, fields);
    }

    /** 没有可归属的开播时刻时，只收录场外的三种付费事件。 */
    public void appendEvent(@NonNull String platform, @NonNull Long uid, @NonNull Optional<Long> startTime, long at,
                            @NonNull String type, @NonNull Map<String, Object> fields) {
        appendEvent(platform, uid, startTime, true, at, type, fields);
    }

    /** 下播后若开播时刻对应的目录已清理，按场外规则留档。 */
    public void appendEvent(@NonNull String platform, @NonNull Long uid, @NonNull Optional<Long> startTime,
                            boolean live, long at, @NonNull String type, @NonNull Map<String, Object> fields) {
        if (fields.containsKey("at") || fields.containsKey("t")) {
            throw new IllegalArgumentException("fields must not contain at or t");
        }
        if (!PLATFORM.matcher(platform).matches()) {
            return;
        }
        Path session = startTime.map(start -> sessionDirectory(platform, uid, start)).orElse(null);
        synchronized (writeLock) {
            boolean offair = session == null || closedForAppend(session, live);
            Path path;
            if (offair) {
                if (!OFFAIR_TYPES.contains(type)) {
                    if (session != null) {
                        log.debug("{} 的这一场不再收录事件流水", uid);
                    }
                    return;
                }
                LocalDate day = LocalDate.ofInstant(Instant.ofEpochMilli(at), ZoneOffset.UTC);
                path = offairRoot().resolve(platform + "-" + uid).resolve(day + ".jsonl");
            } else {
                path = session.resolve(EVENT_FILE);
            }
            try {
                AtomicLong count = lineCounts.computeIfAbsent(path.toString(),
                        key -> new AtomicLong(Math.min(countLines(path), LINE_LIMIT)));
                if (count.get() >= LINE_LIMIT) {
                    if (count.get() == LINE_LIMIT) {
                        log.warn("主播 {} {}事件流水已达上限 {} 条, 后续不再留档",
                                uid, offair ? path.getFileName() : "本场", LINE_LIMIT);
                        count.incrementAndGet();
                    }
                    return;
                }
                JSONObject json = new JSONObject();
                json.put("at", at);
                json.put("t", type);
                fields.forEach(json::put);
                if (offair || live) {
                    Files.createDirectories(path.getParent());
                }
                // 同上：半行不该连累下一条事件
                JsonlFiles.separateTruncatedTail(path);
                Files.writeString(path, json.toJSONString() + System.lineSeparator(),
                        StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                count.incrementAndGet();
            } catch (IOException | UncheckedIOException e) {
                lineCounts.remove(path.toString());
                log.debug("留档事件流水失败: {}", e.getMessage());
            }
        }
    }

    /**
     * 整份留下这一场的明细
     * <p>
     * <b>失败只记日志，绝不向上抛</b>，理由同场次归档：调用点在下播事件里。
     * <p>
     * 走 {@link DurableFiles#replace}：先写同目录临时文件、刷盘，再换名落到目标上。
     * 直接往目标文件上写的话，写到一半被读到的是半份 JSON，
     * 而<b>一份解析失败的明细与「这一场没有明细」在读取方眼里长得一样</b>。
     * @param detail 本场明细
     */
    public void store(@NonNull LiveDetail detail) {
        Optional<Path> dir = directory(detail.platform(), detail.uid(), detail.startTime());
        if (dir.isEmpty()) {
            log.warn("平台名 {} 不能作为目录名, 本场明细不留档", detail.platform());
            return;
        }

        synchronized (writeLock) {
            try {
                Files.createDirectories(dir.get());
                DurableFiles.replace(dir.get().resolve(DETAIL_FILE), toJson(detail).toJSONString());
                // 明细先落定再摘标记：摘在前面而写失败的话，续场就成了一场封住却没有整场明细的
                unmarkResumed(dir.get());
                log.info("已留档 {} 的一场直播明细: {} 条序列, {} 张排行", detail.uname(),
                        detail.series() == null ? 0 : detail.series().size(),
                        detail.rankings() == null ? 0 : detail.rankings().size());
            } catch (IOException e) {
                log.error("留档直播明细失败, 该场的报告将无法重新绘制", e);
            }
        }
    }

    /**
     * 断线重连续上了这一场：此后的弹幕原文与事件流水照常收进来
     * <p>
     * 下播那一刻已经把明细落了盘，按类注释那道闸这一场就封住了；可重连间隔内再开播
     * 算的是同一场，后半场的原文要接着写进同一个目录。这里留一个标记让闸让开，
     * 真下播（或补档）再落一次明细时由 {@link #store} 摘掉。
     * 这一场还没落过明细时什么都不做：本就没封。下播之后、续上之前来的零星弹幕照旧不收。
     * <p>
     * 失败只记日志：调用点在开播事件里。
     * @param platform 直播平台
     * @param uid 主播 UID
     * @param startTime 本场开播时刻（毫秒）
     */
    public void reopen(@NonNull String platform, @NonNull Long uid, long startTime) {
        Optional<Path> dir = directory(platform, uid, startTime);
        if (dir.isEmpty()) {
            return;
        }
        synchronized (writeLock) {
            if (!Files.exists(dir.get().resolve(DETAIL_FILE))) {
                return;
            }
            try {
                Files.writeString(dir.get().resolve(RESUMED_FILE), "", StandardCharsets.UTF_8);
                log.info("{} 断线重连续上了开播于 {} 的那一场, 弹幕原文与事件流水接着收", uid, startTime);
            } catch (IOException e) {
                log.warn("续场标记写不进去, 这一场后半段的弹幕原文与事件流水不会留档: {}", e.getMessage());
            }
        }
    }

    /**
     * 摘续场标记。摘不掉只记日志：明细已经落定，只是这一场还没封口
     */
    private void unmarkResumed(Path dir) {
        try {
            Files.deleteIfExists(dir.resolve(RESUMED_FILE));
        } catch (IOException e) {
            log.warn("明细已留档, 但续场标记摘不掉, 这一场此后的弹幕原文与事件流水仍会收: {}", e.getMessage());
        }
    }

    /**
     * 下播后不重建已清理的目录。目录仍在时，明细已落盘且没有续场标记才算封存。
     */
    private boolean closedForAppend(Path dir, boolean live) {
        if (!live && Files.notExists(dir)) {
            return true;
        }
        return Files.exists(dir.resolve(DETAIL_FILE)) && !Files.exists(dir.resolve(RESUMED_FILE));
    }

    /**
     * 在这场目录里另留一份文件。已有同名的就不覆盖，空内容不写。
     * <p>
     * 跟 {@code detail.json} 是否已经落下无关：那份落盘之后这场不再收弹幕，
     * 这份是下播当时才拿得到的东西，要能在那之后写进来。
     * 先写临时文件再改名落下，读的人不会看到写了一半的内容。
     * 这张盘不能原子改名时，改用普通改名，仍然不会盖住已经写下的那一份。
     * @param platform 直播平台
     * @param uid 主播 UID
     * @param startTime 本场开播时刻（毫秒）
     * @param fileName 文件名，不含目录
     * @param body 整份内容
     * @return 这次是否写出了新文件
     */
    public boolean writeOnce(@NonNull String platform, @NonNull Long uid, long startTime,
                             @NonNull String fileName, @NonNull String body) {
        if (body.isBlank() || !SIDECAR_NAME.matcher(fileName).matches()) {
            return false;
        }
        Optional<Path> dir = directory(platform, uid, startTime);
        if (dir.isEmpty()) {
            return false;
        }

        synchronized (SIDECAR_LOCK) {
            Path temp = null;
            try {
                Files.createDirectories(dir.get());
                Path target = dir.get().resolve(fileName);
                if (Files.exists(target)) {
                    return false;
                }
                temp = Files.createTempFile(dir.get(), "side-", ".part");
                Files.writeString(temp, body, StandardCharsets.UTF_8);
                try {
                    Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
                    temp = null;
                } catch (FileAlreadyExistsException already) {
                    return false;
                } catch (AtomicMoveNotSupportedException | UnsupportedOperationException unsupported) {
                    if (Files.exists(target)) {
                        return false;
                    }
                    try {
                        Files.move(temp, target);
                        temp = null;
                    } catch (FileAlreadyExistsException already) {
                        return false;
                    }
                }
                return true;
            } catch (IOException e) {
                log.warn("留下 {} 失败: {}", fileName, e.getMessage());
                return false;
            } finally {
                if (temp != null) {
                    try {
                        Files.deleteIfExists(temp);
                    } catch (IOException ignored) {
                        // 临时文件留在当场目录里，名字不是正式文件，读的时候不会当成名单
                    }
                }
            }
        }
    }

    /**
     * 读这场目录里的一份旁路文件
     * @param platform 直播平台
     * @param uid 主播 UID
     * @param startTime 本场开播时刻（毫秒）
     * @param fileName 文件名，不含目录
     * @return 文件内容，没有或读不出来时为空
     */
    public Optional<String> readText(@NonNull String platform, @NonNull Long uid, long startTime,
                                     @NonNull String fileName) {
        if (!SIDECAR_NAME.matcher(fileName).matches()) {
            return Optional.empty();
        }
        Optional<Path> dir = directory(platform, uid, startTime);
        if (dir.isEmpty()) {
            return Optional.empty();
        }
        Path path = dir.get().resolve(fileName);
        if (!Files.isRegularFile(path)) {
            return Optional.empty();
        }
        try {
            return Optional.of(Files.readString(path, StandardCharsets.UTF_8));
        } catch (IOException e) {
            log.debug("读取 {} 失败: {}", fileName, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 读一场的明细
     * @param platform 直播平台
     * @param uid 主播 UID
     * @param startTime 本场开播时刻（毫秒）
     * @return 明细，没留下过或读不出来时为空
     */
    public Optional<LiveDetail> read(@NonNull String platform, @NonNull Long uid, long startTime) {
        Optional<Path> dir = directory(platform, uid, startTime);
        if (dir.isEmpty()) {
            return Optional.empty();
        }

        Path path = dir.get().resolve(DETAIL_FILE);
        if (!Files.isRegularFile(path)) {
            return Optional.empty();
        }

        try {
            return Optional.ofNullable(parse(JSON.parseObject(Files.readString(path, StandardCharsets.UTF_8))));
        } catch (Exception e) {
            log.error("读取直播明细失败", e);
            return Optional.empty();
        }
    }

    /** 明细文件的版本标记；只读取元数据，供派生统计缓存判断是否仍可复用。 */
    public Optional<FileStamp> detailStamp(String platform, Long uid, long startTime) {
        var dir = directory(platform, uid, startTime);
        if (dir.isEmpty()) return Optional.empty();
        try {
            var attributes = Files.readAttributes(dir.get().resolve(DETAIL_FILE),
                    java.nio.file.attribute.BasicFileAttributes.class);
            return attributes.isRegularFile()
                    ? Optional.of(new FileStamp(attributes.lastModifiedTime(), attributes.size())) : Optional.empty();
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    public record FileStamp(java.nio.file.attribute.FileTime modified, long size) {}

    /**
     * 读一场的弹幕原文
     * <p>
     * ⚠️ <b>整份读进内存</b>：一场十万条约十几 MB，调用点只有「重画报告」与人工导出两处，
     * 都不是热路径。真要按时间段取时再加一支带区间的读法，不要让这一支变成流式而调用方不知道。
     * <p>
     * 坏行跳过而不是整场判死：原文是一次性的，这一场丢了再也补不回来。
     * @param platform 直播平台
     * @param uid 主播 UID
     * @param startTime 本场开播时刻（毫秒）
     * @return 按落盘顺序排列的弹幕原文，没留下过时为空表
     */
    public List<DanmuRecord> readDanmu(@NonNull String platform, @NonNull Long uid, long startTime) {
        Optional<Path> dir = directory(platform, uid, startTime);
        if (dir.isEmpty()) {
            return List.of();
        }

        List<DanmuRecord> result = new ArrayList<>();
        try (Stream<String> lines = JsonlFiles.lines(dir.get().resolve(DANMU_FILE))) {
            lines.forEach(line -> {
                DanmuRecord record = parseDanmu(line);
                if (record != null) {
                    result.add(record);
                }
            });
        } catch (NoSuchFileException e) {
            return List.of();
        } catch (IOException e) {
            log.error("读取弹幕原文失败", e);
            return List.of();
        }
        return result;
    }

    /**
     * 这一场弹幕原文的字节数。文件不在时为空。
     * @param platform 直播平台
     * @param uid 主播 UID
     * @param startTime 本场开播时刻（毫秒）
     * @return 文件大小，没有这份文件时为空
     */
    public Optional<Long> danmuFileSize(@NonNull String platform, @NonNull Long uid, long startTime) {
        Optional<Path> file = danmuFile(platform, uid, startTime);
        if (file.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(Files.size(file.get()));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    /**
     * 读一场弹幕原文。文件不在或读失败时为空；文件在、哪怕一条都没有，也是一份空表。
     * <p>
     * 与 {@link #readDanmu} 的差别只在「没有这份文件」能不能看出来。
     * @param platform 直播平台
     * @param uid 主播 UID
     * @param startTime 本场开播时刻（毫秒）
     * @return 按落盘顺序的原文，没有文件或读失败时为空
     */
    public Optional<List<DanmuRecord>> readDanmuPresent(@NonNull String platform, @NonNull Long uid, long startTime) {
        Optional<Path> file = danmuFile(platform, uid, startTime);
        if (file.isEmpty()) {
            return Optional.empty();
        }
        List<DanmuRecord> result = new ArrayList<>();
        try (Stream<String> lines = JsonlFiles.lines(file.get())) {
            lines.forEach(line -> {
                DanmuRecord record = parseDanmu(line);
                if (record != null) {
                    result.add(record);
                }
            });
        } catch (IOException e) {
            return Optional.empty();
        }
        return Optional.of(result);
    }

    private Optional<Path> danmuFile(String platform, Long uid, long startTime) {
        Optional<Path> dir = directory(platform, uid, startTime);
        if (dir.isEmpty()) {
            return Optional.empty();
        }
        Path file = dir.get().resolve(DANMU_FILE);
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        return Optional.of(file);
    }

    /** 读一场的事件流水。文件不存在回空列表；坏行跳过。 */
    public List<Map<String, Object>> readEvents(@NonNull String platform, @NonNull Long uid, long startTime) {
        Optional<Path> dir = directory(platform, uid, startTime);
        if (dir.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> result = new ArrayList<>();
        try (Stream<String> lines = JsonlFiles.lines(dir.get().resolve(EVENT_FILE))) {
            lines.forEach(line -> {
                try {
                    JSONObject json = JSON.parseObject(line);
                    if (json != null) {
                        result.add(json);
                    }
                } catch (Exception e) {
                    log.debug("跳过事件流水里无法解析的一行: {}", e.getMessage());
                }
            });
        } catch (NoSuchFileException e) {
            return List.of();
        } catch (IOException e) {
            log.error("读取事件流水失败", e);
            return List.of();
        }
        return result;
    }

    /**
     * 这一场有没有留下明细
     * <p>
     * 场次列表据此决定哪一行点得开：报告图可能已过期删掉，只要明细还在就重画得出来。
     * @param platform 直播平台
     * @param uid 主播 UID
     * @param startTime 本场开播时刻（毫秒）
     * @return 是否有明细
     */
    public boolean has(@NonNull String platform, @NonNull Long uid, long startTime) {
        return directory(platform, uid, startTime)
                .map(dir -> dir.resolve(DETAIL_FILE))
                .filter(Files::isRegularFile)
                .isPresent();
    }

    /**
     * 清一次过期明细。挂在过门之后：等锁的那段时间里不删盘上的旧明细。
     * 清理只挂在启动上：挂到落盘上的话，一场开播时刻已在保留窗口外的直播会把自己刚写的明细当场删掉。
     * 默认永久保留，因此这一趟默认什么都不做。
     */
    public void purgeOnStartup() {
        purgeExpired();
    }

    @Override
    public void start() {
        purgeOnStartup();
        running = true;
    }

    @Override
    public void stop() {
        running = false;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return StandbyPhases.AFTER_GATE;
    }

    @Override
    public boolean isAutoStartup() {
        return true;
    }

    /**
     * 删掉过期的明细
     * <p>
     * 保留天数为 0 时什么都不做——默认就是 0，<b>明细默认永久保留</b>。
     * 按<b>开播时刻</b>判过期而不是按文件修改时间：后者会被一次备份还原、一次目录整体拷贝
     * 全部刷新成「今天」，于是保留期形同虚设，而这件事不会有任何地方报错。
     */
    void purgeExpired() {
        int days = properties.getLive().getDetailRetentionDays();
        if (days <= 0) {
            return;
        }

        long deadline = System.currentTimeMillis() - days * 86_400_000L;
        purgeExpiredOffair(Instant.ofEpochMilli(deadline));
        Path root = root();
        if (!Files.isDirectory(root)) {
            return;
        }

        try (Stream<Path> dirs = Files.list(root)) {
            for (Path dir : (Iterable<Path>) dirs::iterator) {
                Long start = startTimeOf(dir.getFileName().toString());
                if (start == null || start >= deadline) {
                    continue;
                }
                deleteRecursively(dir);
                log.info("已删除过期的直播明细: {}", dir.getFileName());
            }
        } catch (IOException e) {
            log.error("清理过期直播明细失败", e);
        }
    }

    private void purgeExpiredOffair(Instant deadline) {
        Path root = offairRoot();
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        synchronized (writeLock) {
            try (var rooms = Files.newDirectoryStream(root)) {
                for (Path room : rooms) {
                    if (Files.isDirectory(room, LinkOption.NOFOLLOW_LINKS) && isOffairStreamer(room)) {
                        purgeOffairDays(room, deadline);
                    }
                }
            } catch (IOException | DirectoryIteratorException e) {
                log.error("清理场外流水失败: {}", root, e);
            }
        }
    }

    private void purgeOffairDays(Path room, Instant deadline) {
        try (var files = Files.newDirectoryStream(room, "*.jsonl")) {
            for (Path file : files) {
                if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && expiredOffairDay(file, deadline)) {
                    Files.deleteIfExists(file);
                    lineCounts.remove(file.toString());
                }
            }
        } catch (IOException | DirectoryIteratorException e) {
            log.error("清理场外流水失败: {}", room, e);
        }
    }

    private boolean isOffairStreamer(Path room) {
        var name = OFFAIR_STREAMER.matcher(room.getFileName().toString());
        if (!name.matches() || !PLATFORM.matcher(name.group(1)).matches()) {
            return false;
        }
        try {
            Long.parseLong(name.group(2));
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private boolean expiredOffairDay(Path file, Instant deadline) {
        String name = file.getFileName().toString();
        if (name.length() != "yyyy-MM-dd.jsonl".length() || !name.endsWith(".jsonl")) {
            return false;
        }
        try {
            LocalDate day = LocalDate.parse(name.substring(0, 10));
            return day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().isBefore(deadline);
        } catch (DateTimeParseException e) {
            return false;
        }
    }

    /**
     * 从目录名末段取开播时刻，认不出时为空
     * <p>
     * 认不出的目录一律不动：这个目录下可能有别人放的东西，
     * <b>清理程序删掉自己不认识的东西，比留着不该留的更糟</b>。
     */
    private Long startTimeOf(String name) {
        int index = name.lastIndexOf('-');
        if (index < 0) {
            return null;
        }
        try {
            return Long.parseLong(name.substring(index + 1));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private void deleteRecursively(Path dir) throws IOException {
        try (Stream<Path> entries = Files.list(dir)) {
            for (Path entry : (Iterable<Path>) entries::iterator) {
                Files.deleteIfExists(entry);
            }
        }
        Files.deleteIfExists(dir);
    }

    /**
     * 数一份文件有多少行，文件不在或读不出时为 0
     */
    private long countLines(Path path) {
        if (!Files.isRegularFile(path)) {
            return 0;
        }
        try (Stream<String> lines = JsonlFiles.lines(path)) {
            return lines.count();
        } catch (IOException e) {
            log.debug("数弹幕原文行数失败: {}", e.getMessage());
            return 0;
        }
    }

    // ================ 序列化 ================
    // 手写而不是靠反射自动转：这份 JSON 是给「后续开发」读的接口面，
    // 字段名与嵌套形状必须是一次显式的决定。自动转的话，
    // 改一个字段名就悄悄改了留档格式，而已经落盘的那些一份都改不了。

    private JSONObject toJson(LiveDetail detail) {
        JSONObject json = new JSONObject();
        json.put("version", detail.version());
        json.put("platform", detail.platform());
        json.put("uid", detail.uid());
        json.put("uname", detail.uname());
        json.put("roomId", detail.roomId());
        json.put("startTime", detail.startTime());
        json.put("endTime", detail.endTime());
        json.put("durationSeconds", detail.durationSeconds());
        json.put("metrics", detail.metrics() == null ? new JSONObject() : new JSONObject(detail.metrics()));
        json.put("userCounts", detail.userCounts() == null ? new JSONObject() : new JSONObject(detail.userCounts()));

        JSONObject series = new JSONObject();
        if (detail.series() != null) {
            detail.series().forEach((metric, buckets) -> {
                JSONObject one = new JSONObject();
                buckets.forEach((at, value) -> one.put(String.valueOf(at), value));
                series.put(metric, one);
            });
        }
        json.put("series", series);

        JSONObject rankings = new JSONObject();
        if (detail.rankings() != null) {
            detail.rankings().forEach((metric, users) -> {
                JSONArray one = new JSONArray();
                for (UserScore user : users) {
                    JSONObject entry = new JSONObject();
                    entry.put("uid", user.userUid());
                    entry.put("uname", user.userName());
                    entry.put("face", user.userFace());
                    entry.put("score", user.score());
                    one.add(entry);
                }
                rankings.put(metric, one);
            });
        }
        json.put("rankings", rankings);

        json.put("words", detail.words() == null ? new JSONObject() : new JSONObject(detail.words()));

        JSONArray gifts = new JSONArray();
        if (detail.gifts() != null) {
            for (LiveGiftTotal gift : detail.gifts()) {
                JSONObject entry = new JSONObject();
                if (gift.id() != null) {
                    entry.put("id", gift.id());
                }
                entry.put("name", gift.name());
                entry.put("price", gift.price());
                entry.put("count", gift.count());
                if (gift.url() != null && !gift.url().isBlank()) {
                    entry.put("url", gift.url());
                }
                gifts.add(entry);
            }
        }
        json.put("gifts", gifts);

        JSONArray highlights = new JSONArray();
        if (detail.highlights() != null) {
            for (LiveHighlight highlight : detail.highlights()) {
                JSONObject entry = new JSONObject();
                entry.put("at", highlight.at());
                entry.put("value", highlight.value());
                entry.put("ratio", highlight.ratio());
                highlights.add(entry);
            }
        }
        json.put("highlights", highlights);

        JSONArray titles = new JSONArray();
        if (detail.titles() != null) {
            for (RoomInfoSnapshot title : detail.titles()) {
                JSONObject entry = new JSONObject();
                entry.put("at", title.at());
                entry.put("title", title.title());
                entry.put("area", title.area());
                titles.add(entry);
            }
        }
        json.put("titles", titles);

        JSONArray gaps = new JSONArray();
        if (detail.gaps() != null) {
            for (LiveGap gap : detail.gaps()) {
                JSONObject entry = new JSONObject();
                entry.put("from", gap.from());
                entry.put("to", gap.to());
                entry.put("reason", gap.reason() == null ? LiveGap.Reason.UNKNOWN.name() : gap.reason().name());
                gaps.add(entry);
            }
        }
        json.put("gaps", gaps);

        JSONObject peaks = new JSONObject();
        if (detail.peaks() != null) {
            detail.peaks().forEach((metric, peak) -> {
                JSONObject entry = new JSONObject();
                entry.put("at", peak.at());
                entry.put("value", peak.value());
                peaks.put(metric, entry);
            });
        }
        json.put("peaks", peaks);

        return json;
    }

    private JSONObject toJson(DanmuRecord record) {
        JSONObject json = new JSONObject();
        json.put("at", record.at());
        json.put("uid", record.uid());
        json.put("uname", record.uname());
        json.put("text", record.text());
        if (record.recovered()) {
            json.put("recovered", true);
        }
        json.put("type", record.type() == null ? DanmuRecord.Type.DANMU.name() : record.type().name());
        if (record.type() == DanmuRecord.Type.SUPER_CHAT && record.value() != null) {
            json.put("val", record.value());
        }
        return json;
    }

    private LiveDetail parse(JSONObject json) {
        if (json == null) {
            return null;
        }

        Map<String, Double> metrics = new LinkedHashMap<>();
        JSONObject rawMetrics = json.getJSONObject("metrics");
        if (rawMetrics != null) {
            rawMetrics.forEach((key, value) -> metrics.put(key, ((Number) value).doubleValue()));
        }

        Map<String, Integer> userCounts = new LinkedHashMap<>();
        JSONObject rawCounts = json.getJSONObject("userCounts");
        if (rawCounts != null) {
            rawCounts.forEach((key, value) -> userCounts.put(key, ((Number) value).intValue()));
        }

        Map<String, Map<Long, Double>> series = new LinkedHashMap<>();
        JSONObject rawSeries = json.getJSONObject("series");
        if (rawSeries != null) {
            for (String metric : rawSeries.keySet()) {
                JSONObject buckets = rawSeries.getJSONObject(metric);
                if (buckets == null) {
                    continue;
                }
                // TreeMap：曲线的横轴是时间，读出来就该是按时间递增的，与 getLiveSeries 同形
                Map<Long, Double> one = new TreeMap<>();
                for (String at : buckets.keySet()) {
                    try {
                        one.put(Long.parseLong(at), buckets.getDoubleValue(at));
                    } catch (NumberFormatException e) {
                        log.debug("跳过明细序列中的非法时间格: {}", at);
                    }
                }
                series.put(metric, one);
            }
        }

        Map<String, List<UserScore>> rankings = new LinkedHashMap<>();
        JSONObject rawRankings = json.getJSONObject("rankings");
        if (rawRankings != null) {
            for (String metric : rawRankings.keySet()) {
                JSONArray users = rawRankings.getJSONArray(metric);
                if (users == null) {
                    continue;
                }
                List<UserScore> one = new ArrayList<>(users.size());
                for (int i = 0; i < users.size(); i++) {
                    JSONObject entry = users.getJSONObject(i);
                    if (entry == null) {
                        continue;
                    }
                    one.add(new UserScore(entry.getLong("uid"), entry.getString("uname"),
                            entry.getString("face"), entry.getDoubleValue("score")));
                }
                rankings.put(metric, one);
            }
        }

        Map<String, Integer> words = new LinkedHashMap<>();
        JSONObject rawWords = json.getJSONObject("words");
        if (rawWords != null) {
            rawWords.forEach((key, value) -> words.put(key, ((Number) value).intValue()));
        }

        List<LiveHighlight> highlights = new ArrayList<>();
        JSONArray rawHighlights = json.getJSONArray("highlights");
        if (rawHighlights != null) {
            for (int i = 0; i < rawHighlights.size(); i++) {
                JSONObject entry = rawHighlights.getJSONObject(i);
                if (entry != null) {
                    highlights.add(new LiveHighlight(
                            entry.getLongValue("at"), entry.getDoubleValue("value"), entry.getDoubleValue("ratio")));
                }
            }
        }

        List<RoomInfoSnapshot> titles = new ArrayList<>();
        JSONArray rawTitles = json.getJSONArray("titles");
        if (rawTitles != null) {
            for (int i = 0; i < rawTitles.size(); i++) {
                JSONObject entry = rawTitles.getJSONObject(i);
                if (entry != null) {
                    titles.add(new RoomInfoSnapshot(entry.getLongValue("at"),
                            entry.getString("title"), entry.getString("area")));
                }
            }
        }

        List<LiveGap> gaps = new ArrayList<>();
        JSONArray rawGaps = json.getJSONArray("gaps");
        if (rawGaps != null) {
            for (int i = 0; i < rawGaps.size(); i++) {
                JSONObject entry = rawGaps.getJSONObject(i);
                if (entry != null) {
                    gaps.add(new LiveGap(entry.getLongValue("from"), entry.getLongValue("to"),
                            parseReason(entry.getString("reason"))));
                }
            }
        }

        Map<String, SeriesPeak> peaks = new LinkedHashMap<>();
        JSONObject rawPeaks = json.getJSONObject("peaks");
        if (rawPeaks != null) {
            for (String metric : rawPeaks.keySet()) {
                JSONObject entry = rawPeaks.getJSONObject(metric);
                if (entry != null) {
                    peaks.put(metric, new SeriesPeak(entry.getLongValue("at"), entry.getDoubleValue("value")));
                }
            }
        }

        List<LiveGiftTotal> gifts = new ArrayList<>();
        JSONArray rawGifts = json.getJSONArray("gifts");
        if (rawGifts != null) {
            for (int i = 0; i < rawGifts.size(); i++) {
                JSONObject entry = rawGifts.getJSONObject(i);
                if (entry == null) {
                    continue;
                }
                String icon = entry.getString("url");
                gifts.add(new LiveGiftTotal(
                        entry.containsKey("id") ? entry.getLong("id") : null,
                        entry.getString("name"),
                        entry.getDoubleValue("price"),
                        entry.getIntValue("count"),
                        icon == null || icon.isBlank() ? null : icon));
            }
        }

        return new LiveDetail(
                json.getIntValue("version"),
                json.getString("platform"),
                json.getLong("uid"),
                json.getString("uname"),
                json.getLong("roomId"),
                json.getLongValue("startTime"),
                json.getLongValue("endTime"),
                json.getLongValue("durationSeconds"),
                metrics, userCounts, series, rankings, words, highlights, titles, gaps, peaks, gifts);
    }

    /**
     * 解析缺口成因，认不出的一律当作「原因未定」
     * <p>
     * 与场次归档把认不出的结束原因当作「正常」相反，这里退到 {@code UNKNOWN}：
     * 那边编一个「正常」出来只会少报一次事故，这边编一个「维护」出来
     * 是<b>替这段空白编了一个成因</b>，而「不知道为什么没采到」才是该有人去查的那件。
     */
    private LiveGap.Reason parseReason(String name) {
        if (name == null || name.isBlank()) {
            return LiveGap.Reason.UNKNOWN;
        }
        try {
            return LiveGap.Reason.valueOf(name);
        } catch (IllegalArgumentException e) {
            return LiveGap.Reason.UNKNOWN;
        }
    }

    private DanmuRecord parseDanmu(String line) {
        if (line == null || line.isBlank()) {
            return null;
        }
        try {
            JSONObject json = JSON.parseObject(line);
            DanmuRecord.Type type;
            try {
                type = DanmuRecord.Type.valueOf(json.getString("type"));
            } catch (Exception e) {
                type = DanmuRecord.Type.DANMU;
            }
            return new DanmuRecord(json.getLongValue("at"), json.getLong("uid"),
                    json.getString("uname"), json.getString("text"), type, json.getBooleanValue("recovered"),
                    type == DanmuRecord.Type.SUPER_CHAT ? json.getDouble("val") : null);
        } catch (Exception e) {
            log.debug("跳过弹幕原文里无法解析的一行: {}", e.getMessage());
            return null;
        }
    }

    // ================ 路径 ================

    /**
     * 一场明细的目录，平台名不合形状时为空
     */
    private Optional<Path> directory(String platform, Long uid, long startTime) {
        if (platform == null || uid == null || !PLATFORM.matcher(platform).matches()) {
            return Optional.empty();
        }
        return Optional.of(sessionDirectory(platform, uid, startTime));
    }

    private Path sessionDirectory(String platform, Long uid, long startTime) {
        return root().resolve(platform + "-" + uid + "-" + startTime);
    }

    private Path offairRoot() {
        return root().resolveSibling("offair");
    }

    /**
     * 留档根目录，与场次归档同目录下的 {@code details/}
     */
    private Path root() {
        Path liveData = Path.of(properties.getLive().getLiveDataPath());
        Path parent = liveData.getParent();
        return parent == null ? Path.of(DIRECTORY_NAME) : parent.resolve(DIRECTORY_NAME);
    }

    /**
     * 已留档的场次，按开播时刻升序
     * <p>
     * 供人工导出与「这台机器上还留着哪几场」用。<b>目录名是唯一的出处</b>——
     * 逐个打开 {@code detail.json} 去读里面的 {@code startTime} 也行，
     * 但那样一次列举就要读几百个文件，而两处若不一致，问题恰恰出在写目录名那一步。
     * @return 平台、uid 与开播时刻
     */
    public List<Archived> list() {
        Path root = root();
        if (!Files.isDirectory(root)) {
            return List.of();
        }

        List<Archived> result = new ArrayList<>();
        try (Stream<Path> dirs = Files.list(root)) {
            for (Path dir : (Iterable<Path>) dirs::iterator) {
                if (!Files.isRegularFile(dir.resolve(DETAIL_FILE))) {
                    continue;
                }
                String name = dir.getFileName().toString();
                int last = name.lastIndexOf('-');
                int middle = last <= 0 ? -1 : name.lastIndexOf('-', last - 1);
                if (middle <= 0) {
                    continue;
                }
                try {
                    result.add(new Archived(name.substring(0, middle),
                            Long.parseLong(name.substring(middle + 1, last)),
                            Long.parseLong(name.substring(last + 1))));
                } catch (NumberFormatException e) {
                    log.debug("跳过认不出的明细目录: {}", name);
                }
            }
        } catch (IOException e) {
            log.error("列举直播明细失败", e);
            return List.of();
        }

        result.sort(Comparator.comparingLong(Archived::startTime));
        return result;
    }

    /** 最近一场已有完整明细的下播报告，不包含正在采集的场次。 */
    public Optional<LiveDetail> latest(String platform, Long uid) {
        return list().stream()
                .filter(one -> platform.equals(one.platform()) && uid.equals(one.uid()))
                .sorted(Comparator.comparingLong(Archived::startTime).reversed())
                .map(one -> read(platform, uid, one.startTime()))
                .flatMap(Optional::stream)
                .filter(one -> platform.equals(one.platform()) && uid.equals(one.uid())
                        && one.endTime() > one.startTime())
                .findFirst();
    }

    /**
     * 一场已留档的明细
     * @param platform 直播平台
     * @param uid 主播 UID
     * @param startTime 开播时刻（毫秒）
     */
    public record Archived(String platform, long uid, long startTime) {
    }
}
