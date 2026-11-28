package org.frostnova.nova.bilibili.health;

import org.frostnova.nova.bilibili.config.NovaBilibiliProperties;
import org.frostnova.nova.bilibili.service.BilibiliAccountService;
import org.frostnova.nova.core.plugin.health.HealthStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 哔哩哔哩登录态健康探针测试
 * <p>
 * 除登录态本身外，还覆盖「已登录但拿不到刷新口令」这一实测存在的情况：
 * 此时自动续期会一直静默跳过，凭据到期后表现为「某天突然掉登录」，必须让使用者看得见。
 */
@DisplayName("哔哩哔哩登录健康探针")
class BilibiliLoginHealthProbeTest {
    @Test
    @DisplayName("未登录时应判定为不可用并给出扫码指引")
    void shouldReportDownWhenLoggedOut() {
        BilibiliAccountService account = mock(BilibiliAccountService.class);
        when(account.isLoggedIn()).thenReturn(false);
        when(account.getPendingQrCodeContent()).thenReturn("https://example.invalid/qr");

        HealthStatus status = probe(account, new NovaBilibiliProperties()).check();

        assertEquals(HealthStatus.Level.DOWN, status.level());
        assertEquals("等待扫码登录", status.summary());
        assertEquals(BilibiliLoginHealthProbe.ADVICE_WITH_QR, status.advice());
        assertFalse(status.advice().contains("启动日志"), "卡上有二维码时不应再指去启动日志");
    }

    @Test
    @DisplayName("未登录且没有二维码时应仍指引去启动日志")
    void shouldPointToStartupLogWhenQrMissing() {
        BilibiliAccountService account = mock(BilibiliAccountService.class);
        when(account.isLoggedIn()).thenReturn(false);
        when(account.getPendingQrCodeContent()).thenReturn(null);

        HealthStatus status = probe(account, new NovaBilibiliProperties()).check();

        assertEquals(HealthStatus.Level.DOWN, status.level());
        assertEquals("未登录", status.summary());
        assertEquals(BilibiliLoginHealthProbe.ADVICE_WITHOUT_QR, status.advice());
        assertTrue(status.advice().contains("启动日志"), "卡上没有二维码时启动日志是退路");
    }

    @Test
    @DisplayName("⚠️ 已登录但凭据暂未确认：如实标注降级，不许拼出「正常（uid null）」")
    void shouldReportDegradedWhileLoginUnconfirmed() {
        BilibiliAccountService account = mock(BilibiliAccountService.class);
        when(account.isLoggedIn()).thenReturn(true);
        // 保留凭据按已登录启动（启动验证没拿到答复）、uid 尚未确认时的真实状态
        when(account.getLoginUid()).thenReturn(null);

        HealthStatus status = probe(account, new NovaBilibiliProperties()).check();

        // 抓的用户故障：重启时网络抖了一下，状态页写着「正常（uid null）」，级别还是正常
        // ——凭据真假未明不是「正常」，null 也不是说给使用者的话
        assertEquals(HealthStatus.Level.DEGRADED, status.level(), "凭据真假未明不能记成正常");
        assertTrue(status.summary().contains("暂未确认"), "实际: " + status.summary());
        assertFalse(status.summary().contains("null"), "uid 未知不该把 null 拼给使用者");
        assertTrue(status.advice().contains("网络"), "要讲清多半是网络不通, 实际: " + status.advice());
        assertTrue(status.advice().contains("照常运行"), "要讲清已保留凭据照常运行, 实际: " + status.advice());
        assertTrue(status.advice().contains("自动关注"), "要讲清确认之前自动关注暂停, 实际: " + status.advice());
        assertTrue(status.advice().contains("自动确认"), "要讲清网络恢复后会自动确认, 实际: " + status.advice());
    }

    @Test
    @DisplayName("已登录且可自动续期时应判定为正常且不额外提示")
    void shouldReportPlainOkWhenRefreshable() {
        BilibiliAccountService account = loggedIn();
        when(account.isRefreshable()).thenReturn(true);

        HealthStatus status = probe(account, new NovaBilibiliProperties()).check();

        assertEquals(HealthStatus.Level.OK, status.level());
        assertEquals("正常（uid 19805387116684）", status.summary());
        assertTrue(status.advice().isBlank());
    }

    @Test
    @DisplayName("已登录但拿不到刷新口令时应说明无法自动续期")
    void shouldExplainWhenNotRefreshable() {
        BilibiliAccountService account = loggedIn();
        // 实测服务端会把扫码登录的 refresh_token 返回为空串，此时续期会一直静默跳过
        when(account.isRefreshable()).thenReturn(false);

        HealthStatus status = probe(account, new NovaBilibiliProperties()).check();

        assertEquals(HealthStatus.Level.OK, status.level(), "不影响当前推送, 不应报成异常而稀释告警");
        assertTrue(status.summary().contains("无法自动续期"), "实际为: " + status.summary());
        assertTrue(status.advice().contains("重新扫码"), "应说明后果与应对方式");
    }

