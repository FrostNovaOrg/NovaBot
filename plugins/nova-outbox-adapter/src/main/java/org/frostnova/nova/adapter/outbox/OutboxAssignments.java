package org.frostnova.nova.adapter.outbox;

import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.config.ui.ConfigUiConfiguredUsers;
import org.frostnova.nova.core.plugin.console.ConfigUiAccount;
import org.frostnova.nova.core.config.ui.auth.ConfigUiStreamerId;
import org.frostnova.nova.core.datasource.AbstractDataSource;
import org.frostnova.nova.core.datasource.DataSourceServiceRegistry;
import org.frostnova.nova.core.enums.PushTargetType;
import org.frostnova.nova.core.model.PushTarget;
import org.frostnova.nova.core.model.PushUser;
import org.frostnova.nova.core.plugin.NovaComponent;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;

import static org.frostnova.nova.adapter.outbox.OutboxPluginAutoConfiguration.PLATFORM;

/**
 * 分给一位成员的外发会话
 * <p>
 * 外发会话本身不记归属，由管理员挂到主播的推送通道上：成员名下任意一位主播的推送通道里有这个会话，它就是这位成员的。
 * 推送配置照文件读，停用的主播与停用的通道也算。每次调用现算、不缓存：主播从成员名下移走、
 * 通道被删掉之后的下一次请求就不再算数。读不到推送配置或认不出平台时，成员一个也分不到。
 */
@NovaComponent
public class OutboxAssignments {
    private final NovaCoreProperties properties;
    private final Supplier<AbstractDataSource> dataSource;
    private final Supplier<DataSourceServiceRegistry> platforms;

    @Autowired
    OutboxAssignments(NovaCoreProperties properties, ObjectProvider<AbstractDataSource> dataSource,
                      ObjectProvider<DataSourceServiceRegistry> platforms) {
        this(properties, dataSource::getIfAvailable, platforms::getIfAvailable);
    }

    OutboxAssignments(NovaCoreProperties properties, Supplier<AbstractDataSource> dataSource,
                      Supplier<DataSourceServiceRegistry> platforms) {
        this.properties = properties;
        this.dataSource = dataSource;
        this.platforms = platforms;
    }

    /** 当前账号是成员时为真；管理员与没有账号（未开登录）时为假 */
    static boolean member(ConfigUiAccount account) {
        return account != null && account.role() == ConfigUiAccount.Role.MEMBER;
    }

    /**
     * @param member 成员账号
     * @return 挂在这位成员名下主播上的外发会话编号
     */
    Set<Long> conversations(ConfigUiAccount member) {
        var registry = platforms.get();
        List<String> known = registry == null ? List.of() : registry.platforms();
        return conversations(streamer -> ConfigUiStreamerId.owns(member, streamer.platform(), streamer.uid(), known));
    }

    /**
     * 统一接口这一侧用：哪位主播算「自己的」交给调用者判（{@code NovaApiCaller#canSee}，与上面同一段
     * {@link ConfigUiStreamerId#owns}），推送配置的读法与上面相同
     * @param owns 主播是调用者名下的时为真
     * @return 挂在这些主播上的外发会话编号
     */
    Set<Long> conversations(java.util.function.Predicate<OutboxRecord.Streamer> owns) {
        var live = dataSource.get();
        var result = new TreeSet<Long>();
        for (PushUser user : new ConfigUiConfiguredUsers(properties).users(live == null ? List.of() : live.getAllUsers())) {
            if (!owns.test(new OutboxRecord.Streamer(user.getPlatform(), user.getUid(), user.getUname()))) continue;
            for (PushTarget target : user.getTargets()) {
                if (PLATFORM.equals(target.getPlatform()) && target.getType() == PushTargetType.GROUP
                        && target.getNum() != null) {
                    result.add(target.getNum());
                }
            }
        }
        return result;
    }
}
