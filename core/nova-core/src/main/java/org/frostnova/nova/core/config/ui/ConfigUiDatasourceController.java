package org.frostnova.nova.core.config.ui;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import lombok.extern.slf4j.Slf4j;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.datasource.AbstractDataSource;
import org.frostnova.nova.core.datasource.DataSourceServiceRegistry;
import org.frostnova.nova.core.datasource.MonitorLimit;
import org.frostnova.nova.core.enums.PushTargetType;
import org.frostnova.nova.core.plugin.console.ConsolePaths;
import org.frostnova.nova.core.plugin.console.PushTargetLookup;
import org.frostnova.nova.core.plugin.data.TimelineEvent;
import org.frostnova.nova.core.plugin.data.TimelineEventType;
import org.frostnova.nova.core.sender.AtMode;
import org.frostnova.nova.core.service.push.NovaEventHandlerService;
import org.frostnova.nova.core.service.push.NovaSenderService;
import org.frostnova.nova.core.service.push.PushTemplateDefaults;
import org.frostnova.nova.core.timeline.TimelineStore;
import org.frostnova.nova.core.util.DurableFiles;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * 推送配置 datasource.json 的读写：可选的直播平台、整份读写，以及逐位主播的读取、新增、保存与删除。
 * <p>
 * 成员只看得到、改得了自己名下的主播；请求体里的主播由 {@link ConfigUiMemberBodyAdvice} 按处理方法的参数形状核对，
 * 成员保存时新加的通道由本类核对（见 {@code validateMemberTargets}）。
 */
@Slf4j
@RestController
@RequestMapping(ConsolePaths.BASE_PATH)
@ConditionalOnProperty(name = "novabot.core.config-ui.enabled", havingValue = "true", matchIfMissing = true)
public class ConfigUiDatasourceController {
    private final NovaCoreProperties properties;

    private final AbstractDataSource dataSource;

    private final ConfigurationValidator validator;

    private final NovaSenderService senderService;

    private final NovaEventHandlerService handlerService;

    private final DataSourceServiceRegistry dataSourceServiceRegistry;

    /**
     * 事件时间线。推送配置备份跳过或裁掉旧份时记在这里
     */
    private final TimelineStore timeline;

    /**
     * 这台机器改过的默认模板。主播清单据此判断每条消息的模板是否自定义
     */
    private final PushTemplateDefaults templateDefaults;

    /**
     * 推送配置备份用的钟。测试换成固定钟，免得同一秒内连存两份撞名覆盖。
     */
    private final Clock backupClock;

    @Autowired(required = false)
    private ObjectProvider<PushTargetLookup> targetLookups = emptyProvider(PushTargetLookup.class);

    @Autowired
    public ConfigUiDatasourceController(NovaCoreProperties properties,
                                        AbstractDataSource dataSource,
                                        ConfigurationValidator validator,
                                        NovaSenderService senderService,
                                        NovaEventHandlerService handlerService,
                                        DataSourceServiceRegistry dataSourceServiceRegistry,
                                        TimelineStore timeline,
                                        PushTemplateDefaults templateDefaults) {
        this(properties, dataSource, validator, senderService, handlerService, dataSourceServiceRegistry,
                timeline, templateDefaults, Clock.systemDefaultZone());
    }

    ConfigUiDatasourceController(NovaCoreProperties properties,
                                 AbstractDataSource dataSource,
                                 ConfigurationValidator validator,
                                 NovaSenderService senderService,
                                 NovaEventHandlerService handlerService,
                                 DataSourceServiceRegistry dataSourceServiceRegistry,
                                 TimelineStore timeline,
                                 PushTemplateDefaults templateDefaults,
                                 Clock backupClock) {
        this.properties = properties;
        this.dataSource = dataSource;
        this.validator = validator;
        this.senderService = senderService;
        this.handlerService = handlerService;
        this.dataSourceServiceRegistry = dataSourceServiceRegistry;
        this.timeline = timeline;
        this.templateDefaults = templateDefaults;
        this.backupClock = backupClock;
    }

