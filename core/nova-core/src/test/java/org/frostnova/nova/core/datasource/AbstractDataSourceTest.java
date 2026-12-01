package org.frostnova.nova.core.datasource;

import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.enums.PushTargetType;
import org.frostnova.nova.core.event.NovaExternalBaseEvent;
import org.frostnova.nova.core.event.datasource.change.NovaDataSourceAddEvent;
import org.frostnova.nova.core.event.datasource.change.NovaDataSourceRemoveEvent;
import org.frostnova.nova.core.event.datasource.change.NovaDataSourceUpdateEvent;
import org.frostnova.nova.core.exception.DataSourceException;
import org.frostnova.nova.core.plugin.datasource.DataSourceService;
import org.frostnova.nova.core.plugin.datasource.DataSourceServiceConfig;
import org.frostnova.nova.core.plugin.push.NovaEventHandler;
import org.frostnova.nova.core.model.PushMessage;
import org.frostnova.nova.core.model.PushTarget;
import org.frostnova.nova.core.model.PushUser;
import org.frostnova.nova.core.handler.NovaEventHandlerPushMessageInitializer;
import org.frostnova.nova.core.service.push.PushTemplateDefaults;
import org.frostnova.nova.core.service.push.NovaEventHandlerService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 数据源抽象类测试
 * <p>
 * 这里是全部推送配置的唯一入口：谁被监听、推到哪个群、推什么模板，都由它维护。
 * 它出错的表现几乎总是「某个主播悄悄不推了」，运行期不报任何错，
 * 因此每条增删改的分支都要有用例钉住。
 */
@DisplayName("数据源抽象类")
class AbstractDataSourceTest {
    private static final String PLATFORM = "bilibili";

    private static final String HANDLER = "com.example.TestHandler";

    private ApplicationEventPublisher publisher;

    private NovaEventHandlerService handlerService;

    private TestDataSource dataSource;

    @BeforeEach
    void setUp() {
        publisher = mock(ApplicationEventPublisher.class);
        handlerService = mock(NovaEventHandlerService.class);

        NovaEventHandler handler = mock(NovaEventHandler.class);
        doReturn(NovaExternalBaseEvent.class).when(handler).getEventType();
        // 每次返回新实例：initPushMessageParams 会往返回值里写入自定义参数，
        // 返回共享实例会让不同推送消息的参数互相串味
        when(handler.getDefaultParams()).thenAnswer(invocation -> {
            JSONObject params = new JSONObject();
            params.put("at_all", false);
            params.put("message", "默认模板");
            return params;
        });
        when(handlerService.getHandler(HANDLER)).thenReturn(Optional.of(handler));
        when(handlerService.getHandler(argThat(name -> !HANDLER.equals(name)))).thenReturn(Optional.empty());

        DataSourceServiceRegistry registry = new DataSourceServiceRegistry(List.of(new BilibiliDataSourceService()));
        dataSource = new TestDataSource(publisher, registry, new NovaEventHandlerPushMessageInitializer(
                handlerService, new PushTemplateDefaults(new NovaCoreProperties())));
    }

    @Test
    @DisplayName("添加后应能按平台与 UID 查到, 并发布新增事件")
    void shouldAddAndIndexUser() {
        dataSource.add(user(1L, true));

        assertTrue(dataSource.getUser(PLATFORM, 1L).isPresent());
        assertEquals(1, dataSource.getUsers(PLATFORM).size());
        assertEquals(1, dataSource.getAllUsers().size());
        assertEquals("主播1", dataSource.getUser(PLATFORM, 1L).orElseThrow().getUname(), "应由平台数据源服务补全昵称");

        verify(publisher).publishEvent(any(NovaDataSourceAddEvent.class));
    }

    @Test
    @DisplayName("未启用的推送用户不应被加载")
    void shouldSkipDisabledUser() {
        dataSource.add(new ArrayList<>(List.of(user(1L, false), user(2L, true))));

        assertTrue(dataSource.getUser(PLATFORM, 1L).isEmpty());
        assertTrue(dataSource.getUser(PLATFORM, 2L).isPresent());
    }

    @Test
    @DisplayName("未启用的推送目标与推送消息应被剔除")
    void shouldStripDisabledTargetsAndMessages() {
        PushUser user = user(1L, true);
        user.getTargets().add(target(2222L, false, message(HANDLER, true)));
        user.getTargets().get(0).getMessages().add(message(HANDLER, false));

        dataSource.add(user);

        PushUser loaded = dataSource.getUser(PLATFORM, 1L).orElseThrow();
        assertEquals(1, loaded.getTargets().size(), "未启用的推送目标应被剔除");
        assertEquals(1, loaded.getTargets().get(0).getMessages().size(), "未启用的推送消息应被剔除");
    }

