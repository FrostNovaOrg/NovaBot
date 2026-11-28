package org.frostnova.nova.core.config.ui.auth;

import org.frostnova.nova.core.plugin.console.ConfigUiAccount;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 配置界面登录校验测试
 */
@DisplayName("配置界面登录校验")
class ConfigUiAuthServiceTest {
    private static final String PASSWORD = "correct horse battery staple";

    /**
     * 准备阶段填进配置的那份口令哈希，只迭代 1 次：这一组量的是登录判定，
     * 不是哈希多慢，见 {@link LowIterationPasswordHash}
     */
    private static final String PASSWORD_HASH = LowIterationPasswordHash.of(PASSWORD);

    private static final String IP = "1.2.3.4";

    private ConfigUiAuthService service(String password, String totpSecret) {
        return service(password, totpSecret, true);
    }

    private ConfigUiAuthService service(String password, String totpSecret, boolean totp) {
        NovaCoreProperties.ConfigUi.Auth properties = new NovaCoreProperties.ConfigUi.Auth();
        properties.setPassword(password);
        properties.setTotpSecret(totpSecret);
        properties.setTotp(totp);

        // fileService 传 null：这些用例只关心校验逻辑，不需要把哈希写回配置文件
        return new ConfigUiAuthService(properties,
                new ConfigUiSessionStore(Duration.ofHours(24), Duration.ofHours(2)),
                new LoginThrottle(properties.getMaxFailures(), Duration.ofMinutes(15)), null);
    }

    // 删掉口令又立即设回去时，统一登录的人不能继续使用原来的会话。
    @Test
    void removingPasswordImmediatelyRevokesAllOidcSessions() {
        var properties = new NovaCoreProperties.ConfigUi.Auth();
        properties.setPassword(PASSWORD_HASH);
        var sessions = new ConfigUiSessionStore(Duration.ofHours(24), Duration.ofHours(2));
        var auth = new ConfigUiAuthService(properties, sessions, new LoginThrottle(5, Duration.ofMinutes(15)), null);
        var login = new org.frostnova.nova.core.config.ui.auth.oidc.OidcClient.Login(null,
                new org.frostnova.nova.core.config.ui.auth.oidc.OidcClient.Tokens("access-secret", "id-secret", "refresh-secret", 3600L), "nonce");
        var oidc = sessions.issueForAccount(IP, Instant.now(), ConfigUiSession.Channel.OIDC, null, "admin", login);
        var second = sessions.issueForAccount(IP, Instant.now(), ConfigUiSession.Channel.OIDC, null, ConfigUiAccount.LOCAL_ID, login);
        var local = auth.issueForPassword(IP);
        auth.applyPasswordHash(null);
        auth.applyPasswordHash(PASSWORD_HASH);
        assertTrue(sessions.validate(oidc.getId(), Instant.now()).isEmpty(), "OIDC session must be revoked immediately");
        assertTrue(sessions.validate(second.getId(), Instant.now()).isEmpty());
        assertTrue(sessions.validate(local.getId(), Instant.now()).isPresent());
    }

    @Test
    @DisplayName("未配置口令时不启用登录")
    void disabledWithoutPassword() {
        assertFalse(service("", "").isEnabled(), "默认不该逼着单机用户设口令");
        assertFalse(service("   ", "").isEnabled(), "只填了空白等于没填");
    }

    @Test
    @DisplayName("配置里可以直接写明文口令")
    void acceptsPlainTextPassword() {
        ConfigUiAuthService service = service(PASSWORD, "");

        assertTrue(service.isEnabled());
        assertTrue(service.login(PASSWORD.toCharArray(), null, IP).success());
    }

    @Test
    @DisplayName("配置里也可以写哈希串")
    void acceptsHashedPassword() {
        ConfigUiAuthService service = service(PASSWORD_HASH, "");

        assertTrue(service.login(PASSWORD.toCharArray(), null, IP).success());
    }