    private static <T> ObjectProvider<T> emptyProvider(Class<T> type) {
        return new ObjectProvider<>() {
            @Override
            public T getObject() {
                throw new NoSuchBeanDefinitionException(type);
            }

            @Override
            public T getObject(Object... args) {
                throw new NoSuchBeanDefinitionException(type);
            }

            @Override
            public T getIfAvailable() {
                return null;
            }

            @Override
            public T getIfUnique() {
                return null;
            }

            @Override
            public Stream<T> stream() {
                return Stream.empty();
            }

            @Override
            public Stream<T> orderedStream() {
                return Stream.empty();
            }
        };
    }

    /**
     * 已注册数据源服务的直播平台
     * <p>
     * 添加主播时要给出平台名，而能查得到主播信息的平台正是这些。界面此前把平台名写死成
     * 一个具体平台，于是<b>没装那个插件时按钮照样点得动</b>，点完才在服务端被回一句
     * 「没有可用的数据源服务」；装了第二个平台时，界面上又没有地方选。
     * @return 平台名清单
     */
    @GetMapping("/api/platforms")
    public JSONObject platforms() {
        JSONObject result = new JSONObject();
        result.put("success", true);

        JSONArray platforms = new JSONArray();
        platforms.addAll(dataSourceServiceRegistry.platforms());

        result.put("platforms", platforms);
        return result;
    }

    /**
     * 读取推送配置 datasource.json
     * @return 推送配置
     */
    @GetMapping("/api/datasource")
    public JSONObject datasource() {
        synchronized (DATASOURCE_LOCK) {
            return readDatasource();
        }
    }

    private JSONObject readDatasource() {
        JSONObject result = new JSONObject();

        try {
            Path path = Path.of(properties.getDatasource().getJsonPath());
            String content = Files.exists(path) ? Files.readString(path, StandardCharsets.UTF_8) : "[]";

            result.put("success", true);
            result.put("content", content);
        } catch (IOException e) {
            log.error("读取推送配置失败", e);
            result.put("success", false);
            result.put("message", "读取失败: " + e.getMessage());
        }

        return result;
    }

    /**
     * 保存推送配置 datasource.json
     * <p>
     * 写入前除校验 JSON 格式外还检查语义：处理器类名与推送平台写错时，运行期只表现为
     * 「这个主播没有推送」，排查成本极高，因此必须在保存时就拦下。
     * @param body 请求体，content 字段为新内容
     * @return 保存结果
     */
    @PostMapping("/api/datasource")
    public ResponseEntity<JSONObject> saveDatasource(@RequestBody JSONObject body) {
        synchronized (DATASOURCE_LOCK) {
            return writeDatasource(body, "覆盖了整份推送配置");
        }
    }

    private ResponseEntity<JSONObject> writeDatasource(JSONObject body, String action) {
        return writeDatasource(body, action, null);
    }

