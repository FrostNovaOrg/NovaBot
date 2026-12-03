package org.frostnova.nova.adapter.qqbot;

import org.frostnova.nova.core.plugin.NovaComponent;
import org.frostnova.nova.core.plugin.console.RuntimeConfigurationApplierContributor;
import org.frostnova.nova.core.plugin.proxy.Socks5ProxySettings;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * QQ 官方机器人代理设置的保存检查。五项都要重启生效，这里不写回运行中的配置。
 * <p>
 * 主机与端口单看就能判断写法，保存时拒收；主机清空等于没填，可以保存。
 * 用户名与口令是否成对、启用时主机是否为空，要看整组设置，留到启动时由 {@link QqBotNetwork} 判断。
 */
@NovaComponent
public class QqBotRuntimeAppliers implements RuntimeConfigurationApplierContributor {
    private static final String HOST = QqBotProxyProperties.PREFIX + ".host";
    private static final String PORT = QqBotProxyProperties.PREFIX + ".port";

    @Override
    public Map<String, Consumer<String>> appliers() {
        return Map.of();
    }

    @Override
    public Map<String, Function<String, String>> valueValidators() {
        Map<String, Function<String, String>> validators = new LinkedHashMap<>();
        validators.put(HOST, value -> {
            if (value == null || value.isEmpty()) return null;
            try {
                new Socks5ProxySettings(value, 1080, null, null);
                return null;
            } catch (IllegalArgumentException invalid) {
                return HOST + "：请填写域名、容器服务名或 IP，中文域名请写成 punycode，不要加协议、端口或路径";
            }
        });
        validators.put(PORT, value -> {
            if (value == null) return null;
            try {
                int number = Integer.parseInt(value);
                if (number >= 1 && number <= 65535) return null;
            } catch (NumberFormatException ignored) {
                // 与超出范围的整数共用下面的填写提示。
            }
            return PORT + "：请填写 1 到 65535 之间的整数端口";
        });
        return validators;
    }
}
