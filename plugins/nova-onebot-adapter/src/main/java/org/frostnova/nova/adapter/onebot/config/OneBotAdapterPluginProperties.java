package org.frostnova.nova.adapter.onebot.config;

import org.frostnova.nova.adapter.onebot.model.OneBotSender;
import org.frostnova.nova.core.plugin.config.ConfigEffect;
import org.frostnova.nova.core.plugin.config.ConfigFileOnly;
import org.frostnova.nova.core.plugin.config.ConfigChoices;
import org.frostnova.nova.core.plugin.config.ConfigLabel;
import org.frostnova.nova.core.plugin.config.ConfigSummary;
import org.frostnova.nova.core.plugin.config.ConfigLevel;
import org.frostnova.nova.core.plugin.NovaComponent;
import org.frostnova.nova.core.util.IpMatcher;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.List;

/**
 * OneBot 适配器插件 配置类
 */
@Getter
@Setter
@Configuration
@NovaComponent
@ConfigurationProperties(prefix = "novabot.adapter.onebot")
public class OneBotAdapterPluginProperties {
    public static final String DEFAULT_PLATFORM = "qq-onebot";

    public static String robotLabel(String platform, boolean multiple) {
        return multiple ? NapCat.DISPLAY_NAME + "（" + platform + "）" : NapCat.DISPLAY_NAME;
    }

    public boolean channelDisabled() {
        return !napcat.isEnabled();
    }

    public boolean ownsPlatform(String platform) {
        return DEFAULT_PLATFORM.equals(platform) || platform != null && senders.stream()
                .anyMatch(sender -> platform.equals(sender.getName()));
    }

    public boolean routesQqAlerts() {
        return alert.getNum() != null && ownsPlatform(alert.getPlatform());
    }

    /**
     * OneBot 推送接口的统一路径前缀。
     */
    @Getter
    @ConfigEffect(ConfigEffect.Effect.RESTART)
    @ConfigLabel("OneBot 接口路径前缀")
    @ConfigSummary(value = "", details = false)
    @ConfigFileOnly
    private String baseUrl = "/onebot";

    /**
     * OneBot 推送平台列表。在「连接」页或设置引导里保存后立刻断开旧连接、连上新的，不必重启。
     */
    // 连接不在设置页上逐条改，在「连接」页和初始设置里保存。
    @Getter
    @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
    @ConfigLabel("OneBot 推送平台")
    @ConfigFileOnly
    private List<OneBotSender> senders = new ArrayList<>();

    @Getter
    private WebsocketThread websocketThread = new WebsocketThread();

    @Getter
    private Detect detect = new Detect();

    @Getter
    private Security security = new Security();

    @Getter
    private Alert alert = new Alert();

    @Getter
    private NapCat napcat = new NapCat();

    /**
     * 推送接口安全相关
     */
    @Getter
    @Setter
    public static class Security {
        /**
         * 是否启用推送接口安全校验，仅在完全可信的隔离网络中才建议关闭。
         */
        @ConfigEffect(ConfigEffect.Effect.RESTART)
        @ConfigLabel("推送接口 · 安全校验")
        @ConfigSummary("关闭后推送接口不再校验来源 IP、令牌与请求频率。")
        private boolean enabled = true;

        /**
         * 允许调用推送接口的来源 IP 白名单，支持精确 IP 与 CIDR 网段；默认仅放行本机回环，外部程序要调用时在这里追加。
         */
        // NovaBot 核心通过回环调用自身推送接口，因此默认值可满足单机部署。
        @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
        @ConfigLabel("推送接口 · 允许的来源 IP")
        @ConfigSummary("支持 IP 与 CIDR 网段；默认仅允许本机。")
        private volatile List<String> allowIps = new ArrayList<>(List.of("127.0.0.1/32", "::1/128"));

        /**
         * 照哪份名单建的匹配器：名单没变时沿用，不每个请求都重新解析一遍
         */
        @Getter(AccessLevel.NONE)
        @Setter(AccessLevel.NONE)
        private AllowList allowList;

        private record AllowList(List<String> source, IpMatcher matcher) {
        }

        /**
         * 是否信任反向代理设置的 X-Forwarded-For／X-Real-IP 头；只有确实部署在反代之后才可开，否则来源 IP 可被伪造。
         */
        @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
        @ConfigLabel("推送接口 · 信任反向代理")
        @ConfigSummary("仅在可信反向代理之后启用，否则来源 IP 可被伪造。")
        private volatile boolean trustProxy = false;

