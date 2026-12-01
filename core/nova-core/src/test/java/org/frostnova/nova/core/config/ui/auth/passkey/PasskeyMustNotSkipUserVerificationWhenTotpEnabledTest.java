package org.frostnova.nova.core.config.ui.auth.passkey;

import com.alibaba.fastjson2.JSONObject;
import jakarta.servlet.http.Cookie;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.config.ui.ConfigUiPasskeyController;
import org.frostnova.nova.core.config.ui.ConfigUiSecurityFilter;
import org.frostnova.nova.core.config.ui.auth.ConfigUiAuthService;
import org.frostnova.nova.core.config.ui.auth.ConfigUiSessionStore;
import org.frostnova.nova.core.config.ui.auth.LoginThrottle;
import org.frostnova.nova.core.config.ui.auth.LowIterationPasswordHash;
import org.frostnova.nova.core.config.ui.auth.TotpGenerator;
import org.frostnova.nova.core.service.state.NovaStateStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 二次验证开着时，通行密钥登录不得只靠「人在场」
 * <p>
 * 口令那条路此时要动态码。通行密钥若只验 UP、不验 UV，一把只需触摸的安全钥匙
 * 就能单独登入，二次验证形同没开。
 */
@DisplayName("二次验证开启时通行密钥登录必须确认使用者身份")
class PasskeyMustNotSkipUserVerificationWhenTotpEnabledTest {
    private static final String PASSWORD = "correct horse battery staple";

    /** 这一组量的是标志位，口令只是进门的台面，哈希只迭代 1 次，见 {@link LowIterationPasswordHash} */
    private static final String PASSWORD_HASH = LowIterationPasswordHash.of(PASSWORD);

    private static final String SECRET = "JBSWY3DPEHPK3PXP";

    private static final String HOST = "localhost:7827";

    private static final String RP_ID = "localhost";

    private static final String ORIGIN = "http://localhost:7827";

    private static final String CLIENT_IP = "127.0.0.1";

    @TempDir
    Path directory;

    private ConfigUiAuthService authService;

    private ConfigUiPasskeyController controller;

    /** 登记这条路要先核密码，台面登入一次存下会话，请求一律带上它——动态码一窗一用 */
    private String sessionId;

    @BeforeEach
    void setUp() {
        NovaCoreProperties properties = new NovaCoreProperties();
        properties.getLive().setLiveDataPath(directory.resolve("data.json").toString());

        NovaCoreProperties.ConfigUi.Auth auth = properties.getConfigUi().getAuth();
        auth.setPassword(PASSWORD_HASH);
        auth.setTotp(true);
        auth.setTotpSecret(SECRET);

        PasskeyStore store = new PasskeyStore(new NovaStateStore(properties));
        authService = new ConfigUiAuthService(auth,
                new ConfigUiSessionStore(Duration.ofHours(24), Duration.ofHours(2)),
                new LoginThrottle(auth.getMaxFailures(), Duration.ofMinutes(15)), null);
        controller = new ConfigUiPasskeyController(new PasskeyService(store, authService), properties, authService);
    }

    /**
     * 一枚没用过的码，取的是下一格
     * <p>
     * 服务构造时就把当格标成用过了（重启前用过的码不能再用），当格的码根本走不到认中那步；
     * 校验窗口前后各容一格，往后取一格的码此刻照样认得出。
     */
    private String unusedCode() {
        return TotpGenerator.currentCode(SECRET, Instant.now().plusSeconds(30));
    }

    private MockHttpServletRequest request() {
        // 懒登入：setUp 里登会吃掉那一枚没用过的码，台面里那条「口令加动态码应仍能登入」再登就撞上
        if (sessionId == null) {
            sessionId = authService.login(PASSWORD.toCharArray(),
                    unusedCode(), CLIENT_IP).session().getId();
        }
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/config/api/auth/passkey");
        request.addHeader("Host", HOST);
        request.setRemoteAddr(CLIENT_IP);
        request.setCookies(new Cookie(ConfigUiSecurityFilter.SESSION_COOKIE, sessionId));
        return request;
    }

    private TestAuthenticator registered() {
        TestAuthenticator authenticator = new TestAuthenticator(TestAuthenticator.ES256);
        JSONObject body = new JSONObject();
        body.put("current", PASSWORD);
        JSONObject options = controller.registerOptions(body, request()).getBody();
        JSONObject result = controller.registerVerify(
                authenticator.register(options.getString("challenge"), ORIGIN, RP_ID, "安全钥匙", 7), request());
        assertTrue(result.getBooleanValue("success"), "台面：登记应成功, " + result.getString("message"));
        return authenticator;
    }

    private String loginChallenge() {
        JSONObject options = controller.loginOptions(request());
        assertTrue(options.getBooleanValue("success"), "台面：应能取出登录挑战, " + options.getString("message"));
        return options.getString("challenge");
    }

    @Test
    @DisplayName("台面：二次验证开着，口令路径没有动态码进不来")
    void passwordPathStillRequiresTotp() {
        assertTrue(authService.totpRequired());
        assertFalse(authService.login(PASSWORD.toCharArray(), null, "203.0.113.8").success(),
                "口令路径在二次验证开着时应要动态码");
        assertTrue(authService.login(PASSWORD.toCharArray(),
                unusedCode(), "203.0.113.9").success(),
                "口令加动态码应仍能登入");
    }

    @Test
    @DisplayName("对照：没确认人在场的断言仍应被拒")
    void stillRejectsMissingUserPresence() {
        TestAuthenticator authenticator = registered();

        ResponseEntity<JSONObject> response = controller.loginVerify(
                authenticator.assertion(loginChallenge(), ORIGIN, RP_ID, 8, 0), request());

        assertEquals(401, response.getStatusCode().value(), "标志位为 0 应拒");
        assertFalse(response.getBody().getBooleanValue("success"));
    }

    @Test
    @DisplayName("二次验证开着时，合法签名但只有人在场、没有使用者验证，必须拒")
    void mustRejectUserPresentWithoutUserVerificationWhenTotpIsOn() {
        TestAuthenticator authenticator = registered();
        assertTrue(authService.totpRequired(), "本条的前提：二次验证开着");

        ResponseEntity<JSONObject> response = controller.loginVerify(
                authenticator.assertion(loginChallenge(), ORIGIN, RP_ID, 8, TestAuthenticator.FLAG_USER_PRESENT),
                request());

        assertEquals(401, response.getStatusCode().value(),
                "UP=1 UV=0 在二次验证开着时必须拒, 实际 HTTP " + response.getStatusCode().value()
                        + " success=" + response.getBody().getBooleanValue("success"));
        assertFalse(response.getBody().getBooleanValue("success"),
                "不得签发会话: " + response.getBody());
    }

    @Test
    @DisplayName("对照：人在场且已验证使用者时，通行密钥仍应能登入")
    void userVerifiedAssertionStillLogsIn() {
        TestAuthenticator authenticator = registered();

        ResponseEntity<JSONObject> response = controller.loginVerify(
                authenticator.assertion(loginChallenge(), ORIGIN, RP_ID, 8), request());

        assertEquals(200, response.getStatusCode().value(),
                "UV=1 的合法断言应通过, 实际 " + response.getStatusCode().value()
                        + " " + response.getBody());
        assertTrue(response.getBody().getBooleanValue("success"));
    }
}
