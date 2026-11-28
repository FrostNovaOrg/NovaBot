package org.frostnova.nova.core.config.ui;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 访问令牌页下半那一节外部面板只读口令，以及两种凭据签发回包迟到时的明文
 * <p>
 * 夹具载入 index.html 里访问令牌页那一段与 api-tokens.js、tokens.js 原文，进页走 main.js 里的那个函数。
 */
@DisplayName("访问令牌页的外部面板只读口令")
class EventTokensSectionTest {
    private static final String FIXTURE = FrontendFixture.fixture("event-tokens-section-fixture.mjs");

    // 抓的故障：只读口令的明文离开访问令牌页之后还留在页面里，切回来或旁人凑过来就看得到
    @Test
    @DisplayName("签发、吊销照旧；离开本页后只读口令明文被清掉")
    void legacyTokenIsClearedAfterLeavingPage() throws Exception {
        FrontendFixture.run(FIXTURE, "只读口令签发与离开后清除", "clear");
    }

    // 抓的故障：签发请求还没回来人就走了，迟到的回包把明文写进已经不在屏幕上的页面（两种凭据）
    @Test
    @DisplayName("签发回包迟到、人已离开时不写明文")
    void lateIssueReplyWritesNoPlaintext() throws Exception {
        FrontendFixture.run(FIXTURE, "签发回包迟到", "late");
    }

    // 抓的故障：成员打开访问令牌页，看到只给管理员的那一节，或页上落一句没有权限的报错
    @Test
    @DisplayName("成员看不到只读口令那一节，也不请求它的名单")
    void memberSeesNoLegacySection() throws Exception {
        FrontendFixture.run(FIXTURE, "成员的访问令牌页", "member");
    }
}
