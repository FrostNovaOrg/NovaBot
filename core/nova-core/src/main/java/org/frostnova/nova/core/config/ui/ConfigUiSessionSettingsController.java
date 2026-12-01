package org.frostnova.nova.core.config.ui;

import org.frostnova.nova.core.plugin.console.ConsolePaths;
import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.core.command.CommandSettingsService;
import org.frostnova.nova.core.config.ui.auth.ConfigUiStreamerId;
import org.frostnova.nova.core.enums.PushTargetType;
import org.frostnova.nova.core.model.PushTarget;
import org.frostnova.nova.core.service.state.NovaStateStore;
import org.frostnova.nova.core.service.state.RevenueVisibilityService;
import org.frostnova.nova.core.service.state.SessionKey;
import org.frostnova.nova.core.service.state.SessionQuietHoursService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@ConditionalOnProperty(name = "novabot.core.config-ui.enabled", havingValue = "true", matchIfMissing = true)
public class ConfigUiSessionSettingsController {
    private static final String OFFICIAL = "qq-official";
    private static final PushTargetType GROUP = PushTargetType.GROUP;
    private static final Map<String, String> SETTINGS = Map.of(
            RevenueVisibilityService.NAMESPACE, "金额可见",
            CommandSettingsService.NAMESPACE, "命令开关",
            SessionQuietHoursService.NAMESPACE, "静音时段");

    private final NovaStateStore state;
    private final OfficialGroupSettings settings;

    public ConfigUiSessionSettingsController(NovaStateStore state, RevenueVisibilityService revenue,
                                             SessionQuietHoursService quiet) {
        this.state = state;
        this.settings = new OfficialGroupSettings(state, revenue, quiet);
    }

    @PostMapping(ConsolePaths.BASE_PATH + "/api/state/copy-to-official-group")
    public ResponseEntity<JSONObject> copyToOfficialGroup(@RequestBody JSONObject body) {
        String platform = body.get("platform") instanceof String value ? value : "";
        Long num = ConfigUiStreamerId.positiveDecimal(body.get("num"));
        Long officialNum = ConfigUiStreamerId.positiveDecimal(body.get("officialNum"));
        Long type = ConfigUiStreamerId.positiveDecimal(body.get("type"));
        if (platform.isBlank() || OFFICIAL.equals(platform)
                || type == null || type != GROUP.getCode() || num == null || officialNum == null) {
            return ResponseEntity.badRequest().body(JSONObject.of("success", false,
                    "message", "请选择原群和要换到的官方群"));
        }
        ConfigUiOperationAdvice.session(OFFICIAL, GROUP.getCode(), officialNum);
        String from = SessionKey.require(platform, GROUP, num);
        String to = SessionKey.require(OFFICIAL, GROUP, officialNum);
        try {
            JSONObject channel = body.getJSONObject("channel");
            PushTarget source = channel == null ? new PushTarget() : channel.toJavaObject(PushTarget.class);
            source.setPlatform(platform);
            source.setType(GROUP);
            source.setNum(num);
            // 金额和静音使用通道设置，只有仍生效的群命令需要从旧会话写到新会话。
            JSONObject result = state.copyMissingKeyAndSave(from, to, SETTINGS.keySet(),
                    namespace -> CommandSettingsService.NAMESPACE.equals(namespace) ? settings.groupCommandsToCopy(source) : null,
                    skipped -> settings.resolve(source, OFFICIAL, officialNum).fluentPut("success", true)
                            .fluentPut("skipped", skipped.stream().map(SETTINGS::get).sorted().toList()));
            return ResponseEntity.ok(result);
        } catch (IllegalStateException error) {
            return ResponseEntity.internalServerError().body(JSONObject.of("success", false,
                    "message", error.getMessage()));
        }
    }
}
