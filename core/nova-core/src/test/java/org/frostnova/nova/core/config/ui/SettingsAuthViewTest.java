package org.frostnova.nova.core.config.ui;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;

/**
 * 二次验证开关即时更新 {@code store.totpRequired}
 * <p>
 * 夹具读源码树里那一份，不是构建产物里的副本。切段按花括号配平截到块尾。
 * <p>
 * 「由 JUnit 拉起 node、找不到 node 时红而不是跳过」这两条规矩见 {@link FrontendFixture}。
 */
@DisplayName("二次验证开关同步状态")
class SettingsAuthViewTest {
    private static final String FIXTURE = FrontendFixture.fixture("settings-auth-fixture.mjs");

    @Test
    @DisplayName("settle 更新 store.totpRequired")
    void settleSyncsTotpRequired() throws IOException, InterruptedException {
        FrontendFixture.run(FIXTURE, "二次验证开关同步状态");
    }
}
