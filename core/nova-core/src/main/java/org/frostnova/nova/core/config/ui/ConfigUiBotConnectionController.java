package org.frostnova.nova.core.config.ui;

import com.alibaba.fastjson2.JSONObject;
import lombok.extern.slf4j.Slf4j;
import org.frostnova.nova.core.plugin.account.BotConnectionTester;
import org.frostnova.nova.core.plugin.console.BotConnectionContributor;
import org.frostnova.nova.core.plugin.console.ConsolePaths;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Optional;

/** 读取、测试与保存机器人连接。 */
@Slf4j
@RestController
@RequestMapping(ConsolePaths.BASE_PATH)
@ConditionalOnProperty(name = "novabot.core.config-ui.enabled", havingValue = "true", matchIfMissing = true)
public class ConfigUiBotConnectionController {
    /**
     * 机器人连接信息在配置文件里所处的列表，由适配器申报。
     * <p>
     * 元素内部有哪几个键不写在这里——那由适配器答（见 {@link BotConnectionTester.Applied}）。
     * 没有适配器申报时为空，保存连接那一步按「无连接列表」走。
     */
    private final ObjectProvider<BotConnectionContributor> botConnections;

    private final ObjectProvider<BotConnectionTester> connectionTesters;
    private final ConfigurationFileService fileService;

    public ConfigUiBotConnectionController(ObjectProvider<BotConnectionTester> connectionTesters,
                                           ObjectProvider<BotConnectionContributor> botConnections,
                                           ConfigurationFileService fileService) {
        this.connectionTesters = connectionTesters;
        this.botConnections = botConnections;
        this.fileService = fileService;
    }

    /**
     * 查询当前已配置的机器人连接信息
     * <p>
     * 用于界面回填，免得每次改一个字段都要把整套地址端口重敲一遍。
     * 响应中<strong>不含 token</strong>，详见 {@link BotConnectionTester.Connection}。
     * @return 连接信息
     */
    @GetMapping("/api/setup/bot")
    public JSONObject currentBot() {
        JSONObject result = new JSONObject();

        Optional<BotConnectionTester.Connection> current = connectionTesters.orderedStream()
                .findFirst()
                .flatMap(BotConnectionTester::current);

        result.put("configured", current.isPresent());
        current.ifPresent(connection -> {
            result.put("address", connection.address());
            result.put("httpPort", connection.httpPort());
            result.put("websocketPort", connection.websocketPort());
        });

        return result;
    }

    /**
     * 测试机器人连接
     * @param body 请求体，含 address、httpPort、httpToken
     * @return 测试结果
     */
    @PostMapping("/api/setup/test-bot")
    public JSONObject testBot(@RequestBody JSONObject body) {
        JSONObject result = new JSONObject();

        Optional<BotConnectionTester> tester = connectionTesters.orderedStream().findFirst();
        if (tester.isEmpty()) {
            result.put("success", false);
            result.put("message", "未找到可用的机器人适配器，请确认对应插件已加载");
            return result;
        }

        BotConnectionTester.Result outcome = tester.get().test(
                body.getString("address"),
                body.getIntValue("httpPort"),
                body.getString("httpToken"));

        result.put("success", outcome.ok());
        result.put("message", outcome.detail());
        result.put("advice", outcome.advice());
        return result;
    }

