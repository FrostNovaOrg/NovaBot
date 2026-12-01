package org.frostnova.nova.core.service.push;

import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.plugin.push.AtAllPermissionResolver;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * @全体成员 的每日配额
 * <p>
 * QQ 对 @全体成员 有每日上限，用超之后**平台会静默忽略**——消息照发，
 * 但那一下 @ 不会生效，而配置的人往往过很久才发现「怎么没人被 @ 到」。
 * 因此在自己这一侧先记账：超额时主动把 @全体成员 摘掉，
 * 而不是把额度花在一次注定无效的调用上。
 * <p>
 * <b>配额有两个维度，缺一不可</b>（2026-08-05 用 OneBot 的
 * {@code get_group_at_all_remain} 实测得出）：
 * <ul>
 *     <li><b>按账号</b>：每天 10 次，<b>所有群共享同一份额度</b></li>
 *     <li><b>按群</b>：每天 20 次，各群独立</li>
 * </ul>
 * 起初只按群计数、上限 10，那是错的：推 3 个群时会放行 30 次，
 * 而平台在第 10 次就截断了——守卫等于没守住。**真正卡住的是账号维度。**
 * <p>
 * 计数只在内存里：重启后重新计数会让当天的额度略微算多，但这是**保守方向**的误差——
 * 把它持久化则要为一个次日即失效的计数引入落盘与清理逻辑，不划算。
 * 没发出去的那一次退回同一笔记账；过了零点，或重启后这笔账已经不在，就不退进新的一天。
 */
@Slf4j
@Service
public class AtAllQuotaService {
    /**
     * 时区固定为东八区，与 QQ 的自然日一致；跟随服务器时区会让海外机器在错误的时刻重置
     */
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final NovaCoreProperties properties;

    /**
     * 计数表：账号维度（target 为 null）与会话维度（target 为群号）各记各的
     * <p>
     * 键是 {@link QuotaKey} 而不是「platform 拼上 num」的字符串：平台名里带冒号时
     * （如 {@code a:1}），它的账号行与平台 {@code a} 在群 {@code 1} 的会话行会拼出
     * 同一个键，两个维度混进一条账——配额恰恰要分维度才成立。
     */
    private final Map<QuotaKey, DailyCount> counts = new ConcurrentHashMap<>();

    private final Iterable<AtAllPermissionResolver> resolvers;

    public AtAllQuotaService(NovaCoreProperties properties) {
        this(properties, null);
    }

    @Autowired
    public AtAllQuotaService(NovaCoreProperties properties, ObjectProvider<AtAllPermissionResolver> resolvers) {
        this.properties = properties;
        this.resolvers = resolvers == null ? List.of() : resolvers;
    }

    /** 配置和平台都有限额时取较小值。全局不限额时仍遵守平台上限。 */
    public int sessionDailyLimit(String platform) {
        return effectiveSessionLimit(platformSessionLimit(platform));
    }

    private Integer platformSessionLimit(String platform) {
        for (AtAllPermissionResolver resolver : resolvers) {
            if (resolver.supports(platform)) return resolver.sessionDailyLimit(platform);
        }
        return null;
    }

    private int effectiveSessionLimit(Integer platformLimit) {
        int configured = properties.getPush().getAtAllSessionDailyLimit();
        if (platformLimit == null || platformLimit <= 0) return configured;
        return configured > 0 ? Math.min(configured, platformLimit) : platformLimit;
    }

    /**
     * 消耗一次配额
     * <p>
     * 两个维度都有余额才放行。<b>先查后记</b>：任一维度已满就不再增加另一维度的计数，
     * 否则被拒的那些次数会把另一维度的额度一起吃掉。
     * @param platform 推送平台
     * @param num 会话号
     * @return 是否还有额度
     */
    public synchronized boolean tryConsume(@NonNull String platform, @NonNull Long num) {
        return consume(platform, num) != null;
    }