        /**
         * 是否输出鉴权失败的审计日志。
         */
        @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
        @ConfigLabel("推送接口 · 鉴权失败审计日志")
        @ConfigSummary(value = "", details = false)
        private volatile boolean auditLog = true;

        /**
         * 推送接口令牌过弱（太短，或含常见词）时是否直接终止启动；只查这一项。默认只告警不拦，对外网可达的部署建议开。
         */
        // 默认不拦是为了既有部署升级后仍能启动。
        @ConfigEffect(ConfigEffect.Effect.RESTART)
        @ConfigLabel("推送接口 · 令牌过弱时拒绝启动")
        @ConfigSummary("仅检查推送接口令牌，令牌过弱时程序拒绝启动。")
        private boolean failOnWeakConfig = false;

        @Getter
        private RateLimit rateLimit = new RateLimit();

        /**
         * 一个请求从头到尾照用的那一组：来源 IP 名单、信任反向代理、审计日志、频率限制开关
         * <p>
         * 保存时这几项在同一把锁（本对象）下一起写回，这里在同一把锁下一起取，
         * 一个请求拿到的不会是半新半旧的一组：不会按旧名单过了来源检查、又按新的代理设置认来源。
         * 保存返回之后进来的请求拿到的全是新值。
         * @return 此刻的一组取值
         */
        public synchronized RequestPolicy requestPolicy() {
            return new RequestPolicy(allowMatcher(), trustProxy, auditLog, rateLimit.isEnabled());
        }

        /**
         * 此刻名单的匹配器，名单变了（保存写回、或绑定换了一份）才重建。调用方持有本对象的锁
         */
        private IpMatcher allowMatcher() {
            List<String> current = allowIps == null ? List.of() : allowIps;
            AllowList last = allowList;
            if (last == null || !last.source().equals(current)) {
                List<String> source = new ArrayList<>(current);
                last = new AllowList(source, new IpMatcher(source));
                allowList = last;
            }
            return last.matcher();
        }

        /**
         * 推送接口一个请求照用的安全取值
         * @param allowed 来源 IP 名单的匹配器
         * @param trustProxy 是否信任反向代理设置的来源头
         * @param auditLog 是否记鉴权失败审计日志
         * @param rateLimited 是否做频率限制
         */
        public record RequestPolicy(IpMatcher allowed, boolean trustProxy, boolean auditLog, boolean rateLimited) {
        }

        /**
         * 频率限制相关
         */
        @Getter
        @Setter
        public static class RateLimit {
            /**
             * 是否启用推送接口频率限制。
             */
            @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
            @ConfigLabel("推送接口 · 频率限制")
            @ConfigSummary(value = "", details = false)
            private volatile boolean enabled = true;

            /**
             * 单个来源每分钟允许的请求数，单位：次／分。
             */
            @ConfigEffect(ConfigEffect.Effect.RESTART)
            @ConfigLabel("推送接口 · 每分钟请求数")
            @ConfigSummary(value = "", details = false)
            private int permitsPerMinute = 600;

            /**
             * 可容忍的瞬时突发请求数，单位：次。
             */
            @ConfigEffect(ConfigEffect.Effect.RESTART)
            @ConfigLabel("推送接口 · 突发请求数")
            @ConfigSummary(value = "", details = false)
            private int burst = 100;
        }
    }

    /**
     * 线程相关
     */
    @Getter
    @Setter
    public static class WebsocketThread {
        /**
         * 线程池核心线程数，单位：线程。
         */
        @ConfigEffect(ConfigEffect.Effect.RESTART)
        @ConfigLabel("OneBot 线程池 · 核心线程数")
        @ConfigSummary(value = "", details = false)
        @ConfigFileOnly
        private int corePoolSize = 2;

        /**
         * 线程池最大线程数，单位：线程。
         */
        @ConfigEffect(ConfigEffect.Effect.RESTART)
        @ConfigLabel("OneBot 线程池 · 最大线程数")
        @ConfigSummary(value = "", details = false)
        @ConfigFileOnly
        private int maxPoolSize = 16;

        /**
         * 线程池任务队列容量，单位：条。
         */
        @ConfigEffect(ConfigEffect.Effect.RESTART)
        @ConfigLabel("OneBot 线程池 · 队列容量")
        @ConfigSummary(value = "", details = false)
        @ConfigFileOnly
        private int queueCapacity = 128;