    /**
     * 保存机器人连接信息
     * <p>
     * 这些字段位于 senders 列表的元素内部，常规配置页按设计不展示列表元素，
     * 但它们恰恰是唯一一批「不配置就跑不起来」的配置项，因此单独提供写入入口。
     *
     * <h2>先接上，再落盘</h2>
     * 顺序是有意的：<b>要写进文件里的那一条，正是适配器接上之后的现状</b>。
     * 反着来（先写那一条再去接）的话，核心得自己猜这条元素长什么样——而元素里有哪几个键、
     * 平台叫什么名字、推送接口挂在哪个路径，都是适配器一侧的事。
     * （「文件不在就先建一份」是另一回事，它得排在最前面，理由见下面那一段。）
     * <p>
     * 因此写文件失败时，连接<b>已经是接上的</b>。这时如实说「已经接上、但没存下来，
     * 重启后会恢复原状」，而不是笼统报一句保存失败——后者会让人以为什么都没发生，
     * 于是照着一个其实已经通了的连接反复重试。
     * @param body 请求体，含连接信息
     * @return 保存结果
     */
    @PostMapping("/api/setup/bot")
    public JSONObject saveBot(@RequestBody JSONObject body) {
        JSONObject result = new JSONObject();

        Optional<BotConnectionTester> tester = connectionTesters.orderedStream().findFirst();
        if (tester.isEmpty()) {
            result.put("success", false);
            result.put("message", "未找到可用的机器人适配器，请确认对应插件已加载");
            return result;
        }

        String address = trimmed(body.getString("address"));
        String httpToken = trimmed(body.getString("httpToken"));
        String websocketToken = trimmed(body.getString("websocketToken"));

        int httpPort;
        int websocketPort;
        try {
            httpPort = port(body.getString("httpPort"));
            websocketPort = port(body.getString("websocketPort"));
        } catch (NumberFormatException e) {
            result.put("success", false);
            result.put("message", "端口必须为数字：" + e.getMessage());
            return result;
        }

        if (address.isEmpty() && httpToken.isEmpty() && websocketToken.isEmpty()
                && httpPort == 0 && websocketPort == 0) {
            result.put("success", false);
            result.put("message", "没有需要保存的内容");
            return result;
        }

        try {
            // 文件不在时先建出来，且必须赶在适配器去动运行中的配置之前。
            // 这一份是按配置面现算渲染出来的；适配器接下来要往配置面里添一条连接。
            // 顺序反过来的话，渲染的就是一份已经含着刚添那条连接的配置面——
            // 对象列表现在按字段写得出，但那条连接里可能带着本次运行才生成的推送 Token，
            // 写进文件等于替人把「每次启动换一把」改成了「固定一把」。
            fileService.createIfAbsent();
        } catch (IOException e) {
            log.error("建立配置文件失败", e);
            result.put("success", false);
            result.put("message", "保存失败: " + fileService.describeSaveFailure(e));
            return result;
        }

        BotConnectionTester.Applied applied =
                tester.get().apply(address, httpPort, websocketPort, httpToken, websocketToken);
        result.put("live", applied.live());

        String listKey = connectionListKey();
        if (listKey.isEmpty()) {
            result.put("success", false);
            result.put("message", applied.live()
                    ? "连接已建立，但没有适配器声明连接列表的位置，无法写入配置文件"
                    : "没有适配器声明连接列表的位置");
            return result;
        }

        try {
            fileService.writeListItemFields(listKey, 0, applied.configuration());
            log.info("{} 存了机器人连接", ConfigUiAccess.actor());
            result.put("success", true);
            result.put("message", applied.disabled() ? "已保存，" + applied.detail() : applied.live()
                    ? "已保存，此连接已建立：" + applied.detail()
                    : "已保存，重启后生效：" + applied.detail());
        } catch (IOException e) {
            log.error("保存机器人连接信息失败", e);
            result.put("success", applied.live());
            result.put("message", applied.live()
                    ? "连接已建立，但未能写入配置文件，重启后将恢复原状: " + fileService.describeSaveFailure(e)
                    : "保存失败: " + fileService.describeSaveFailure(e));
        }

        return result;
    }

    /**
     * 把端口读成一个数
     * @param value 请求体里的端口，可为 null 或空白
     * @return 端口号，没填时为 0（语义是「这一项不改」）
     */
    private int port(String value) {
        String text = trimmed(value);
        return text.isEmpty() ? 0 : Integer.parseInt(text);
    }

    private String trimmed(String value) {
        return value == null ? "" : value.trim();
    }

    /**
     * 适配器申报的连接列表路径。没有申报时为空。
     */
    private String connectionListKey() {
        return botConnections.orderedStream()
                .map(BotConnectionContributor::connectionListKey)
                .filter(key -> key != null && !key.isBlank())
                .findFirst()
                .orElse("");
    }
}