    @Test
    @DisplayName("口令错误时登录失败")
    void rejectsWrongPassword() {
        ConfigUiAuthService service = service(PASSWORD_HASH, "");

        assertFalse(service.login("猜的".toCharArray(), null, IP).success());
    }

    @Test
    @DisplayName("登录成功签发的会话可以校验通过")
    void issuesUsableSession() {
        ConfigUiAuthService service = service(PASSWORD_HASH, "");
        ConfigUiSession session = service.login(PASSWORD.toCharArray(), null, IP).session();

        assertTrue(service.validate(session.getId()).isPresent());

        service.logout(session.getId());
        assertTrue(service.validate(session.getId()).isEmpty(), "注销后应立即失效");
    }

    @Test
    @DisplayName("启用二次验证后，口令对了但验证码不对也进不来")
    void requiresTotpWhenConfigured() {
        String secret = TotpGenerator.generateSecret();
        ConfigUiAuthService service = service(PASSWORD_HASH, secret);

        assertTrue(service.totpRequired());
        assertFalse(service.login(PASSWORD.toCharArray(), "000000", IP).success(),
                "二次验证若能被绕过，它就只是个摆设");
        assertFalse(service.login(PASSWORD.toCharArray(), null, IP).success(), "不填验证码同样不行");
    }

    @Test
    @DisplayName("口令与验证码都正确时通过")
    void acceptsValidTotp() {
        String secret = TotpGenerator.generateSecret();
        ConfigUiAuthService service = service(PASSWORD_HASH, secret);
        Instant now = Instant.now();
        // 用下一格的码：服务构造时就把当格标成用过了（重启前用过的码不能再用），
        // 当格的码根本走不到认中那步；校验窗口前后各容一格，下一格的码此刻照样认得出
        String code = TotpGenerator.generate(TotpGenerator.base32Decode(secret), now.getEpochSecond() / 30 + 1);

        assertTrue(service.login(PASSWORD.toCharArray(), code, IP).success());
    }

    @Test
    @DisplayName("口令错与验证码错的提示必须一模一样")
    void failureMessageDoesNotLeakWhichPartWasWrong() {
        String secret = TotpGenerator.generateSecret();
        ConfigUiAuthService service = service(PASSWORD_HASH, secret);
        Instant now = Instant.now();
        // 同上：取下一格，让这一枚是「口令对就登得进」的码，量的才是口令错那一半
        String code = TotpGenerator.generate(TotpGenerator.base32Decode(secret), now.getEpochSecond() / 30 + 1);

        String wrongPassword = service.login("猜的".toCharArray(), code, IP).message();
        String wrongCode = service.login(PASSWORD.toCharArray(), "000000", "5.6.7.8").message();

        assertEquals(wrongPassword, wrongCode,
                "分开提示等于告诉攻击者口令已经猜对了，二次验证就只剩六位数字要试");
    }

    @Test
    @DisplayName("设了口令却没绑验证器时，应提示去绑而不是把人拦在外面")
    void promptsForEnrollmentWhenSecretMissing() {
        ConfigUiAuthService service = service(PASSWORD_HASH, "");

        assertTrue(service.totpPending(), "默认要求二次验证，没绑就该提示");
        assertFalse(service.totpRequired(), "还没绑，登录时无从校验验证码");
        assertTrue(service.login(PASSWORD.toCharArray(), null, IP).success(),
                "没绑就不让登录的话，人根本进不到能绑定的界面里去");
    }

    @Test
    @DisplayName("绑定确认要校验验证码，通过后登录才开始要验证码")
    void enrollmentActivatesTotp() {
        ConfigUiAuthService service = service(PASSWORD_HASH, "");
        ConfigUiSession session = service.issueForPassword(IP);
        String secret = service.issuePendingSecret(session);

        assertTrue(service.verifyPending(session, "000000").isEmpty(), "验证码不对不能算绑定成功");

        String code = TotpGenerator.generate(TotpGenerator.base32Decode(secret), Instant.now().getEpochSecond() / 30);
        ConfigUiAuthService.PendingEnroll match = service.verifyPending(session, code).orElse(null);
        assertNotNull(match);
        assertEquals(secret, match.secret());

        service.activateTotp(session, match.secret(), match.step());
        assertTrue(service.totpRequired());
        assertFalse(service.totpPending(), "绑好了就不该再提示");
        assertFalse(service.login(PASSWORD.toCharArray(), null, "9.9.9.9").success(), "从此登录必须带验证码");
    }

