package org.frostnova.nova.core.config.ui;

import org.junit.jupiter.api.Test;

class TopPageNavigationTest {
    @Test
    void pluginPagesKeepTheirRoutesWhenGroupedUnderAnotherPage() throws Exception {
        FrontendFixture.runFromModule("src/test/resources/frontend/top-page-navigation-fixture.mjs", "控制台整页导航");
    }
}
