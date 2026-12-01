package org.frostnova.nova.core.config.ui;

import org.junit.jupiter.api.Test;

import java.io.IOException;

class SettingsGroupViewTest {
    private static final String FIXTURE = FrontendFixture.fixture("settings-view-fixture.mjs");

    @Test
    void opensOnlyTheFirstGroup() throws IOException, InterruptedException {
        FrontendFixture.run(FIXTURE, "默认组选中", "single");
    }

    @Test
    void advancedFieldsStayInTheirGroup() throws IOException, InterruptedException {
        FrontendFixture.run(FIXTURE, "组内更多设置", "more");
    }

    @Test
    void searchShowsMatchesAcrossGroupsOnce() throws IOException, InterruptedException {
        FrontendFixture.run(FIXTURE, "跨组筛选", "search");
    }

    @Test
    void namedRouteSelectsTheRequestedGroup() throws IOException, InterruptedException {
        FrontendFixture.run(FIXTURE, "设置组跳转", "jump");
    }
}