    // pendingSecretIsStable 这一格已删去：它断言「同进程不变」，与现在的语义（每次换新、按会话存）相反；
    // 它原来想抓的那件事，由下面「先读走的那把主人绑不上」一格覆盖。

    @Test
    @DisplayName("偷得会话的人先打开绑定读走的密钥，主人之后打开绑定拿到的不是同一把")
    void stolenSessionFirstReadSecretIsNotTheMasters() {
        ConfigUiAuthService service = service(PASSWORD_HASH, "");
        ConfigUiSession shared = service.issueForPassword(IP);

        // 同一把会话（偷到 Cookie 就是同一把）先后各开一次绑定：先开的那次回包里的密钥
        // 不该在第二次回包里再出现，主人扫的是自己屏幕上那张码，绑不走别人先读走的那把
        String attackerRead = service.issuePendingSecret(shared);
        String masterSees = service.issuePendingSecret(shared);

        assertFalse(attackerRead.equals(masterSees),
                "两次打开绑定回了同一把密钥：别人先读走的那把，主人绑上之后对方也握着验证器种子");
    }

    @Test
    @DisplayName("主人刷新过页面，照先扫的那张码仍能绑定，绑上的就是那一把")
    void firstScannedCodeStillBindsAfterRefresh() {
        ConfigUiAuthService service = service(PASSWORD_HASH, "");
        ConfigUiSession session = service.issueForPassword(IP);
        String first = service.issuePendingSecret(session);
        service.issuePendingSecret(session); // 刷新页面又签了一把

        String firstCode = TotpGenerator.currentCode(first, Instant.now());
        ConfigUiAuthService.PendingEnroll match = service.verifyPending(session, firstCode).orElse(null);
        assertNotNull(match);
        assertEquals(first, match.secret(),
                "只认最新一把的话，先前那张码当场作废，而用户并不知道要重新扫");

        service.activateTotp(session, match.secret(), match.step());
        assertTrue(service.totpRequired(), "绑上的就该是先前那把");
        // 这里登的取下一格：绑定核过的那一格已经记成用过（那枚码可能正被截图拿着），
        // 拿同一枚码来登正是被堵住的那件事；本格要证的是绑上的那把之后登得进
        String later = TotpGenerator.generate(TotpGenerator.base32Decode(first), Instant.now().getEpochSecond() / 30 + 1);
        assertTrue(service.login(PASSWORD.toCharArray(), later, "9.9.9.8").success(),
                "绑上的那把之后要能登录，否则等于没绑");
    }

    @Test
    @DisplayName("同一会话连开 4 次绑定，最早那把不再认")
    void oldestPendingSecretIsEvictedAfterThree() {
        ConfigUiAuthService service = service(PASSWORD_HASH, "");
        ConfigUiSession session = service.issueForPassword(IP);
        String oldest = service.issuePendingSecret(session);
        service.issuePendingSecret(session);
        service.issuePendingSecret(session);
        String newest = service.issuePendingSecret(session);

        assertTrue(service.verifyPending(session, TotpGenerator.currentCode(oldest, Instant.now())).isEmpty(),
                "不限把数的话，别人先读走的那把一直算数，留得越久越危险");
        assertTrue(service.verifyPending(session, TotpGenerator.currentCode(newest, Instant.now())).isPresent(),
                "刚签的那把反倒要能用，不然第 4 次打开绑定就白开了");
    }