    private ResponseEntity<JSONObject> writeDatasource(JSONObject body, String action, Set<String> submitted) {
        JSONObject result = new JSONObject();

        String content = body.getString("content");
        JSONArray previous;
        try {
            previous = readDatasourceUsers();
        } catch (IOException | RuntimeException malformed) {
            log.warn("旧推送配置无法读取，将以新配置记录本次操作", malformed);
            previous = new JSONArray();
        }
        JSONArray requested = null;
        try {
            requested = JSONArray.parseArray(content);
        } catch (RuntimeException malformed) {
            // 格式错误仍由校验器给出可读说明。
        }
        Set<String> changed = submitted;
        if (changed == null && requested != null) {
            changed = ConfigurationValidator.changedUsers(previous, requested);
        }
        // 成员只管自己的主播：别人的条目在第几位、uid 是多少，整台机器启用了几位，都不在他的报错里
        boolean member = ConfigUiAccess.memberAccount() != null;
        List<String> issues = member
                ? validator.validateMemberDatasource(content, senderService.getSenderNames(), changed)
                : validator.validateDatasource(content, senderService.getSenderNames(), changed);
        if (issues.isEmpty() && requested != null) {
            issues = ConfigurationValidator.validateAssistantRevenue(requested, submitted);
        }
        if (!issues.isEmpty()) {
            result.put("success", false);
            result.put("message", "推送配置有误，已拒绝保存");
            result.put("issues", issues);
            return ResponseEntity.badRequest().body(result);
        }

        // 超员在数据源那一层也拦得住，但那层只会拒收并写一行日志：界面照样回「已保存」，
        // 而多出来的几位从此不会被监控，使用者在界面上完全看不出来。所以保存这一步得自己说清楚
        int enabledStreamers = countEnabledStreamers(content);
        if (enabledStreamers > MonitorLimit.MAX_STREAMERS) {
            result.put("success", false);
            result.put("message", member
                    ? "最多同时监控 " + MonitorLimit.MAX_STREAMERS + " 位主播，保存后会超出上限，请联系管理员"
                    : "最多同时监控 " + MonitorLimit.MAX_STREAMERS + " 位主播（本次提交 " + enabledStreamers + " 位）");
            return ResponseEntity.badRequest().body(result);
        }

        Path path = Path.of(properties.getDatasource().getJsonPath());
        try {
            if (Files.exists(path)) {
                recordBackupOutcome(new TimestampedFileBackup(path, backupClock)
                        .backupForSave(properties.getConfigUi().getBackupKeep()));
            }
            DurableFiles.replace(path, content);
            try {
                ConfigUiOperationAdvice.datasourceChanged(previous, JSONArray.parseArray(content));
            } catch (RuntimeException error) {
                log.warn("推送配置操作记录失败，配置已保存，将继续重载", error);
            }
            if (dataSource instanceof org.frostnova.nova.core.datasource.JsonDataSource json) json.reload();

            result.put("success", true);
            result.put("message", "已保存，配置已生效");
            log.info("{} {}", ConfigUiAccess.actor(), action);
        } catch (IOException e) {
            log.error("保存推送配置失败", e);
            result.put("success", false);
            result.put("message", "保存失败: " + SaveFailureText.explain(e, path));
        }

        return ResponseEntity.ok(result);
    }

    private static final Object DATASOURCE_LOCK = org.frostnova.nova.core.service.state.DatasourceChannelStore.LOCK;

    private static final String DATASOURCE_CONFLICT = "这位主播的配置刚被别人改过，请重新载入";

    /** 导航只带身份、开关、通知类型和模板是否自定义，不带消息正文与参数。 */
    @GetMapping("/api/datasource/users")
    public JSONObject datasourceUsers() {
        synchronized (DATASOURCE_LOCK) {
            try {
                JSONArray summaries = new JSONArray();
                for (Object item : readDatasourceUsers()) {
                    JSONObject user = (JSONObject) item;
                    if (!ConfigUiAccess.visible(user.getString("platform"), user.getLong("uid"))) continue;
                    JSONObject summary = fields(user, "platform", "uid", "enabled", "roomId");
                    JSONArray targets = new JSONArray();
                    for (Object entry : user.getJSONArray("targets") == null ? new JSONArray() : user.getJSONArray("targets")) {
                        JSONObject target = (JSONObject) entry;
                        JSONObject brief = fields(target, "platform", "type", "num", "enabled");
                        JSONArray messages = new JSONArray();
                        for (Object messageEntry : target.getJSONArray("messages") == null ? new JSONArray() : target.getJSONArray("messages")) {
                            JSONObject message = (JSONObject) messageEntry;
                            messages.add(fields(message, "handler", "enabled").fluentPut("_custom", datasourceMessageCustom(message)));
                        }
                        brief.put("messages", messages);
                        targets.add(brief);
                    }
                    summary.put("targets", targets);
                    summaries.add(summary);
                }
                return new JSONObject().fluentPut("success", true).fluentPut("users", summaries);
            } catch (IOException | RuntimeException e) {
                return datasourceError("读取推送配置 datasource.json 失败: " + e.getMessage());
            }
        }
    }

    @GetMapping("/api/datasource/users/{platform}/{uid}")
    public JSONObject datasourceUser(@PathVariable String platform, @PathVariable String uid) {
        return readDatasourceUser(platform, uid, false);
    }

    @GetMapping("/api/datasource/users/{platform}/{uid}/version")
    public JSONObject datasourceUserVersion(@PathVariable String platform, @PathVariable String uid) {
        return readDatasourceUser(platform, uid, true);
    }

