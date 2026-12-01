package org.frostnova.nova.core.listener;

import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.event.live.common.LiveOnEvent;
import org.frostnova.nova.core.plugin.data.LiveDataService;
import org.frostnova.nova.core.service.live.LiveSessionRecovery;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * NovaBot 开播事件监听器
 */
@Slf4j
@Component
public class NovaDefaultLiveOnEventListener {
    private final NovaCoreProperties properties;

    private final LiveDataService liveDataService;

    private final LiveSessionRecovery sessionRecovery;

    @Autowired
    public NovaDefaultLiveOnEventListener(NovaCoreProperties properties, LiveDataService liveDataService,
                                             LiveSessionRecovery sessionRecovery) {
        this.properties = properties;
        this.liveDataService = liveDataService;
        this.sessionRecovery = sessionRecovery;
    }

    /**
     * 断线重连检测。
     * <p>
     * 读上一场下播时间出错时按新开播继续，不打断广播：本监听排在所有开播监听最前，
     * 同步广播里它一抛，后面的开播记事、开播数据写入与推送全都收不到这场开播
     * @param event 事件
     */
    @Order(Ordered.HIGHEST_PRECEDENCE)
    @EventListener
    public void onLiveOnEventCheckReconnect(LiveOnEvent event) {
        Optional<Long> optionalLastLiveEndTime;
        try {
            optionalLastLiveEndTime = liveDataService.getLiveEndTime(event.getPlatform(), event.getSource().getUid());
        } catch (RuntimeException e) {
            // 读不出上一场就当没有上一场（与 Optional.empty() 同一条路），不标断线重连，广播照常往下走。
            // 那句日志带异常类名（简名），不带异常原文也不带栈：原文可能带着连接串
            log.warn("[{}] [断线重连检测] 读上一场下播时间出错，按新开播处理（UID: {}，异常类名: {}）",
                    event.getPlatform(), event.getSource().getUid(), e.getClass().getSimpleName());
            return;
        }
        if (optionalLastLiveEndTime.isPresent()) {
            long lastLiveEndTime = optionalLastLiveEndTime.get();
            long currentLiveStartTime = event.getTimestamp();
            long diff = (currentLiveStartTime - lastLiveEndTime) / 1000;
            if (diff <= properties.getLive().getReconnectInterval()) {
                event.setReconnect(true);
            }
        }
    }

    /**
     * 更新重置房间数据
     * @param event 事件
     */
    @Order(-10000)
    @EventListener
    public void onLiveOnEventSetLiveData(LiveOnEvent event) {
        if (event.isReconnect()) {
            log.info("[{}] [断线重连] {}(UID: {}, 房间号: {})", event.getPlatform(), event.getSource().getUname(), event.getSource().getUid(), event.getSource().getRoomIdString());
        } else {
            log.info("[{}] [开播] {}(UID: {}, 房间号: {})", event.getPlatform(), event.getSource().getUname(), event.getSource().getUid(), event.getSource().getRoomIdString());
        }

        if (!event.isReconnect()) {
            // 必须赶在 setLiveStatus 与 resetLiveData 之前：前者会抹掉「上一场还挂着」这个判据，
            // 后者会把上一场的统计清光。程序在上一场进行中崩过的话，这是它唯一的归档机会
            sessionRecovery.archiveUnclosedIfAny(event.getPlatform(), event.getSource(), event.getTimestamp());
        } else {
            // 续上的是同一场：下播时落下的明细不算封存，后半场的弹幕原文与事件流水接着收
            sessionRecovery.resumeAfterReconnect(event.getPlatform(), event.getSource());
        }

        liveDataService.setLiveStatus(event.getPlatform(), event.getSource().getUid(), true);

        if (!event.isReconnect()) {
            liveDataService.setLiveStartTime(event.getPlatform(), event.getSource().getUid(), event.getTimestamp());
            liveDataService.resetLiveData(event.getPlatform(), event.getSource().getUid());
        }
    }
}
