package org.frostnova.nova.core.config;

import lombok.Getter;
import lombok.Setter;

import java.util.ArrayList;
import java.util.List;

/**
 * 一条事件命令规则
 */
@Getter
@Setter
public class ExecRuleProperties {
    /**
     * 是否启用该条规则
     */
    private boolean enabled = true;

    /**
     * 事件类名，简名或全限定名皆可
     * <p>
     * 沿继承链匹配，因此填 {@code LiveOnEvent} 可同时命中各平台的具体开播事件。
     */
    private String event;

    /**
     * 命令与参数
     * <p>
     * <b>第一项是可执行文件，其余各项是独立参数——不是一整行命令。</b>
     * 程序与脚本路径填写固定值。事件参数的写法见使用说明附录 B。
     * <p>
     * 支持的占位符：{@code {event}} {@code {platform}} {@code {uid}}
     * {@code {uname}} {@code {room_id}} {@code {timestamp}} {@code {json}}。
     */
    private List<String> command = new ArrayList<>();

    /**
     * 为子进程设置 NOVABOT_EVENT_JSON 环境变量，内容与 {json} 相同。
     */
    private boolean eventEnvironment = false;
}