    private JSONObject readDatasourceUser(String platform, String uid, boolean versionOnly) {
        synchronized (DATASOURCE_LOCK) {
            try {
                JSONObject user = findDatasourceUser(readDatasourceUsers(), platform, uid);
                if (user == null) return datasourceError("未找到这位主播，请重新载入").fluentPut("missing", true);
                JSONObject result = new JSONObject().fluentPut("success", true).fluentPut("version", datasourceVersion(user));
                if (!versionOnly) result.put("user", user);
                return result;
            } catch (IOException | RuntimeException e) {
                return datasourceError("读取推送配置 datasource.json 失败: " + e.getMessage());
            }
        }
    }

    @PostMapping("/api/datasource/users")
    public ResponseEntity<JSONObject> addDatasourceUser(@RequestBody JSONObject body) {
        return changeDatasourceUser(null, null, body, "add");
    }

    @PostMapping("/api/datasource/users/{platform}/{uid}")
    public ResponseEntity<JSONObject> saveDatasourceUser(@PathVariable String platform, @PathVariable String uid,
                                                        @RequestBody JSONObject body) {
        return changeDatasourceUser(platform, uid, body, "save");
    }

    @PostMapping("/api/datasource/users/{platform}/{uid}/delete")
    public ResponseEntity<JSONObject> deleteDatasourceUser(@PathVariable String platform, @PathVariable String uid,
                                                          @RequestBody JSONObject body) {
        return changeDatasourceUser(platform, uid, body, "delete");
    }

    private ResponseEntity<JSONObject> changeDatasourceUser(String platform, String uid, JSONObject body, String action) {
        synchronized (DATASOURCE_LOCK) {
            try {
                JSONObject replacement = body.getJSONObject("user");
                if ("add".equals(action)) {
                    if (replacement == null || replacement.getString("platform") == null || replacement.getString("uid") == null) {
                        return ResponseEntity.badRequest().body(datasourceError("请提供主播的平台与 uid"));
                    }
                    platform = replacement.getString("platform");
                    uid = replacement.getString("uid");
                }
                JSONArray users = readDatasourceUsers();
                JSONObject current = findDatasourceUser(users, platform, uid);
                if ("add".equals(action) ? current != null
                        : current == null || !datasourceVersion(current).equals(body.getString("version"))) {
                    return ResponseEntity.status(HttpStatus.CONFLICT).body(datasourceError("add".equals(action) ? "这位主播已经添加过了" : DATASOURCE_CONFLICT)
                            .fluentPut("conflict", true).fluentPut("missing", current == null));
                }
                if (!"delete".equals(action) && (replacement == null
                        || !Objects.equals(platform, replacement.getString("platform"))
                        || !Objects.equals(uid, replacement.getString("uid")))) {
                    return ResponseEntity.badRequest().body(datasourceError("主播的平台与 uid 不可更改"));
                }
                if ("save".equals(action) && ConfigUiAccess.memberAccount() != null) {
                    String issue = validateMemberTargets(users, current, replacement);
                    if (issue != null) return ResponseEntity.badRequest().body(datasourceError(issue));
                }
                if ("save".equals(action)) {
                    // 摘要与向导可能没有名单字段；只有显式提供（包括空数组）才替换。
                    for (String field : List.of("dynamicBlockWords", "wordCloudBlockWords", "wordCloudExcludeUids")) {
                        if (!replacement.containsKey(field) && current.containsKey(field)) {
                            replacement.put(field, current.get(field));
                        }
                    }
                }
                String description = switch (action) {
                    case "add" -> "加了主播 ";
                    case "delete" -> "删了主播 ";
                    default -> "存了主播 ";
                } + ConfigUiAudit.streamer(dataSource, platform, uid) + ("delete".equals(action) ? "" : " 的推送配置");
                if ("delete".equals(action)) users.remove(current);
                else if (current == null) users.add(replacement);
                else users.set(users.indexOf(current), replacement);

                ResponseEntity<JSONObject> response = writeDatasource(new JSONObject().fluentPut("content", formatDatasource(users, 0)), description, Set.of(platform + ":" + uid));
                if (response.getBody().getBooleanValue("success") && !"delete".equals(action)) {
                    response.getBody().put("version", datasourceVersion(replacement));
                }
                return response;
            } catch (IOException | RuntimeException e) {
                return ResponseEntity.ok(datasourceError("保存推送配置失败: " + e.getMessage()));
            }
        }
    }