    @Test
    @DisplayName("只改已关闭推送的参数也会更新保存的配置")
    void shouldRefreshDisabledMessageParamsWithoutAddingItToDelivery() {
        PushUser initial = user(1L, true);
        initial.getTargets().get(0).getMessages().add(message(HANDLER, false));
        dataSource.add(initial);

        PushUser updated = user(1L, true);
        PushMessage disabled = message(HANDLER, false);
        disabled.setParams("{\"cover\":false}");
        updated.getTargets().get(0).getMessages().add(disabled);
        dataSource.update(updated);

        PushTarget loaded = dataSource.getUser(PLATFORM, 1L).orElseThrow().getTargets().get(0);
        assertEquals(1, loaded.getMessages().size());
        assertTrue(loaded.getMessages().get(0).getEnabled());
        assertEquals(List.of(disabled), loaded.getDisabledMessages());
        assertFalse(JSONObject.from(loaded).containsKey("disabledMessages"));
    }

    @Test
    @DisplayName("同一平台同一 UID 重复添加应被拒绝")
    void shouldRejectDuplicateUser() {
        dataSource.add(user(1L, true));

        DataSourceException exception = assertThrows(DataSourceException.class, () -> dataSource.add(user(1L, true)));
        assertTrue(exception.getMessage().contains("已存在"), "实际为: " + exception.getMessage());
    }

    @Test
    @DisplayName("同一批次内出现重复用户应被拒绝")
    void shouldRejectDuplicateWithinBatch() {
        List<PushUser> users = new ArrayList<>(Arrays.asList(user(1L, true), user(1L, true)));

        assertThrows(DataSourceException.class, () -> dataSource.add(users));
    }

    @Test
    @DisplayName("缺少对应平台的数据源服务时只跳过该平台, 不影响其他平台")
    void shouldSkipOnlyUnsupportedPlatform() {
        PushUser unsupported = user(9L, true);
        unsupported.setPlatform("douyu");

        dataSource.add(new ArrayList<>(List.of(user(1L, true), unsupported)));

        assertTrue(dataSource.getUser(PLATFORM, 1L).isPresent(), "已支持的平台不应受牵连");
        assertTrue(dataSource.getUser("douyu", 9L).isEmpty());
        assertEquals(1, dataSource.getAllUsers().size());
    }

    @Test
    @DisplayName("移除后应查不到, 并发布移除事件")
    void shouldRemoveUser() {
        dataSource.add(user(1L, true));
        clearInvocations(publisher);

        dataSource.remove(dataSource.getUser(PLATFORM, 1L).orElseThrow());

        assertTrue(dataSource.getUser(PLATFORM, 1L).isEmpty());
        assertTrue(dataSource.getUsers(PLATFORM).isEmpty());
        assertTrue(dataSource.getAllUsers().isEmpty());
        verify(publisher).publishEvent(any(NovaDataSourceRemoveEvent.class));
    }

    @Test
    @DisplayName("移除数据源中不存在的用户应被拒绝")
    void shouldRejectRemovingUnknownUser() {
        assertThrows(DataSourceException.class, () -> dataSource.remove(user(1L, true)));
    }

    @Test
    @DisplayName("更新时新用户走新增, 被禁用的用户走移除")
    void shouldRouteUpdateToAddAndRemove() {
        dataSource.add(user(1L, true));
        clearInvocations(publisher);

        dataSource.update(new ArrayList<>(List.of(user(1L, false), user(2L, true))));

        assertTrue(dataSource.getUser(PLATFORM, 1L).isEmpty(), "已禁用的用户应被移除");
        assertTrue(dataSource.getUser(PLATFORM, 2L).isPresent(), "新出现的用户应被新增");
        verify(publisher).publishEvent(any(NovaDataSourceAddEvent.class));
        verify(publisher).publishEvent(any(NovaDataSourceRemoveEvent.class));
    }

    @Test
    @DisplayName("更新后 getAllUsers 应返回新配置")
    void shouldRefreshUserListAfterUpdate() {
        dataSource.add(user(1L, true));

        PushUser updated = user(1L, true);
        updated.getTargets().add(target(3333L, true, message(HANDLER, true)));
        dataSource.update(updated);

        // getUser 走索引、getAllUsers 走列表，两者若不同步，
        // 配置界面「当前已加载的推送用户」会一直显示改动前的内容，
        // 使用者据此判断「配置没生效」，而实际推送用的已经是新配置
        assertEquals(2, dataSource.getUser(PLATFORM, 1L).orElseThrow().getTargets().size());
        assertEquals(1, dataSource.getAllUsers().size(), "更新不应造成重复条目");
        assertEquals(2, dataSource.getAllUsers().get(0).getTargets().size(), "getAllUsers 与 getUser 必须给出同一份配置");
    }

