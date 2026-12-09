package org.frostnova.nova.core.config.ui;

import org.junit.jupiter.api.Test;

class NavLinksFrontendTest {
    @Test
    void externalLinksKeepTheirPlaceAndDoNotActAsRoutes() throws Exception {
        FrontendFixture.runFromModule("src/test/resources/frontend/nav-links-fixture.mjs", "控制台导航链接");
    }
}