    /**
     * 成员保存一位主播时核新加的通道
     * <p>
     * 这位主播原先没有的通道（改了平台、类型或号码的也算新加）必须已经在成员名下某位主播上用着，
     * 不是的整次拒绝，不问推送平台；是的再照旧问推送平台机器人在不在那个群、有没有这位好友。
     * @param users 保存前的推送配置，用来现算成员自己的通道
     * @return 拒绝的说明；可以保存时为 {@code null}
     */
    private String validateMemberTargets(JSONArray users, JSONObject current, JSONObject replacement) {
        JSONArray oldTargets = current.getJSONArray("targets");
        JSONArray targets = replacement.getJSONArray("targets");
        if (targets == null) return null;
        ConfigUiMemberTargets own = null;
        for (int index = 0; index < targets.size(); index++) {
            JSONObject target = targets.getJSONObject(index);
            JSONObject previous = oldTargets == null ? null : oldTargets.stream().map(item -> (JSONObject) item).filter(old ->
                    Objects.equals(old.getString("platform"), target.getString("platform"))
                    && Objects.equals(old.getInteger("type"), target.getInteger("type"))
                    && Objects.equals(old.getLong("num"), target.getLong("num"))).findFirst().orElse(null);
            if (ConfigurationValidator.assistantEnabled(target) && !ConfigurationValidator.assistantEnabled(previous)) {
                return "问数开关只有管理员能打开";
            }
            if (previous != null) continue;
            String platform = target.getString("platform");
            Long num = org.frostnova.nova.core.config.ui.auth.ConfigUiStreamerId.positiveDecimal(target.get("num"));
            Integer code = target.getInteger("type");
            PushTargetType type = code == null ? null : PushTargetType.of(code);
            if (platform == null || num == null || type == null || type == PushTargetType.UNKNOWN)
                return "请填写完整的推送平台、会话类型与号码";
            if (own == null) own = ConfigUiMemberTargets.of(users);
            if (!own.contains(platform, type, num)) return "会话 " + num + "：" + ConfigUiMemberTargets.REFUSAL;
            var lookup = targetLookups.orderedStream().filter(item -> item.supports(platform)).findFirst();
            if (lookup.isEmpty()) return "无法核实会话 " + num + "，请联系管理员检查推送平台";
            var found = lookup.get().lookup(platform, type, num, ConfigUiAccess.memberAccount());
            if (!found.found()) return "会话 " + num + "：" + found.message();
        }
        return null;
    }

    private boolean datasourceMessageCustom(JSONObject message) {
        String name = message.getString("handler");
        if (name == null) return false;
        var handler = handlerService.getHandler(name);
        JSONObject params = message.getJSONObject("params");
        if (handler.isEmpty() || params == null) return false;
        JSONObject defaults = templateDefaults.paramsOf(handler.get());
        Set<String> known = new LinkedHashSet<>(defaults.keySet());
        handler.get().options().forEach(option -> known.add(option.key()));
        known.add(AtMode.PARAM_KEY);
        return params.entrySet().stream().anyMatch(entry -> known.contains(entry.getKey())
                && (!defaults.containsKey(entry.getKey())
                || !Objects.equals(String.valueOf(entry.getValue()), String.valueOf(defaults.get(entry.getKey())))));
    }

    private JSONArray readDatasourceUsers() throws IOException {
        Path path = Path.of(properties.getDatasource().getJsonPath());
        String content = Files.exists(path) ? Files.readString(path, StandardCharsets.UTF_8) : "[]";
        if (content.startsWith("\uFEFF")) content = content.substring(1);
        if (content.isBlank()) return new JSONArray();
        JSONArray users = JSONArray.parseArray(content);
        if (users == null) throw new IllegalArgumentException("配置应为数组");
        return users;
    }