    @Test
    @DisplayName("别的会话签发的待绑密钥不认")
    void otherSessionsPendingSecretIsNotAccepted() {
        ConfigUiAuthService service = service(PASSWORD_HASH, "");
        ConfigUiSession mine = service.issueForPassword("10.0.0.1");
        ConfigUiSession theirs = service.issueForPassword("10.0.0.2");
        String mineSecret = service.issuePendingSecret(mine);
        String theirsSecret = service.issuePendingSecret(theirs);

        assertTrue(service.verifyPending(theirs, TotpGenerator.currentCode(mineSecret, Instant.now())).isEmpty(),
                "待绑密钥全进程共用的话，别人那把在自己会话里照样认中，等于互相绑得上对方的验证器");
        assertTrue(service.verifyPending(theirs, TotpGenerator.currentCode(theirsSecret, Instant.now())).isPresent(),
                "自己那把反倒要能用");
    }

    @Test
    @DisplayName("显式关掉二次验证后既不提示也不校验")
    void totpCanBeTurnedOff() {
        ConfigUiAuthService service = service(PASSWORD_HASH, "", false);

        assertFalse(service.totpPending());
        assertFalse(service.totpRequired());
        assertTrue(service.login(PASSWORD.toCharArray(), null, IP).success());
    }

    @Test
    @DisplayName("关掉二次验证时，即使配置里还留着密钥也不再校验")
    void turningOffIgnoresExistingSecret() {
        // 否则「关掉了却还要输验证码」，而验证器可能早就被删了
        ConfigUiAuthService service = service(PASSWORD_HASH, TotpGenerator.generateSecret(), false);

        assertFalse(service.totpRequired());
        assertTrue(service.login(PASSWORD.toCharArray(), null, IP).success());
    }

    @Test
    @DisplayName("运维通道签发的会话与登录得来的一样可用")
    void operatorSessionIsUsable() {
        ConfigUiAuthService service = service(PASSWORD_HASH, TotpGenerator.generateSecret());
        ConfigUiSession session = service.issueForOperator("127.0.0.1");

        assertTrue(service.validate(session.getId()).isPresent(),
                "改了口令与二次验证之后，还得有办法从服务器上进得来");
    }

    @Test
    @DisplayName("连续失败到阈值后即使口令正确也被挡在门外")
    void lockedOutAfterRepeatedFailures() {
        ConfigUiAuthService service = service(PASSWORD_HASH, "");

        for (int i = 0; i < 5; i++) {
            service.login("猜的".toCharArray(), null, IP);
        }

        ConfigUiAuthService.LoginResult result = service.login(PASSWORD.toCharArray(), null, IP);
        assertFalse(result.success(), "锁定期内不该再受理任何尝试");
        assertFalse(result.retryAfter().isZero(), "应告知还要等多久");
    }

    /**
     * 全局桶的容量，与 {@link LoginThrottle} 里的常量对齐
     */
    private static final int GLOBAL_BURST = 20;

    private LoginThrottle throttle;

    /**
     * 判据自己的时钟。<b>停着不走</b>，除非判据自己拨。
     * <p>
     * 🔴 这个东西存在的理由：全局桶按传进来的时刻线性回满，而口令校验走 PBKDF2，
     * 三次就是一两秒——那一两秒足够让桶悄悄回上半个令牌。用真实时钟的话，
     * 下面那条「三次失败扣三个令牌」就成了<b>「这台机器有多快」的函数</b>：
     * 快机器上绿，慢机器上红。停住时钟之后它量的才是它声称要量的东西。
     */
    private final java.util.concurrent.atomic.AtomicReference<Instant> now =
            new java.util.concurrent.atomic.AtomicReference<>(Instant.parse("2026-08-20T00:00:00Z"));

    /**
     * 造一个共用同一个限流器的服务，好让判据能从外面观察那个全局桶
     */
    private ConfigUiAuthService serviceSharingThrottle() {
        NovaCoreProperties.ConfigUi.Auth properties = new NovaCoreProperties.ConfigUi.Auth();
        properties.setPassword(PASSWORD_HASH);
        properties.setTotp(false);

        throttle = new LoginThrottle(properties.getMaxFailures(), Duration.ofMinutes(15));
        return new ConfigUiAuthService(properties,
                new ConfigUiSessionStore(Duration.ofHours(24), Duration.ofHours(2)), throttle, null,
                now::get);
    }

