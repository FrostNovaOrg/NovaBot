package org.frostnova.nova.core.plugin.console;

import java.util.List;

/**
 * 插件的控制台操作申报：自己的哪条接口在操作记录里记成什么操作
 * <p>
 * 每条申报按「方法 + 路由」认出一次请求，操作记录里记下动作名、说明与结果（成功，或被拒及原因）。
 * 四个参数的写法只记这些；申报上加 {@link Operation#withTarget()} 的，还像核心自己的操作那样记下这次操作的对象，
 * 取法只有核心这一套，插件不能另写：
 * <ul>
 *   <li>路径变量、查询参数与 JSON 请求体里的 {@code platform} 与 {@code uid}、{@code streamerPlatform} 与
 *       {@code streamerUid}：主播；{@code pushPlatform}（没有时用 {@code platform}）、{@code type}、{@code num}：推送通道；</li>
 *   <li>请求体里 {@code targets} 列出的通道、{@code user} 里的主播与通道、{@code command} 与 {@code commands} 的命令名、
 *       {@code className} 的处理器类名；</li>
 *   <li>这条接口的权限申报说主播在订阅名单请求体里（{@link Subject#SUBSCRIPTION}）时，请求体按订阅名单读：
 *       {@code platform} 与 {@code num} 是群，{@code type} 是名单种类，{@code userUid} 是订阅者。</li>
 * </ul>
 * 只记这些短标识，请求体的其余内容与回包一概不记。
 * <p>
 * 插件只能申报自己的接口。程序启动时按「方法 + 路由」核对：路由与控制器的映射写法要一样（路径变量名也一样），
 * 处理这条的控制器必须与申报类出自同一个插件；申报到核心或别的插件的接口上、与核心的操作重复、
 * 几处申报同一条或同一处写了两遍，程序都起不来。找不到对应接口的申报只告警。
 */
public interface ConfigUiOperationProvider {
    List<Operation> operations();

    /**
     * 一条申报
     * @param method        HTTP 方法，大写，例如 {@code POST}
     * @param route         {@code /config/api/} 之后的路径，可包含 MVC 路径变量，例如 {@code x/{platform}/{uid}/send}
     * @param name          动作名，例如 {@code OUTBOX_VOID}
     * @param description   写进操作记录的一句说明
     * @param recordsTarget 为真时还记下操作对象（取法见接口说明）；四个参数的写法为假，只记动作与结果
     */
    record Operation(String method, String route, String name, String description, boolean recordsTarget) {
        /** 只记动作与结果的一条 */
        public Operation(String method, String route, String name, String description) {
            this(method, route, name, description, false);
        }

        /**
         * 同一条，再记下操作对象
         * @return 记对象的一条
         */
        public Operation withTarget() {
            return new Operation(method, route, name, description, true);
        }
    }
}
