package org.frostnova.nova.core.datasource;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.mockito.Mockito;
import java.util.Optional;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.enums.PushTargetType;
import org.frostnova.nova.core.exception.DataSourceException;
import org.frostnova.nova.core.model.PushMessage;
import org.frostnova.nova.core.model.PushTarget;
import org.frostnova.nova.core.model.PushUser;
import org.frostnova.nova.core.handler.NovaEventHandlerPushMessageInitializer;
import org.frostnova.nova.core.plugin.datasource.DataSourceService;
import org.frostnova.nova.core.service.push.PushTemplateDefaults;
import org.frostnova.nova.core.service.push.NovaEventHandlerService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationEventPublisher;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.LongStream;
import static org.frostnova.nova.core.datasource.MonitorLimit.MAX_STREAMERS;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * JSON 数据源测试
 * <p>
 * 删除 MySQL 数据源后这是唯一的数据源实现，全部推送配置都经由此处进入内存。
 * 解析出错的表现通常不是报错而是「少了一个主播」或「少了一条推送」，
 * 因此对缺字段、缺省值与取值映射都要有用例。
 */
@DisplayName("JSON 数据源")
class JsonDataSourceTest {
    private JsonDataSource dataSource;

    @BeforeEach
    void setUp() {
        dataSource = newDataSource(new NovaCoreProperties());
    }

    // 抓的问题：只保存甲的三个名单后，运行中的甲仍用旧值，乙也被改动。
    @Test
    void savedStreamerListsReplaceRunningUserWithoutRestart(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("datasource.json");
        JsonDataSource running = newReloadableDataSource(file);
        Files.writeString(file, "[{\"uid\":1,\"platform\":\"bilibili\"},{\"uid\":2,\"platform\":\"bilibili\"}]");
        try {
            running.load();
            PushUser other = running.getUser("bilibili", 2L).orElseThrow();
            for (String field : List.of("dynamicBlockWords", "wordCloudBlockWords", "wordCloudExcludeUids")) {
                PushUser previous = running.getUser("bilibili", 1L).orElseThrow();
                var users = JSON.parseArray(Files.readString(file));
                users.getJSONObject(0).put(field, List.of("123"));
                Files.writeString(file, users.toJSONString());
                running.reload();
                PushUser updated = running.getUser("bilibili", 1L).orElseThrow();
                assertNotSame(previous, updated, field);
                assertEquals(List.of("123"), JSON.parseObject(
                        JSON.toJSONString(updated)).getList(field, String.class));
                assertSame(other, running.getUser("bilibili", 2L).orElseThrow());
            }
        } finally { running.shutdown(); }
    }

    @Test
    void reloadReplacesOneStreamerAtCapacity(@TempDir Path dir) throws IOException {
        List<Long> loaded = reloadStreamers(dir, fullStreamerRoster(), users -> {
            users.remove(0);
            users.add(streamer(MAX_STREAMERS + 1, true));
        });

        assertEquals(streamerUids(2, MAX_STREAMERS + 1), loaded, "换一位后的监控主播");
    }

    @Test
    void reloadReplacesTwoStreamersAtCapacity(@TempDir Path dir) throws IOException {
        List<Long> loaded = reloadStreamers(dir, fullStreamerRoster(), users -> {
            users.subList(0, 2).clear();
            users.add(streamer(MAX_STREAMERS + 1, true));
            users.add(streamer(MAX_STREAMERS + 2, true));
        });

        assertEquals(streamerUids(3, MAX_STREAMERS + 2), loaded, "换两位后的监控主播");
    }

    @Test
    void reloadSwapsEnabledStreamersAtCapacity(@TempDir Path dir) throws IOException {
        JSONArray roster = fullStreamerRoster();
        roster.add(streamer(MAX_STREAMERS + 1, false));
        List<Long> loaded = reloadStreamers(dir, roster, users -> {
            users.getJSONObject(0).put("enabled", false);
            users.getJSONObject(MAX_STREAMERS).put("enabled", true);
        });

        assertEquals(streamerUids(2, MAX_STREAMERS + 1), loaded, "切换启用状态后的监控主播");
    }

    @Test
    void reloadPreservesOverLimitBehaviorAtCapacity(@TempDir Path dir) throws IOException {
        List<Long> loaded = reloadStreamers(dir, fullStreamerRoster(), users -> {
            users.remove(0);
            users.add(streamer(MAX_STREAMERS + 1, true));
            users.add(streamer(MAX_STREAMERS + 2, true));
        });

        assertEquals(streamerUids(2, MAX_STREAMERS), loaded, "超限重载后的监控主播");
    }