    /**
     * 把全局桶抽干，返回抽出来的令牌数
     */
    private int drainGlobal(Instant at) {
        int taken = 0;
        while (throttle.tryAcquireGlobal(at)) {
            taken++;
            if (taken > GLOBAL_BURST * 10) {
                throw new IllegalStateException("桶取不完, 说明全局速率限制根本没生效");
            }
        }
        return taken;
    }

    /**
     * 🔴 全局速率限制得真的被这条路径问到（M3）
     * <p>
     * {@link LoginThrottleTest} 证的是桶本身会拦；这条证的是<b>校验这条路真的去问了那个桶</b>。
     * 两件事分开写，是因为「桶实现得很对，但没人调它」在功能上完全看不出来——
     * 面板照样能登录，攻击者照样能猜。
     * <p>
     * 这里用的是<b>正确的口令</b>：额度用完时连对的口令也得被拒，
     * 否则这道限制就只在「猜错」时生效，而攻击者并不知道自己猜没猜对。
     */
    @Test
    @DisplayName("全局额度用尽时，口令正确也先被挡回")
    void globalRateLimitAppliesToCredentialChecks() {
        ConfigUiAuthService service = serviceSharingThrottle();

        // 先由别处（换着 IP 来的爆破）把全局额度抽干
        drainGlobal(now.get());

        ConfigUiAuthService.CredentialCheck check = service.checkCredentials(PASSWORD.toCharArray(), null, IP);

        assertEquals(ConfigUiAuthService.Verdict.BUSY, check.verdict(),
                "额度用尽时应答复瞬时的「忙」, 而不是放行, 也不是说成锁定");
        assertFalse(check.retryAfter().isZero(), "应告知稍后重试");

        // 换个说法再验一次「不是锁定」：退还一个额度后，同一把口令立刻就能过
        throttle.refundGlobal();
        assertTrue(service.checkCredentials(PASSWORD.toCharArray(), null, IP).ok(),
                "额度一回来就该放行, 不该留下任何惩罚");
    }

    /**
     * 🔴 猜错的那些尝试必须真的把额度花掉
     * <p>
     * 上一条判据只证明「桶空了会拦」。若把退还写成无条件退还，桶就永远不会空——
     * 那时上一条照样绿（判据自己把桶抽干了），而这道限制对真正的爆破<b>一次也没生效过</b>。
     * <p>
     * 用三个不同的来源地址，避开按 IP 的锁定：这条要量的是全局那个桶，不是锁定。
     */
    @Test
    @DisplayName("猜错的尝试会消耗全局额度")
    void failedChecksSpendTheGlobalBudget() {
        ConfigUiAuthService service = serviceSharingThrottle();

        // 时钟停着（见 now 字段），所以三次 PBKDF2 花掉多少真实时间都不影响读数：
        // 桶按传进来的时刻补充，而这里从头到尾都是同一刻
        for (int i = 0; i < 3; i++) {
            ConfigUiAuthService.CredentialCheck check =
                    service.checkCredentials("猜的".toCharArray(), null, "203.0.113." + i);
            assertEquals(ConfigUiAuthService.Verdict.BAD_CREDENTIALS, check.verdict());
        }

        assertEquals(GLOBAL_BURST - 3, drainGlobal(now.get()),
                "三次失败的尝试应当从全局桶里扣掉三个令牌");
    }