    /**
     * 扣一次，并带回记到的那一天
     * <p>
     * 两个维度都有余额才扣。<b>先查后记</b>：任一维度已满就不再增加另一维度的计数。
     * 调用方要记住返回的这一天——没发出去时按这一天退，不能按退的时刻再算一遍。
     * @param platform 推送平台
     * @param num 会话号
     * @return 记到的那一天；额度不够时返回 null，账本不动
     */
    public synchronized LocalDate consume(@NonNull String platform, @NonNull Long num) {
        int botLimit = properties.getPush().getAtAllDailyLimit();
        Integer platformLimit = platformSessionLimit(platform);
        int sessionLimit = effectiveSessionLimit(platformLimit);
        LocalDate today = LocalDate.now(ZONE);

        QuotaKey botKey = new QuotaKey(platform, null);
        QuotaKey sessionKey = new QuotaKey(platform, num);

        if (botLimit > 0 && used(botKey, today) >= botLimit) {
            log.warn("推送平台 {} 今日的 @全体成员 已用满 {} 次（该额度由全部会话共享），本条将退化为普通消息。" +
                    "如需调整请改 novabot.core.push.at-all-daily-limit", platform, botLimit);
            return null;
        }
        if (sessionLimit > 0 && used(sessionKey, today) >= sessionLimit) {
            String hint = platformLimit != null && platformLimit == sessionLimit ? "该上限由推送平台规定。"
                    : "如需调整请改 novabot.core.push.at-all-session-daily-limit";
            log.warn("会话 {} 今日的 @全体成员 已用满 {} 次，本条将退化为普通消息。{}", num, sessionLimit, hint);
            return null;
        }

        increment(botKey, today);
        increment(sessionKey, today);
        return today;
    }

    /**
     * 把没发出去的那一次退回扣减当天的账
     * <p>
     * 只动 {@code chargedOn} 那一天、且这笔账还在的计数。过了零点后账已换成新的一天，
     * 或者重启后内存里的计数没了，这里什么都不做——不能把旧的一次退进新的一天。
     * @param platform 推送平台
     * @param num 会话号
     * @param chargedOn 扣减发生的那一天
     */
    public synchronized void release(@NonNull String platform, @NonNull Long num, @NonNull LocalDate chargedOn) {
        if (!chargedOn.equals(LocalDate.now(ZONE))) {
            return;
        }
        releaseOne(new QuotaKey(platform, null), chargedOn);
        releaseOne(new QuotaKey(platform, num), chargedOn);
    }

    /**
     * 某个会话今日已用的次数，供排障查看
     */
    public int used(@NonNull String platform, @NonNull Long num) {
        return used(new QuotaKey(platform, num), LocalDate.now(ZONE));
    }

    /**
     * 某个推送平台今日已用的次数，即账号维度的用量
     */
    public int usedByBot(@NonNull String platform) {
        return used(new QuotaKey(platform, null), LocalDate.now(ZONE));
    }

    /**
     * 这份计数属于哪一天
     * <p>
     * 由本服务给出而不是让调用方自己算：自然日按东八区切（见 {@link #ZONE}），
     * 两处各写一遍时区的话，海外机器上界面显示的日期会与真正在计数的那一天差一天，
     * 而那一天正是「数字怎么自己回去了」最难查的时候。
     * @return 计数所属的日期
     */
    public LocalDate today() {
        return LocalDate.now(ZONE);
    }

    private int used(QuotaKey key, LocalDate today) {
        DailyCount current = counts.get(key);
        return current == null || !current.date().equals(today) ? 0 : current.used();
    }

    private void increment(QuotaKey key, LocalDate today) {
        counts.compute(key, (ignored, current) ->
                current == null || !current.date().equals(today)
                        ? new DailyCount(today, 1)
                        : new DailyCount(today, current.used() + 1));
    }

    private void releaseOne(QuotaKey key, LocalDate chargedOn) {
        counts.computeIfPresent(key, (ignored, current) -> {
            if (!current.date().equals(chargedOn) || current.used() <= 0) {
                return current;
            }
            int left = current.used() - 1;
            return left == 0 ? null : new DailyCount(chargedOn, left);
        });
    }

    /**
     * 计数键：账号维度的 target 为 null，会话维度的为群号
     */
    private record QuotaKey(String platform, Long target) {
    }

    /**
     * 某一天的计数
     */
    private record DailyCount(LocalDate date, int used) {
    }
}