    @Test
    @DisplayName("更新内容与原先完全相同时不应发布更新事件")
    void shouldNotPublishWhenNothingChanged() {
        dataSource.add(user(1L, true));
        clearInvocations(publisher);

        dataSource.update(user(1L, true));

        verify(publisher, never()).publishEvent(any(NovaDataSourceUpdateEvent.class));
    }

    @Test
    @DisplayName("更新时应发布携带新旧配置的更新事件")
    void shouldPublishUpdateEventWithBothVersions() {
        dataSource.add(user(1L, true));
        clearInvocations(publisher);

        PushUser updated = user(1L, true);
        updated.getTargets().add(target(3333L, true, message(HANDLER, true)));
        dataSource.update(updated);

        ArgumentCaptor<NovaDataSourceUpdateEvent> captor = ArgumentCaptor.forClass(NovaDataSourceUpdateEvent.class);
        verify(publisher).publishEvent(captor.capture());
        assertEquals(1, captor.getValue().getOldUser().getTargets().size());
        assertEquals(2, captor.getValue().getUser().getTargets().size());
    }

    @Test
    @DisplayName("事件处理器不存在时该条推送消息应被剔除")
    void shouldDropMessageWithUnknownHandler() {
        PushUser user = user(1L, true);
        user.getTargets().get(0).getMessages().add(message("com.example.NotExists", true));

        dataSource.add(user);

        PushUser loaded = dataSource.getUser(PLATFORM, 1L).orElseThrow();
        assertEquals(1, loaded.getTargets().get(0).getMessages().size(), "认不出处理器的推送消息留着也发不出去");
        assertEquals(HANDLER, loaded.getTargets().get(0).getMessages().get(0).getHandler());
    }

    @Test
    @DisplayName("自定义 params 应覆盖处理器的默认参数")
    void shouldMergeCustomParamsOverDefaults() {
        PushUser user = user(1L, true);
        user.getTargets().get(0).getMessages().get(0).setParams("{\"at_all\":true}");

        dataSource.add(user);

        JSONObject params = dataSource.getUser(PLATFORM, 1L).orElseThrow()
                .getTargets().get(0).getMessages().get(0).getParamsJsonObject();
        assertEquals(true, params.getBoolean("at_all"), "自定义项应覆盖默认值");
        assertEquals("默认模板", params.getString("message"), "未覆盖的默认项应保留");
    }