    @Test
    @DisplayName("专用口键是闭集：现有四项以外，同前缀下的机密键不得自动算进去")
    void dedicatedAuthKeysAreAClosedSet() throws IOException {
        Set<String> expected = Set.of(
                ConfigUiAuthService.PASSWORD_PROPERTY,
                ConfigUiAuthService.TOTP_PROPERTY,
                ConfigUiAuthService.TOTP_SECRET_PROPERTY,
                ConfigUiAuthService.OPERATOR_TOKEN_PROPERTY);

        Set<String> actual = new TreeSet<>();
        for (String name : authKeysOnTheSurface()) {
            if (ConfigUiAuthService.isDedicatedAuthKey(name)) {
                actual.add(name);
            }
        }

        assertEquals(new TreeSet<>(expected), actual,
                "专用口键变多或变少都要改这一格，不能靠名字规则自动扩");
        assertFalse(ConfigUiAuthService.isDedicatedAuthKey(
                        "novabot.core.config-ui.auth.recovery-secret"),
                "尚未列入闭集的新机密键不得自动算专用口");
    }

    @Test
    @DisplayName("🔴 改口令核对旧口令先记次再比对：次数已被并发打满的会话，再来一趟对的口令也不比对、直接注销")
    void currentPasswordChecksAreCountedBeforeVerifying() {
        ConfigUiAuthService service = service(PASSWORD_HASH, "", false);
        ConfigUiSession session = service.issueForPassword(IP);

        // 模拟同一时刻并发打进来的几趟：都已记上次数，还没比完
        for (int i = 0; i < ConfigUiAuthService.CURRENT_PASSWORD_MISSES_BEFORE_SIGN_OUT; i++) {
            session.countPasswordCheck();
        }

        ConfigUiAuthService.CurrentPasswordCheck check =
                service.checkCurrentPassword(PASSWORD.toCharArray(), session.getId(), IP);

        assertEquals(ConfigUiAuthService.CurrentPasswordVerdict.SIGNED_OUT, check.verdict(),
                "次数已满还去比对的话，并发打进来的每一趟都各猜一次，次数上限只拦得住一趟一趟来的人");
        assertTrue(service.validate(session.getId()).isEmpty(), "这把会话应当注销");
    }

