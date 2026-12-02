package org.frostnova.nova.adapter.qqbot;

import org.frostnova.nova.core.datasource.AbstractDataSource;
import org.frostnova.nova.core.enums.PushTargetType;
import org.frostnova.nova.core.plugin.health.HealthProbe;
import org.frostnova.nova.core.plugin.health.HealthStatus;
import org.frostnova.nova.core.plugin.NovaComponent;

import java.util.LinkedHashSet;
import java.util.Optional;

@NovaComponent
public class QqBotHealthProbe implements HealthProbe {
    private final QqBotTokenService tokens;
    private final QqBotGateway gateway;
    private final QqBotDirectory directory;
    private final Optional<AbstractDataSource> dataSource;
    private final QqBotNetwork network;

    QqBotHealthProbe(QqBotTokenService tokens, QqBotGateway gateway, QqBotDirectory directory,
                     Optional<AbstractDataSource> dataSource, QqBotNetwork network) {
        this.tokens = tokens;
        this.gateway = gateway;
        this.directory = directory;
        this.dataSource = dataSource;
        this.network = network;
    }

    @Override
    public String name() {
        return QqBotPluginAutoConfiguration.DISPLAY_NAME;
    }

    @Override
    public Scope scope() {
        return Scope.BOT;
    }

    @Override
    public String card() {
        return QqBotConsolePageProvider.ID;
    }

    @Override
    public int order() {
        return 21;
    }

    @Override
    public boolean active() {
        var settings = tokens.settings();
        return settings.configured() || settings.unreadable();
    }

    @Override
    public HealthStatus check() {
        return check(false);
    }

    @Override
    public HealthStatus checkForConsole() {
        return check(true);
    }

    private HealthStatus check(boolean forConsole) {
        HealthStatus connection = withProxy(gateway.health());
        directory.recheckProactiveAfterJoin();
        if (connection.level() == HealthStatus.Level.DOWN || dataSource.isEmpty()) return connection;
        var groups = new LinkedHashSet<Long>();
        for (var user : dataSource.get().getAllUsers()) {
            if (Boolean.FALSE.equals(user.getEnabled())) continue;
            for (var target : user.getTargets()) {
                if (QqBotPluginAutoConfiguration.PLATFORM.equals(target.getPlatform())
                        && target.getType() == PushTargetType.GROUP && target.getNum() != null
                        && !Boolean.FALSE.equals(target.getEnabled())) {
                    groups.add(target.getNum());
                }
            }
        }
        if (groups.isEmpty()) return connection;
        var disabled = directory.disabledPushGroups(groups, forConsole);
        if (disabled.isEmpty()) return connection;
        String summary = "这些群的群主还没打开主动发言，推送发不进去：" + String.join("、", disabled);
        String advice = QqBotSender.SWITCH_PATH;
        if (connection.level() == HealthStatus.Level.DEGRADED) {
            summary = connection.summary() + "；" + summary;
            advice = connection.advice() + "；" + advice;
        }
        return new HealthStatus(HealthStatus.Level.DEGRADED, summary, advice, connection.reason());
    }

    QqBotGateway.ConnectionState connectionState() {
        var state = gateway.connectionState();
        return new QqBotGateway.ConnectionState(withProxy(state.health()), state.robotName());
    }

    /** 代理设置有问题时只说设置；连接没好且最近一次失败在代理环节时，说明是哪一环。只读缓存，不发请求。 */
    private HealthStatus withProxy(HealthStatus connection) {
        HealthStatus configuration = network.configurationProblem();
        if (configuration != null) return configuration;
        HealthStatus proxy = network.proxyProblem();
        if (proxy == null || connection.level() == HealthStatus.Level.OK) return connection;
        if (connection.level() == HealthStatus.Level.DOWN) {
            // 连不上开放平台时换成代理那一环的说明；账号类问题照原样。
            return "unreachable".equals(connection.reason()) ? proxy : connection;
        }
        return new HealthStatus(connection.level(), connection.summary() + "，" + proxy.summary(),
                proxy.advice(), proxy.reason());
    }
}