    @Test
    @DisplayName("一次添加超过上限的主播时只收下靠前的 10 位, 其余点名拒收")
    void shouldRejectStreamersBeyondLimit() {
        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(AbstractDataSource.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logger.addAppender(appender);

        try {
            List<PushUser> many = new ArrayList<>();
            for (long uid = 1; uid <= 11; uid++) {
                many.add(user(uid, true));
            }

            dataSource.add(many);

            // 上限写死 10 而不是引用常量：这里要钉住的正是「上限是 10」这条产品结论，
            // 引用常量的话跟着常量一起改，等于什么都没钉住
            assertEquals(10, dataSource.getAllUsers().size(), "同时监控的主播数不得超过上限");
            assertTrue(dataSource.getUser(PLATFORM, 10L).isPresent(), "上限之内的应按传入顺序悉数收下");
            assertTrue(dataSource.getUser(PLATFORM, 11L).isEmpty(), "超出上限的第 11 位应被拒收");

            String warn = appender.list.stream()
                    .filter(event -> event.getLevel() == ch.qos.logback.classic.Level.WARN)
                    .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                    .filter(message -> message.contains("上限"))
                    .findFirst()
                    .orElse(null);

            // 悄悄少监控一位主播是最难查的一种故障：界面上看不出，推送只是「没有」而已
            assertNotNull(warn, "被拒收的主播必须在日志里记录，实际日志: " + appender.list);
            assertTrue(warn.contains("10"), "日志要说清上限是多少: " + warn);
            assertTrue(warn.contains("11"), "日志要点名是谁被拒收: " + warn);
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    @DisplayName("已达上限后再添加应被拒收, 且不得抛出异常")
    void shouldRejectWhenAlreadyAtLimit() {
        List<PushUser> ten = new ArrayList<>();
        for (long uid = 1; uid <= 10; uid++) {
            ten.add(user(uid, true));
        }
        dataSource.add(ten);

        // 启动时加载的推送配置若超员就抛异常，整个进程都起不来，
        // 而使用者看到的只是「机器人没上线」——这比少监控一位主播难查得多
        assertDoesNotThrow(() -> dataSource.add(user(99L, true)), "超员只能拒收，不能把进程打死");

        assertEquals(10, dataSource.getAllUsers().size(), "拒收之后总数仍应停在上限上");
        assertTrue(dataSource.getUser(PLATFORM, 99L).isEmpty(), "超出上限的主播不应进入数据源");
    }

    @Test
    @DisplayName("已达上限时一次更新里停用一位、加上一位, 新的那位应被加载")
    void shouldSwapStreamerWhenAtLimit() {
        // 使用者故障：监控满了的用户在配置里停用一位、加上新的一位，保存后新主播没被加载，
        // 旧的也撤了，只剩少一位在监控，日志里还写「超出上限」，重启以后才正常
        List<PushUser> ten = new ArrayList<>();
        for (long uid = 1; uid <= 10; uid++) {
            ten.add(user(uid, true));
        }
        dataSource.add(ten);

        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(AbstractDataSource.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logger.addAppender(appender);

        try {
            dataSource.update(new ArrayList<>(List.of(user(3L, false), user(11L, true))));

            assertEquals(10, dataSource.getAllUsers().size(), "换人之后应正好满额");
            assertTrue(dataSource.getUser(PLATFORM, 11L).isPresent(), "新加的那位应被加载");
            assertTrue(dataSource.getUser(PLATFORM, 3L).isEmpty(), "停用的那位应被撤掉");

            List<String> overLimit = appender.list.stream()
                    .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                    .filter(message -> message.contains("超出上限"))
                    .toList();
            assertTrue(overLimit.isEmpty(), "换人不该记「超出上限」: " + overLimit);
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    @DisplayName("未达上限时一次更新里停用一位、加上两位, 照旧增删")
    void shouldAddAndRemoveInOneUpdateBelowLimit() {
        dataSource.add(new ArrayList<>(List.of(user(1L, true), user(2L, true), user(3L, true))));

        dataSource.update(new ArrayList<>(List.of(user(2L, false), user(4L, true), user(5L, true))));

        assertEquals(4, dataSource.getAllUsers().size());
        assertTrue(dataSource.getUser(PLATFORM, 2L).isEmpty(), "停用的那位应被撤掉");
        assertTrue(dataSource.getUser(PLATFORM, 4L).isPresent(), "新加的应被加载");
        assertTrue(dataSource.getUser(PLATFORM, 5L).isPresent(), "新加的应被加载");
        assertEquals(6, dataSource.remainingCapacity());
    }

    @Test
    @DisplayName("剩余名额应随已监控的主播数递减到零")
    void shouldReportRemainingCapacity() {
        assertEquals(10, dataSource.remainingCapacity(), "空数据源应有满额的名额");

        dataSource.add(user(1L, true));
        assertEquals(9, dataSource.remainingCapacity(), "收下一位后名额应少一个");

        List<PushUser> rest = new ArrayList<>();
        for (long uid = 2; uid <= 10; uid++) {
            rest.add(user(uid, true));
        }
        dataSource.add(rest);
        assertEquals(0, dataSource.remainingCapacity(), "达到上限后不应再有名额");
    }

    /**
     * 构造一个带一个推送目标、一条推送消息的推送用户
     * @param uid UID
     * @param enabled 是否启用
     * @return 推送用户
     */
    private PushUser user(long uid, boolean enabled) {
        PushUser user = new PushUser();
        user.setUid(uid);
        user.setPlatform(PLATFORM);
        user.setEnabled(enabled);
        user.setTargets(new ArrayList<>(List.of(target(1111L, true, message(HANDLER, true)))));
        return user;
    }

    /**
     * 构造推送目标
     * @param num 群号
     * @param enabled 是否启用
     * @param messages 推送消息
     * @return 推送目标
     */
    private PushTarget target(long num, boolean enabled, PushMessage... messages) {
        PushTarget target = new PushTarget();
        target.setPlatform("qq-onebot");
        target.setType(PushTargetType.GROUP);
        target.setNum(num);
        target.setEnabled(enabled);
        target.setMessages(new ArrayList<>(List.of(messages)));
        return target;
    }

    /**
     * 构造推送消息
     * @param handler 事件处理器全类名
     * @param enabled 是否启用
     * @return 推送消息
     */
    private PushMessage message(String handler, boolean enabled) {
        PushMessage message = new PushMessage();
        message.setHandler(handler);
        message.setEnabled(enabled);
        return message;
    }

    /**
     * 供测试实例化的数据源实现，load 由各具体数据源负责，此处不参与
     */
    private static class TestDataSource extends AbstractDataSource {
        TestDataSource(ApplicationEventPublisher publisher, DataSourceServiceRegistry registry, PushMessageInitializer messageInitializer) {
            super(publisher, registry, messageInitializer);
        }

        @Override
        public void load() {
            // 由具体数据源实现，本测试只覆盖基类的增删改
        }
    }

    /**
     * 模拟平台插件提供的数据源服务，负责补全昵称等信息
     */
    @DataSourceServiceConfig(name = PLATFORM)
    private static class BilibiliDataSourceService implements DataSourceService {
        @Override
        public void completePushUser(PushUser user) {
            user.setUname("主播" + user.getUid());
            user.setRoomId(user.getUid() * 10);
        }
    }
}