    /** 与推送页 JSON.stringify 的两格缩进一致，保留 null 与空容器，不写展示字段。 */
    public static String formatDatasource(Object value, int depth) {
        String indent = "  ".repeat(depth);
        String childIndent = indent + "  ";
        if (value instanceof Map<?, ?> map) {
            List<String> fields = new ArrayList<>();
            map.forEach((key, item) -> {
                if (!String.valueOf(key).startsWith("_")) {
                    fields.add(childIndent + JSONObject.toJSONString(key) + ": " + formatDatasource(item, depth + 1));
                }
            });
            return fields.isEmpty() ? "{}" : "{\n" + String.join(",\n", fields) + "\n" + indent + "}";
        }
        if (value instanceof List<?> list) {
            List<String> items = list.stream().map(item -> childIndent + formatDatasource(item, depth + 1)).toList();
            return items.isEmpty() ? "[]" : "[\n" + String.join(",\n", items) + "\n" + indent + "]";
        }
        return JSONObject.toJSONString(value);
    }

    private JSONObject findDatasourceUser(JSONArray users, String platform, String uid) {
        for (Object entry : users) {
            JSONObject user = (JSONObject) entry;
            if (Objects.equals(platform, user.getString("platform")) && Objects.equals(uid, user.getString("uid"))) return user;
        }
        return null;
    }

    private JSONObject fields(JSONObject source, String... keys) {
        JSONObject result = new JSONObject();
        for (String key : keys) if (source.containsKey(key)) result.put(key, source.get(key));
        return result;
    }

    private JSONObject datasourceError(String message) {
        return new JSONObject().fluentPut("success", false).fluentPut("message", message);
    }

    /** 对象键序与空白不影响版本，数组顺序及所有配置字段都参与摘要。 */
    private Object canonicalDatasource(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> sorted = new TreeMap<>();
            map.forEach((key, item) -> sorted.put(String.valueOf(key), canonicalDatasource(item)));
            return sorted;
        }
        if (value instanceof List<?> list) return list.stream().map(this::canonicalDatasource).toList();
        return value;
    }

    private String datasourceVersion(JSONObject user) {
        try {
            byte[] bytes = JSONObject.toJSONString(canonicalDatasource(user)).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * 备份这一步的结果落到日志页：跳过时记「没留备份」，留成时只有真裁掉了旧份才记一条
     * <p>
     * 与 {@link ConfigurationFileService} 里配置文件那一路同一套字段：同一件事在日志页上
     * 时有时无，比两边都不记更难查——使用者会以为「这一次没删」。
     * @param outcome 保存前的备份这一步的结果
     */
    private void recordBackupOutcome(TimestampedFileBackup.BackupOutcome outcome) {
        if (outcome.skipped()) {
            timeline.record(outcome.skippedEvent("推送配置"));
            return;
        }
        if (outcome.pruned().isEmpty()) {
            return;
        }

        // 一份没删的时候什么也不记：每次保存都记一条「清理了 0 份」，
        // 会让日志页上真正删掉东西的那几条淹在里面
        int keep = properties.getConfigUi().getBackupKeep();
        timeline.record(TimelineEvent.of(TimelineEventType.BACKUP_PRUNED, TimelineEvent.Level.INFO)
                .text("推送配置备份留 " + keep + " 份，清掉最旧的 " + outcome.pruned().size() + " 份")
                .detail("keep", String.valueOf(keep))
                .detail("pruned", String.join(",", outcome.pruned()))
                .build());
    }

    /**
     * 统计推送配置中启用的主播数
     * <p>
     * 缺少 enabled 字段的按启用计，与数据源加载时的认法保持一致；内容不是数组时返回 0，
     * 交由前面的格式校验去回绝，这里不重复报同一件事。
     * @param content 推送配置内容
     * @return 启用的主播数
     */
    private int countEnabledStreamers(String content) {
        JSONArray users;
        try {
            users = JSONArray.parseArray(content);
        } catch (Exception e) {
            return 0;
        }

        if (users == null) {
            return 0;
        }

        int count = 0;
        for (int i = 0; i < users.size(); i++) {
            JSONObject user;
            try {
                user = users.getJSONObject(i);
            } catch (Exception e) {
                continue;
            }

            if (user != null && !Boolean.FALSE.equals(user.getBoolean("enabled"))) {
                count++;
            }
        }

        return count;
    }
}
