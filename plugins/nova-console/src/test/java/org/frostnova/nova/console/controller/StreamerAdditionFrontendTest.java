package org.frostnova.nova.console.controller;

import org.junit.jupiter.api.Test;

import java.util.Map;

class StreamerAdditionFrontendTest {
    private static final String FIXTURE = "src/test/resources/frontend/streamer-addition-fixture.mjs";

    @Test
    void addsStreamerFromList() throws Exception {
        FrontendFixture.runFromModule(FIXTURE, "从主播列表添加主播");
    }

    @Test
    void findsNewlySavedStreamersOnPushEntry() throws Exception {
        FrontendFixture.runFromModule(FIXTURE, "推送页进页补新主播", Map.of("PUSH_ENTRY", "true"));
    }
}