    /**
     * 🔴 同一把会话并发猜旧口令：真正进到密码比对的趟数不超过上限
     * <p>
     * 计次与比对之间若没有互斥，并发打进来的每一趟都会以为自己是「第 1～5 趟」，
     * 于是一齐去比对——次数上限只拦得住一趟一趟来的人。
     * <p>
     * 「真比对次数」的插桩点：包可见的 {@code countPasswordCheck} 覆写，
     * 当它返回的 n ≤ {@link ConfigUiAuthService#CURRENT_PASSWORD_MISSES_BEFORE_SIGN_OUT} 时记一笔。
     * 那正是 {@code PasswordHash.verify} 之前的那一道闸（先记次、超次不比对），过了闸就一定进比对；
     * 回包判定里分不出「第 5 趟比完才登出」与「超次根本没比」，所以只能在这里数。
     * <p>
     * 计次的互斥另用<b>锁排除</b>钉死：持有会话监视器时，并发的一趟必须进不去。
     * 只靠风暴里撞 {@code ++} 的丢更新是撞不出来的——一句 {@code ++} 的窗口太短，
     * 缓存一致性常常把它串行成看不出竞态的假绿，去掉互斥后本格照样绿、等于什么都没量。
     * <p>
     * 风暴期间 {@link ProbeStore} 不摘 probe，否则前几趟一注销，后面的全成 NO_SESSION，
     * 根本走不到计次那一步。
     * <p>
     * 口令哈希编成 1 迭代的 {@code pbkdf2$1$…}：格式合法（盐 16 字节、密钥 32 字节）
     * 但比对瞬间完成且任何口令都对不上，免得 32 趟 PBKDF2 把判据拖成秒级——
     * 那会把「这台机器有多快」量进来。
     */
    @Test
    @DisplayName("🔴 同一把会话并发猜旧口令：真正进到比对的趟数不超过上限，其余回登出类结果")
    void concurrentWrongGuessesDoNotExceedTheCompareBudget() throws Exception {
        final int n = 32;
        final int guessesEach = 100;
        final int rounds = 4;
        final int total = n * guessesEach;
        ProbeStore store = new ProbeStore();
        ConfigUiAuthService service = serviceWithCheapHashAndStore(store);

        // 锁排除：会话监视器握在手上时，另一趟计次必须进不去。
        // 进得来就说明计次那一句没有互斥——下面的风暴里人海会把次数上限冲开。
        {
            CountingSession locked = new CountingSession("probe-lock");
            store.putProbe(locked);
            AtomicReference<ConfigUiAuthService.CurrentPasswordCheck> done = new AtomicReference<>();
            Thread intruder = new Thread(() ->
                    done.set(service.checkCurrentPassword("猜的".toCharArray(), locked.getId(), IP)));
            synchronized (locked) {
                intruder.start();
                intruder.join(300);
                assertNull(done.get(),
                        "持有会话监视器时，并发的一趟还进得来：计次与比对之间没有互斥，人海能把次数上限冲开");
            }
            intruder.join(5000);
            assertNotNull(done.get(), "放掉会话监视器之后那一趟应当完成");
        }

        for (int round = 0; round < rounds; round++) {
            CountingSession session = new CountingSession("probe-" + round);
            store.putProbe(session);

            CyclicBarrier gate = new CyclicBarrier(n);
            ExecutorService pool = Executors.newFixedThreadPool(n);
            try {
                List<Future<int[]>> futures = new ArrayList<>(n);
                for (int i = 0; i < n; i++) {
                    futures.add(pool.submit(() -> {
                        gate.await();
                        int mismatch = 0;
                        int signOutClass = 0;
                        for (int g = 0; g < guessesEach; g++) {
                            ConfigUiAuthService.CurrentPasswordVerdict verdict =
                                    service.checkCurrentPassword("猜的".toCharArray(), session.getId(), IP)
                                            .verdict();
                            if (verdict == ConfigUiAuthService.CurrentPasswordVerdict.SIGNED_OUT
                                    || verdict == ConfigUiAuthService.CurrentPasswordVerdict.NO_SESSION) {
                                signOutClass++;
                            } else {
                                // 阴性对照：错口令绝不该 MATCH；MISSING 也不该——这一趟是带着口令打进来的
                                assertEquals(ConfigUiAuthService.CurrentPasswordVerdict.MISMATCH, verdict,
                                        "错口令不该回 " + verdict);
                                mismatch++;
                            }
                        }
                        return new int[] {mismatch, signOutClass};
                    }));
                }

                int mismatch = 0;
                int signOutClass = 0;
                for (Future<int[]> future : futures) {
                    int[] local = future.get(60, TimeUnit.SECONDS);
                    mismatch += local[0];
                    signOutClass += local[1];
                }
                assertEquals(total, mismatch + signOutClass,
                        "第 " + (round + 1) + " 轮每趟都要有回值");

                int compared = session.compared.get();
                // 阳性对照：一趟都没进比对的话，插桩点空转，这条判据什么也没量
                assertTrue(compared >= 1,
                        "第 " + (round + 1) + " 轮一趟都没进比对");
                assertTrue(compared <= ConfigUiAuthService.CURRENT_PASSWORD_MISSES_BEFORE_SIGN_OUT,
                        "第 " + (round + 1) + " 轮真正进到比对的有 " + compared + " 趟，超过上限 "
                                + ConfigUiAuthService.CURRENT_PASSWORD_MISSES_BEFORE_SIGN_OUT
                                + "（共 " + total + " 趟错口令）：计次与比对之间没有互斥，并发猜口令能各猜一次");
                assertTrue(signOutClass >= total - compared,
                        "第 " + (round + 1) + " 轮没进比对的那几趟必须回登出类结果，实为登出类 "
                                + signOutClass + "／共 " + total + " 趟、进比对 " + compared + " 趟");
            } finally {
                pool.shutdownNow();
            }
        }
    }

    /**
     * 1 迭代的 pbkdf2 编码串：格式合法，比对瞬间完成且任何口令都对不上
     */
    private static String cheapWrongHash() {
        Base64.Encoder encoder = Base64.getEncoder().withoutPadding();
        return "pbkdf2$1$" + encoder.encodeToString(new byte[16]) + "$" + encoder.encodeToString(new byte[32]);
    }

