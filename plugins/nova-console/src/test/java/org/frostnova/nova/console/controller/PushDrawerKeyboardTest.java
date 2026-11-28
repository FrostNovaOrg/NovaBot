package org.frostnova.nova.console.controller;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;

@DisplayName("推送页通道面板的键盘操作")
class PushDrawerKeyboardTest {

    @Test
    @DisplayName("打开后聚焦可用控件，Esc 能关，Tab 圈在面板里，关闭后焦点回到入口")
    void channelDrawerWorksFromKeyboard() throws IOException, InterruptedException {
        FrontendFixture.runFromModule("src/test/resources/frontend/push-drawer-keyboard-fixture.mjs",
                "通道面板的键盘操作");
    }
}