        /**
         * 非核心线程存活时间，单位：秒。
         */
        @ConfigEffect(ConfigEffect.Effect.RESTART)
        @ConfigLabel("OneBot 线程池 · 空闲存活")
        @ConfigSummary(value = "", details = false)
        @ConfigFileOnly
        private int keepAliveSeconds = 300;
    }

    /**
     * 检测相关
     */
    @Getter
    @Setter
    public static class Detect {
        /**
         * 是否启用 HTTP 服务可用性检测。关掉后 OneBot 实现中途挂掉不会被察觉，表现为消息发不出去且无人告知。
         */
        // 运行状态页只能显示启动时那一次检查的结果。检测本身只是一次轻量接口调用，默认开启。
        @ConfigEffect(ConfigEffect.Effect.RESTART)
        @ConfigLabel("OneBot 探测 · HTTP 可用性")
        @ConfigSummary("关闭后无法及时发现 HTTP 服务失效。")
        private boolean enableHttpDetect = true;

        /**
         * 隔多少秒做一次 HTTP 服务可用性检测，单位：秒。
         */
        @ConfigEffect(ConfigEffect.Effect.RESTART)
        @ConfigLabel("OneBot 探测 · HTTP 周期")
        @ConfigSummary(value = "", details = false)
        private int httpDetectInterval = 300;

        /**
         * OneBot 接口调用超过多少毫秒判定为「慢」，单位：毫秒。只判通不通会漏掉一类故障：接口不报错但每次要几秒，带图的推送会超时被丢。设 0 或负数关闭这项判定。
         */
        // 默认 2000 毫秒是照实测定的：健康时（2026-08-08/09）中位 0.00 秒、p99 2.4 秒；
        // 退化时（2026-08-10，cgroup 内存节流）中位 2.83 秒、p90 10.4 秒。判据取最近
        // 若干次的中位数而非最近一次，健康时的偶发毛刺因此不会翻黄。图片是几百 KB 的
        // 内联 base64，转发一慢就没有工作线程去读它，最终卡满超时被丢弃。
        @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
        @ConfigLabel("OneBot 探测 · 慢调用阈值")
        @ConfigSummary("0 或负数表示不判定慢调用。")
        private volatile int slowThresholdMillis = 2000;

        // 告警收敛间隔原本在此按通道各配一份，现已统一由 novabot.core.alert.convergence-interval
        // 管理：同一个故障不该因为出口不同而各有一套抑制规则

        /**
         * 是否启用长连接存活检测。长连接可能看着还在、其实收不到数据，要靠多久没收到心跳来发现。
         */
        @ConfigEffect(ConfigEffect.Effect.RESTART)
        @ConfigLabel("OneBot 探测 · 长连接存活")
        @ConfigSummary("")
        private boolean enableWebsocketDetect = true;

        /**
         * 长连接静默多少秒判定为失效，单位：秒。判据是心跳、与群里有没有人说话无关，配得比心跳间隔短也不会误报：实际不短于三个心跳周期；对方关了心跳时本项不生效。
         */
        // 按「多久没人发言」判断的话，半夜必然误报。实际超时不会小于三个心跳周期。
        @ConfigEffect(ConfigEffect.Effect.RESTART)
        @ConfigLabel("OneBot 探测 · 长连接静默超时")
        @ConfigSummary("实际不短于三个心跳周期；对端未开启心跳时不生效。")
        private int websocketSilenceTimeout = 120;

    }

    /**
     * 机器人告警目标
     */
    @Getter
    @Setter
    public static class Alert {
        /**
         * 接收告警的推送平台名，留空则不通过机器人告警。改完立即生效，不必重启。
         */
        // 收件人这几项之所以能即时生效：告警通道每次发送前都重新读它们。
        // 需要告警的时候往往正是配错了的时候，要等重启才生效的话，改对了也得先没有告警地跑到下次启动
        @ConfigLevel(ConfigLevel.Level.COMMON)
        @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
        @ConfigLabel("机器人告警 · 推送平台")
        @ConfigSummary(value = "留空即停用机器人告警。", details = false)
        private volatile String platform = "";

        /**
         * 告警发到哪：填 1 发到群，填 0 发给好友，与推送页的「群／好友」同一套数字。改完立即生效。
         */
        // 取值与 PushTargetType 的 code 对应：GROUP 是 1，FRIEND 是 0。
        // 与平台名、号码同进退：三项合起来才是一个收件地址，只让其中一项立刻生效，
        // 群改私聊之后那条告警会发到上一个地址去
        @ConfigLevel(ConfigLevel.Level.COMMON)
        @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
        @ConfigLabel("机器人告警 · 目标类型")
        @ConfigSummary("1 = 群，0 = 好友。")
        @ConfigChoices(value = {"1", "0"}, labels = {"群", "好友"})
        private int type = 0;