    // 抓的问题：主播自己的名单未读入，或者未参与配置变更判断。
    @Test
    void streamerListsLoadAndTriggerReplacement() {
        String original = "[{\"uid\":1,\"platform\":\"bilibili\"}]";
        for (String field : List.of("dynamicBlockWords", "wordCloudBlockWords", "wordCloudExcludeUids")) {
            String changed = "[{\"uid\":1,\"platform\":\"bilibili\",\"" + field + "\":[\"123\"]}]";
            PushUser user = dataSource.parse(changed).get(0);
            assertEquals(List.of("123"), JSON.parseObject(
                    JSON.toJSONString(user)).getList(field, String.class), field);
            assertFalse(dataSource.parse(original).get(0).same(user), field);
        }
    }

    // 抓的问题：手改一份名单写坏后，整位主播加载失败或其他名单丢失。
    @Test
    void malformedStreamerListsFallBackIndependently() {
        for (String field : List.of("dynamicBlockWords", "wordCloudBlockWords", "wordCloudExcludeUids")) {
            PushUser user = dataSource.parse("[{\"uid\":1,\"platform\":\"bilibili\",\"" + field + "\":{\"bad\":true}}]").get(0);
            assertEquals(List.of(), JSON.parseObject(
                    JSON.toJSONString(user)).getList(field, String.class), field);
        }
    }

    @Test
    @DisplayName("手改 quietHours 成字符串不能使升级后数据源载入失败")
    void malformedChannelSettingDoesNotBlockLoad() {
        var users = assertDoesNotThrow(() -> dataSource.parse("""
                [{"uid":1,"platform":"bilibili","targets":[{"platform":"qq","type":1,"num":100,
                  "quietHours":"invalid","revenueVisible":true,"disabledCommands":["直播报告"]}]}]
                """));
        var target = users.get(0).getTargets().get(0);
        assertNull(target.getQuietHours());
        assertTrue(target.getRevenueVisible());
        assertEquals(List.of("直播报告"), target.getDisabledCommands());
    }

    @Test
    @DisplayName("主播通道设置载入后仍有效，设置变化会触发用户配置重载")
    void loadsChannelSettingsAndDetectsChanges() {
        String json = """
                [{"uid":1,"platform":"bilibili","targets":[{"platform":"qq-onebot","type":1,"num":100,
                  "revenueVisible":true,"quietHours":{"mode":"custom","start":"23:00","end":"07:00"},
                  "disabledCommands":["直播报告"]}]}]
                """;
        PushTarget channel = dataSource.parse(json).get(0).getTargets().get(0);
        assertTrue(channel.getRevenueVisible());
        assertEquals("custom", channel.getQuietHours().getMode());
        assertEquals("23:00", channel.getQuietHours().getStart());
        assertEquals("07:00", channel.getQuietHours().getEnd());
        assertEquals(List.of("直播报告"), channel.getDisabledCommands());
        for (String changed : List.of(json.replace("revenueVisible\":true", "revenueVisible\":false"),
                json.replace("23:00", "22:00"), json.replace("直播报告", "开播@我"))) {
            assertFalse(dataSource.parse(json).get(0).same(dataSource.parse(changed).get(0)));
        }
    }

    @Test
    @DisplayName("应解析出完整的推送用户、目标与消息")
    void shouldParseFullConfiguration() {
        List<PushUser> users = dataSource.parse("""
                [
                  {
                    "uid": 19466979697833,
                    "platform": "bilibili",
                    "targets": [
                      {
                        "platform": "qq-onebot",
                        "type": 1,
                        "num": 987654321,
                        "messages": [
                          { "handler": "com.example.LiveOnHandler" }
                        ]
                      }
                    ]
                  }
                ]
                """);

        assertEquals(1, users.size());
        PushUser user = users.get(0);
        assertEquals(19466979697833L, user.getUid());
        assertEquals("bilibili", user.getPlatform());

        PushTarget target = user.getTargets().get(0);
        assertEquals("qq-onebot", target.getPlatform());
        assertEquals(987654321L, target.getNum());
        assertEquals("com.example.LiveOnHandler", target.getMessages().get(0).getHandler());
    }

    @Test
    @DisplayName("未写 enabled 时三个层级都应默认启用")
    void shouldDefaultToEnabled() {
        PushUser user = parseSingle();

        assertTrue(user.getEnabled(), "推送用户默认启用");
        assertTrue(user.getTargets().get(0).getEnabled(), "推送目标默认启用");
        assertTrue(user.getTargets().get(0).getMessages().get(0).getEnabled(), "推送消息默认启用");
    }

