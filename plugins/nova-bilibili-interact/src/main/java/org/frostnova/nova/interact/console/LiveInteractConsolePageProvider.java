package org.frostnova.nova.interact.console;

import org.frostnova.nova.core.plugin.console.ConfigUiOperationProvider;
import org.frostnova.nova.core.plugin.console.ConsolePageProvider;
import org.frostnova.nova.core.plugin.console.ConsolePageSlot;
import org.frostnova.nova.core.plugin.NovaComponent;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import java.util.List;

/**
 * 「直播间互动」页：管理一位主播的试发、自动弹幕设置和发送记录
 * <p>
 * 只给管理员看的主播详情子页，清单地址为 {@code #/live-interact}。
 */
@NovaComponent
@ConditionalOnProperty(name = "novabot.core.config-ui.enabled", havingValue = "true", matchIfMissing = true)
public class LiveInteractConsolePageProvider implements ConsolePageProvider, ConfigUiOperationProvider {
    /**
     * 页标识，也是地址里的那一段
     */
    public static final String ID = "live-interact";

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String displayName() {
        return "直播间互动";
    }

    @Override
    public String script() {
        return "live-interact.js";
    }

    @Override
    public int order() {
        return 50;
    }

    @Override
    public ConsolePageSlot slot() {
        return ConsolePageSlot.TOP;
    }

    @Override
    public String parent() {
        return "streamers";
    }

    /**
     * 一个对话气泡
     */
    @Override
    public String icon() {
        return "<path d=\"M2.5 3.5h11v7h-6l-3 2.5v-2.5h-2z\"/>"
                + "<line x1=\"5\" y1=\"6\" x2=\"11\" y2=\"6\"/><line x1=\"5\" y1=\"8.2\" x2=\"9\" y2=\"8.2\"/>";
    }

    @Override
    public List<Operation> operations() {
        return List.of(new Operation("POST", "interact/danmaku/test", "DANMAKU_TEST_SEND", "试发一条弹幕"),
                new Operation("POST", "interact/danmaku/settings", "DANMAKU_SETTINGS", "保存主播自动弹幕设置"));
    }
}
