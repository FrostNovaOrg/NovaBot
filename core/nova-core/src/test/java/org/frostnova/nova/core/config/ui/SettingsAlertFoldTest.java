package org.frostnova.nova.core.config.ui;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;

@DisplayName("告警卡的展开与筛选")
class SettingsAlertFoldTest {
    @Test
    void alertCardsOpenForMatchesAndNamedJumps() throws IOException, InterruptedException {
        FrontendFixture.run(FrontendFixture.fixture("settings-alert-fold-fixture.mjs"), "告警卡开合");
    }
}