    @Test
    @DisplayName("type 为 1 应解析为群聊, 0 应解析为私聊")
    void shouldMapTargetType() {
        assertEquals(PushTargetType.GROUP, parseWithType(1).getType());
        assertEquals(PushTargetType.FRIEND, parseWithType(0).getType());
    }

    @Test
    @DisplayName("type 取值非法时应解析为未知类型")
    void shouldMapUnknownTargetType() {
        // 手写 JSON 绕开了界面校验，此时非法取值会一路带到发送阶段才被丢弃，
        // 表现为「配置看着没问题却一条也发不出去」
        assertEquals(PushTargetType.UNKNOWN, parseWithType(2).getType());
    }

    @Test
    @DisplayName("缺少 uid 或 platform 应拒绝解析并指明缺哪个字段")
    void shouldRejectMissingUserFields() {
        DataSourceException missingUid = assertThrows(DataSourceException.class,
                () -> dataSource.parse("[{\"platform\": \"bilibili\"}]"));
        assertTrue(missingUid.getMessage().contains("uid"), "实际为: " + missingUid.getMessage());

        DataSourceException missingPlatform = assertThrows(DataSourceException.class,
                () -> dataSource.parse("[{\"uid\": 1}]"));
        assertTrue(missingPlatform.getMessage().contains("platform"), "实际为: " + missingPlatform.getMessage());
    }

    @Test
    @DisplayName("推送目标缺少必填字段应拒绝解析")
    void shouldRejectMissingTargetFields() {
        assertThrows(DataSourceException.class, () -> dataSource.parse("""
                [{"uid": 1, "platform": "bilibili", "targets": [{"platform": "qq-onebot", "type": 1}]}]
                """));
    }

    @Test
    @DisplayName("推送消息缺少 handler 应拒绝解析")
    void shouldRejectMissingHandler() {
        DataSourceException exception = assertThrows(DataSourceException.class, () -> dataSource.parse("""
                [{"uid": 1, "platform": "bilibili", "targets": [
                  {"platform": "qq-onebot", "type": 1, "num": 1, "messages": [{"params": {}}]}
                ]}]
                """));
        assertTrue(exception.getMessage().contains("handler"), "实际为: " + exception.getMessage());
    }

    @Test
    @DisplayName("params 应原样保留为字符串, 供后续与处理器默认参数合并")
    void shouldKeepParamsAsString() {
        PushUser user = dataSource.parse("""
                [{"uid": 1, "platform": "bilibili", "targets": [
                  {"platform": "qq-onebot", "type": 1, "num": 1, "messages": [
                    {"handler": "com.example.Handler", "params": {"at_all": true}}
                  ]}
                ]}]
                """).get(0);

        PushMessage message = user.getTargets().get(0).getMessages().get(0);
        assertNotNull(message.getParams());
        assertTrue(message.getParams().contains("at_all"), "实际为: " + message.getParams());
    }

    @Test
    @DisplayName("反向引用应被正确设置")
    void shouldWireBackReferences() {
        PushUser user = parseSingle();
        PushTarget target = user.getTargets().get(0);

        assertSame(user, target.getUser());
        assertSame(target, target.getMessages().get(0).getTarget());
    }

    @Test
    @DisplayName("空数组应解析为空列表而非报错")
    void shouldAcceptEmptyArray() {
        assertTrue(dataSource.parse("[]").isEmpty());
    }

    @Test
    @DisplayName("没有 targets 的推送用户也应能解析")
    void shouldAcceptUserWithoutTargets() {
        PushUser user = dataSource.parse("[{\"uid\": 1, \"platform\": \"bilibili\"}]").get(0);

        assertNotNull(user.getTargets(), "应为空列表而非 null, 否则后续遍历会空指针");
        assertTrue(user.getTargets().isEmpty());
    }