    @Test
    @DisplayName("关闭自动续期后不应再提示刷新口令的事")
    void shouldStaySilentWhenAutoRefreshDisabled() {
        BilibiliAccountService account = loggedIn();
        when(account.isRefreshable()).thenReturn(false);

        NovaBilibiliProperties properties = new NovaBilibiliProperties();
        properties.getAccount().setAutoRefreshCookie(false);

        HealthStatus status = probe(account, properties).check();

        assertEquals("正常（uid 19805387116684）", status.summary(), "使用者主动关掉的功能不该反复提醒");
    }

    @Test
    @DisplayName("⚠️ 匿名模式必须在状态页如实标注，且不许记成正常")
    void shouldLabelAnonymousHonestly() {
        BilibiliAccountService account = mock(BilibiliAccountService.class);
        when(account.isAnonymous()).thenReturn(true);
        when(account.isLoggedIn()).thenReturn(false);

        HealthStatus status = probe(account, new NovaBilibiliProperties()).check();

        // 不是故障，是配置选出来的，所以不该是 DOWN；但它确实拿不全数据，
        // 记 OK 就等于在界面上说「一切正常」，而那不是真的
        assertEquals(HealthStatus.Level.DEGRADED, status.level());
        assertEquals("匿名模式（未登录）", status.summary());

        // 与启动日志、用户手册共用同一份文本。分开写三遍迟早会各说各话
        assertEquals(BilibiliAccountService.ANONYMOUS_NOTICE, status.advice());

        // 不许把匿名模式描述成「功能一致的免登录版」: 这四件事必须说出来。
        // 措辞在 2026-08-10 改过一次：原先是「部分房间的弹幕可能被服务端限制下发（实测已证实）」，
        // 「部分房间」「可能」太软，读起来像小概率事件，而实测是个人房普遍只有一成。
        // 断言跟着改成「必须给出那个数字」——比断言某个具体词更贴近这条测试真正要守的东西
        assertTrue(status.advice().contains("约一成"), "要说清个人房只能拿到约一成，不能只说「可能收不全」");
        assertTrue(status.advice().contains("实测"), "要说清这是实测结论而非推测");
        assertTrue(status.advice().matches("(?s).*\\d+(\\.\\d+)?%.*"), "要带上实测区间，让人能自己判断值不值得登录");
        assertTrue(status.advice().contains("uid"), "要说清发送者 uid 被抹成 0");
        assertTrue(status.advice().contains("配置登录"), "要给出拿到完整数据的办法");
    }

    @Test
    @DisplayName("⚠️ 本探针必须自报量的是登录态：时间线据此把登录失效单列一类")
    void shouldDeclareItselfAsLoginState() {
        // 这一项默认是 false，也就是说漏了这行覆写不会有任何报错——
        // 表现只是「登录掉了的那一次在日志页上混进了普通状态变化」，
        // 而那种事一年不出一次，没人会因为它没单独出现而起疑
        assertTrue(probe(loggedIn(), new NovaBilibiliProperties()).loginState());
    }

    @Test
    @DisplayName("哔哩哔哩页的登录说明与探针讲同一套后果：动态与自动关注停、直播不受影响、不说静默；说会发告警时要写明须配了告警通道")
    void loginHintOnPageMatchesProbeConsequences() throws IOException {
        // 掉登录时探针判 DOWN，健康监控据此发告警；页上若说「静默停止」，
        // 使用者会以为出了事没人提醒，从而不去配告警。
        // 反过来也不能只说「启用告警就会收到」：默认告警开着却一个通道都没配，
        // AlertService.deliver 筛不出可用通道，只记一条「没有配置告警通道」，什么也不发
        String hint;
        try (InputStream in = getClass().getResourceAsStream("/config-ui-pages/bilibili.js")) {
            assertNotNull(in, "类路径上找不到 config-ui-pages/bilibili.js");
            String page = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            hint = page.lines().filter(line -> line.contains("登录失效后")).findFirst().orElse("");
        }
        assertFalse(hint.isEmpty(), "哔哩哔哩页上找不到讲登录失效后果的那句");

        assertTrue(BilibiliLoginHealthProbe.ADVICE_WITHOUT_QR.contains("自动关注"), "探针的说法变了，本格要跟着改");
        assertFalse(hint.contains("静默"), "掉登录会告警，不是静默：" + hint);
        assertTrue(hint.contains("动态推送与自动关注将停止"), "探针说动态与自动关注都停，页上没说全：" + hint);
        assertTrue(hint.contains("直播推送不受影响"), hint);
        assertTrue(hint.contains("告警"), "页上没说会收到告警：" + hint);
        assertTrue(hint.contains("启用告警") && hint.contains("配置了告警通道"),
                "只启用告警、没配通道时什么也不发，页上漏了通道前提：" + hint);
    }

    /**
     * 构造一个已登录的账号服务
     * @return 账号服务
     */
    private BilibiliAccountService loggedIn() {
        BilibiliAccountService account = mock(BilibiliAccountService.class);
        when(account.isLoggedIn()).thenReturn(true);
        when(account.getLoginUid()).thenReturn(19805387116684L);
        return account;
    }

    /**
     * 构造被测探针
     * @param account 账号服务
     * @param properties 配置
     * @return 探针
     */
    private BilibiliLoginHealthProbe probe(BilibiliAccountService account, NovaBilibiliProperties properties) {
        return new BilibiliLoginHealthProbe(account, properties);
    }
}