    private ConfigUiAuthService serviceWithCheapHashAndStore(ProbeStore store) {
        NovaCoreProperties.ConfigUi.Auth properties = new NovaCoreProperties.ConfigUi.Auth();
        properties.setPassword(cheapWrongHash());
        properties.setTotp(false);
        return new ConfigUiAuthService(properties, store,
                new LoginThrottle(properties.getMaxFailures(), Duration.ofMinutes(15)), null);
    }

    /**
     * 插桩点：包可见的 {@code countPasswordCheck}，返回值 n ≤ 5 就是「即将进比对」的那一趟
     * <p>
     * 刻意不加 {@code synchronized}：所验的失效正是产品码那一份 {@code synchronized} 被拿掉，
     * 若这里再加一把锁，拿掉之后计数仍然串行，本格会假绿。
     */
    private static final class CountingSession extends ConfigUiSession {
        final AtomicInteger compared = new AtomicInteger();

        CountingSession(String id) {
            super(id, "csrf-" + id,
                    Instant.parse("2026-08-20T00:00:00Z"),
                    Instant.parse("2099-01-01T00:00:00Z"),
                    "1.2.3.4", Channel.PASSWORD, null);
        }

        @Override
        int countPasswordCheck() {
            int n = super.countPasswordCheck();
            if (n <= ConfigUiAuthService.CURRENT_PASSWORD_MISSES_BEFORE_SIGN_OUT) {
                compared.incrementAndGet();
            }
            return n;
        }
    }

    /**
     * 让 {@link CountingSession} 坐进会话表：不往产品码那张私有表里塞，只在查找处接一手
     */
    private static final class ProbeStore extends ConfigUiSessionStore {
        private final Map<String, ConfigUiSession> probes = new ConcurrentHashMap<>();

        ProbeStore() {
            super(Duration.ofHours(24), Duration.ofHours(2));
        }

        void putProbe(ConfigUiSession session) {
            probes.put(session.getId(), session);
        }

        @Override
        public Optional<ConfigUiSession> validate(String id, Instant now) {
            ConfigUiSession probe = probes.get(id);
            if (probe != null) {
                probe.touch(now);
                return Optional.of(probe);
            }
            return super.validate(id, now);
        }

        @Override
        public void revoke(String id) {
            // 刻意不摘 probe：风暴里前几趟就会触发注销，摘掉之后其余全成 NO_SESSION、
            // 再也走不到计次，本格就只剩前几趟可量。计次的互斥是本格要量的事，注销是它的后果。
            super.revoke(id);
        }
    }

    @Test
    @DisplayName("🔴 收明文密码的公开方法是闭集：每一个都计次，不留只比对不计次的口")
    void publicMethodsTakingAPlainPasswordAreAClosedSet() {
        Set<String> actual = new TreeSet<>();
        for (Method method : ConfigUiAuthService.class.getMethods()) {
            if (Arrays.asList(method.getParameterTypes()).contains(char[].class)) {
                actual.add(method.getName());
            }
        }

        // login 与 checkCredentials 记进按来源的失败计数，checkCurrentPassword 按会话计连错次数
        assertEquals(new TreeSet<>(Set.of("checkCredentials", "checkCurrentPassword", "login")), actual,
                "多出来的口若只比对不计次，偷到会话的人拿它能一直猜到中；新加一个先说清它怎么计次，再改这一格");
    }

    private static Set<String> authKeysOnTheSurface() throws IOException {
        String content;
        try (InputStream in = new ClassPathResource("configuration-baseline/config-keys.txt")
                .getInputStream()) {
            content = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }

        Set<String> keys = new LinkedHashSet<>();
        for (String line : content.split("\n")) {
            if (line.isEmpty()) {
                continue;
            }
            String name = line.split("\\|")[0];
            if (name.startsWith("novabot.core.config-ui.auth.")) {
                keys.add(name);
            }
        }
        return keys;
    }
}