        /**
         * 接收告警的群号或用户号；改完立即生效，不必重启。
         */
        @ConfigLevel(ConfigLevel.Level.COMMON)
        @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
        @ConfigLabel("机器人告警 · 目标号码")
        @ConfigSummary(value = "", details = false)
        private Long num;
    }

    /**
     * NapCat WebUI 并入本控制台所需的凭据
     * <p>
     * 只有把 NapCat 的 WebUI 反代到本控制台路径下、且不想让使用者再单独登录一次它时，
     * 才需要填这一节。填了之后，NovaBot 会在使用者点进去时替他换一把 NapCat 的凭据——
     * <b>使用者只在 NovaBot 这一侧配置与操作</b>。
     *
     * <h2>为什么不省掉 NapCat 自己那道门</h2>
     * 省不掉：它是另一个进程的鉴权，我们只能替使用者过，不能替它取消。
     * 外层那道门（反代的 {@code auth_request} → 本控制台会话）才是真正把关的，
     * 它要求的仍是完整的口令 + 二次验证，只需要过一次。
     */
    @Getter
    @Setter
    public static class NapCat {
        public static final String ENABLED_KEY = "novabot.adapter.onebot.napcat.enabled";
        public static final String PROGRAM_NAME = "NapCat";
        public static final String DISPLAY_NAME = PROGRAM_NAME + " 机器人";
        public static final String DISABLED_REASON = DISPLAY_NAME + "已停用";
        private static final String DEFAULT_ADDRESS = "http://127.0.0.1:6099";

        /** 是否通过 NapCat 收发消息。关闭后保留连接配置，重新启用时立即连接。 */
        @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
        @ConfigLabel(DISPLAY_NAME)
        @ConfigSummary("关闭后停止收发、体检和发往此通道的 QQ 告警。")
        private volatile boolean enabled = true;

        /**
         * NapCat WebUI 的令牌，填明文即可，启动时自动换成哈希写回、明文不留盘。哈希与令牌权限等同，别当成了加密就放松保管。
         */
        // 换算出来的哈希在权限上与 token 完全等价——NapCat 的登录接口收的就是它，
        // 拿到哈希的人照样登得进去。这一步的收益不是「更安全」，而是「不在这台机器上
        // 多造一份 token 的副本」：原文在 NapCat 自己的配置里本来就有，NovaBot 不需要
        // 第二份。
        @ConfigEffect(ConfigEffect.Effect.RESTART)
        @ConfigLabel("NapCat · WebUI 令牌")
        @ConfigSummary("令牌哈希与明文具有相同权限，请妥善保管。")
        private String token = "";

        /**
         * 上一项换算出的哈希，程序自动写回，不必手填；NapCat 的登录接口收的就是这个形态。
         */
        // 形态是 SHA-256(token + ".napcat") 的十六进制串——这不是我们选的，是 NapCat
        // 的登录接口就收这个。
        @ConfigEffect(ConfigEffect.Effect.RESTART)
        @ConfigLabel("NapCat · 令牌哈希")
        @ConfigSummary("由 WebUI 令牌自动生成，无需手动填写。")
        @ConfigFileOnly
        private String tokenHash = "";

        /**
         * NapCat WebUI 的二次验证密钥（Base32），它开了 2FA 才需要填；只能明文保存，配置文件权限要收紧到仅属主可读。
         */
        // 代登录时要用它现算验证码，而算码需要密钥本身——这一点没有折中办法。
        @ConfigEffect(ConfigEffect.Effect.RESTART)
        @ConfigLabel("NapCat · 二次验证密钥")
        @ConfigSummary("仅在 NapCat 启用二次验证时填写；密钥以明文保存。")
        private String totpSecret = "";

        /**
         * NapCat WebUI 的地址，默认本机回环；代登录要拿凭据去换凭据，别改成离开本机的地址。
         */
        // 这条请求一旦离开本机，凭据就上了网线。
        @ConfigEffect(ConfigEffect.Effect.RESTART)
        @ConfigLabel("NapCat · WebUI 地址")
        @ConfigSummary("用于代为登录，建议保持本机地址。例：" + DEFAULT_ADDRESS + "。")
        private String address = DEFAULT_ADDRESS;
    }
}
