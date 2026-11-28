package org.frostnova.nova.core.config.ui;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 访问令牌明文的清理与成员视图
 * <p>
 * 夹具载入 index.html 里访问令牌页那一段和 api-tokens.js。
 */
@DisplayName("访问令牌页的明文清理与成员视图")
class EventTokensSectionTest {
    private static final String FIXTURE = FrontendFixture.fixture("event-tokens-section-fixture.mjs");

    @Test
    @DisplayName("离页时清除访问令牌明文，迟到的签发回包不显示明文")
    void lateIssueReplyWritesNoPlaintext() throws Exception {
        FrontendFixture.run(FIXTURE, "访问令牌明文清理", "late");
    }

    // 防止成员点击「签发令牌」或在名称框按回车时没有反应，签不出令牌。
    @Test
    @DisplayName("成员可以签发访问令牌，并查看自己的令牌清单")
    void memberCanManageOwnTokens() throws Exception {
        FrontendFixture.run(FIXTURE, "成员的访问令牌页", "member");
    }
}
