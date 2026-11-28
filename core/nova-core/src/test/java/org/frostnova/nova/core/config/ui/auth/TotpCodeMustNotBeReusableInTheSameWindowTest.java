package org.frostnova.nova.core.config.ui.auth;

import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.config.ui.ConfigurationFileService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 同一窗口内已经用过的动态码不得再被接受
 * <p>
 * 校验成功后必须消费该时间步。否则知道口令的人只要拿到还在窗口内的一枚已用码，
 * 就能再登一次。
 */
@DisplayName("动态码成功使用后同一窗口不得再用")
class TotpCodeMustNotBeReusableInTheSameWindowTest {
    private static final String PASSWORD = "correct horse battery staple";

    /** 这一组量的是动态码能不能重用，口令哈希只迭代 1 次，见 {@link LowIterationPasswordHash} */
    private static final String PASSWORD_HASH = LowIterationPasswordHash.of(PASSWORD);

    private static final String SECRET = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ";

    private static final Instant NOW = Instant.parse("2026-09-04T12:00:00Z");

    private final AtomicReference<Instant> clock = new AtomicReference<>(NOW);

    private ConfigUiAuthService authService;

    @BeforeEach
    void setUp() {
        NovaCoreProperties.ConfigUi.Auth properties = new NovaCoreProperties.ConfigUi.Auth();
        properties.setPassword(PASSWORD_HASH);
        properties.setTotp(true);
        properties.setTotpSecret(SECRET);

        authService = new ConfigUiAuthService(properties,
                new ConfigUiSessionStore(Duration.ofHours(24), Duration.ofHours(2)),
                new LoginThrottle(properties.getMaxFailures(), Duration.ofMinutes(15)),
                (ConfigurationFileService) null,
                clock::get);
    }

    /**
     * 一枚没用过的码，取的是下一格
     * <p>
     * 服务构造时就把当格标成用过了（重启前用过的码不能再用），当格的码根本走不到认中那步；
     * 校验窗口前后各容一格，往后取一格的码此刻照样认得出。
     */
    private String code() {
        return TotpGenerator.currentCode(SECRET, clock.get().plusSeconds(30));
    }

    @Test
    @DisplayName("对照：时钟钉住时这一枚动态码第一次登录能过")
    void firstUseInTheWindowSucceeds() {
        ConfigUiAuthService.LoginResult first = authService.login(PASSWORD.toCharArray(), code(), "192.0.2.1");

        assertTrue(first.success(), "第一次应过, " + first.message());
    }

    @Test
    @DisplayName("同一枚动态码第二次登录必须失败，且不得再签发另一把会话")
    void secondLoginWithTheSameCodeMustFail() {
        String totp = code();
        ConfigUiAuthService.LoginResult first = authService.login(PASSWORD.toCharArray(), totp, "192.0.2.1");
        assertTrue(first.success(), "台面：第一次应过");

        ConfigUiAuthService.LoginResult second = authService.login(PASSWORD.toCharArray(), totp, "192.0.2.1");

        assertFalse(second.success(),
                "同一窗口第二次登录必须失败, 实际 success=" + second.success()
                        + " firstSession=" + first.session().getId()
                        + " secondSession=" + (second.session() == null ? "null" : second.session().getId()));
    }

    @Test
    @DisplayName("对照：错口令不得把有效动态码提前消费掉")
    void wrongPasswordMustNotConsumeAValidCode() {
        String totp = code();
        ConfigUiAuthService.LoginResult wrong = authService.login("guess".toCharArray(), totp, "203.0.113.10");
        assertFalse(wrong.success(), "口令错应失败");

        ConfigUiAuthService.LoginResult right = authService.login(PASSWORD.toCharArray(), totp, "192.0.2.1");
        assertTrue(right.success(), "口令错的那一次不该烧掉这枚还没用过的码, " + right.message());
        assertNotEquals("guess", PASSWORD);
    }
}