    /**
     * 文件不存在时那句提示里要带上实际用的路径
     * <p>
     * 这一条原先量的是异常消息。5.1 起「文件不存在」不再是错误——发行包不带
     * {@code datasource.json}，刚装好的实例本来就没有它（另见 {@code MissingDatasourceFileTest}）。
     * 但<b>「提示里得说清在找哪个文件」这件事没有变</b>：它只是从异常搬到了日志上。
     * 判据跟着搬，而不是跟着删——删掉的话，那句提示哪天丢了路径也没人知道。
     */
    @Test
    @DisplayName("文件不存在时应给出包含路径的提示")
    void shouldReportMissingFileWithPath(@TempDir Path directory) {
        NovaCoreProperties properties = new NovaCoreProperties();
        properties.getDatasource().setJsonPath(directory.resolve("not-exists.json").toString());
        properties.getDatasource().setJsonAutoReload(false);

        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(JsonDataSource.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logger.addAppender(appender);

        try {
            assertDoesNotThrow(() -> newDataSource(properties).load());

            List<String> warnings = appender.list.stream()
                    .filter(event -> event.getLevel() == ch.qos.logback.classic.Level.WARN)
                    .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                    .toList();

            assertEquals(1, warnings.size(), "缺文件应当正好说一句, 而不是不吭声也不是刷屏: " + warnings);
            assertTrue(warnings.get(0).contains("not-exists.json"),
                    "提示里要带上实际用的路径, 否则使用者不知道程序在找哪个文件: " + warnings.get(0));
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    @DisplayName("文件内容不是合法 JSON 时应拒绝加载")
    void shouldRejectMalformedFile(@TempDir Path directory) throws IOException {
        Path file = directory.resolve("datasource.json");
        Files.writeString(file, "{ 这不是 JSON");

        NovaCoreProperties properties = new NovaCoreProperties();
        properties.getDatasource().setJsonPath(file.toString());
        properties.getDatasource().setJsonAutoReload(false);

        assertThrows(DataSourceException.class, () -> newDataSource(properties).load());
    }

    private JsonDataSource newReloadableDataSource(Path file) {
        NovaCoreProperties core = new NovaCoreProperties();
        core.getDatasource().setJsonAutoReload(false);
        core.getDatasource().setJsonPath(file.toString());
        DataSourceServiceRegistry registry = mock(DataSourceServiceRegistry.class);
        Mockito.when(registry.getDataSourceService("bilibili")).thenReturn(
                Optional.of(mock(DataSourceService.class)));
        return new JsonDataSource(mock(ApplicationEventPublisher.class), registry,
                new NovaEventHandlerPushMessageInitializer(mock(NovaEventHandlerService.class), new PushTemplateDefaults(core)),
                core.getDatasource());
    }

    private List<Long> reloadStreamers(Path dir, JSONArray roster, Consumer<JSONArray> edit) throws IOException {
        Path file = dir.resolve("datasource.json");
        Files.writeString(file, roster.toJSONString());
        JsonDataSource running = newReloadableDataSource(file);
        try {
            running.load();
            assertEquals(streamerUids(1, MAX_STREAMERS), loadedStreamerUids(running), "重载前的监控主播");
            edit.accept(roster);
            Files.writeString(file, roster.toJSONString());
            running.reload();
            return loadedStreamerUids(running);
        } finally {
            running.shutdown();
        }
    }

    private static JSONArray fullStreamerRoster() {
        JSONArray roster = new JSONArray();
        for (long uid : streamerUids(1, MAX_STREAMERS)) {
            roster.add(streamer(uid, true));
        }
        return roster;
    }

    private static JSONObject streamer(long uid, boolean enabled) {
        return new JSONObject().fluentPut("uid", uid).fluentPut("platform", "bilibili").fluentPut("enabled", enabled);
    }

    private static List<Long> streamerUids(long first, long last) {
        return LongStream.rangeClosed(first, last).boxed().toList();
    }

    private static List<Long> loadedStreamerUids(JsonDataSource running) {
        return running.getAllUsers().stream().map(PushUser::getUid).sorted().toList();
    }

    /**
     * 构造被测数据源
     * @param properties 配置
     * @return JSON 数据源
     */
    private JsonDataSource newDataSource(NovaCoreProperties properties) {
        return new JsonDataSource(
                mock(ApplicationEventPublisher.class),
                new DataSourceServiceRegistry(List.of()),
                new NovaEventHandlerPushMessageInitializer(mock(NovaEventHandlerService.class),
                        new PushTemplateDefaults(new NovaCoreProperties())),
                properties.getDatasource()
        );
    }

    /**
     * 解析一份最简配置并返回其中唯一的推送用户
     * @return 推送用户
     */
    private PushUser parseSingle() {
        return parseWithType(1).getUser();
    }

    /**
     * 解析一份指定推送目标类型的配置
     * @param type 推送目标类型取值
     * @return 推送目标
     */
    private PushTarget parseWithType(int type) {
        return dataSource.parse("""
                [{"uid": 1, "platform": "bilibili", "targets": [
                  {"platform": "qq-onebot", "type": %d, "num": 1, "messages": [
                    {"handler": "com.example.Handler"}
                  ]}
                ]}]
                """.formatted(type)).get(0).getTargets().get(0);
    }
}
