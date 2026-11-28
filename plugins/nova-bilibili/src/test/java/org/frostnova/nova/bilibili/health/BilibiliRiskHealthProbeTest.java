package org.frostnova.nova.bilibili.health;

import org.frostnova.nova.core.plugin.health.HealthStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 风控与静默降级探针测试
 * <p>
 * 阈值是产品侧给定的触发条件（例如「412 ≥3 次/7 天就要重新评估浏览器方案」），
 * 所以这里逐条钉住：差一次不告警、够数就告警。改阈值必须同时改这些断言。
 */
@DisplayName("风控与静默降级探针")
class BilibiliRiskHealthProbeTest {
    private BilibiliRiskMetrics metrics;

    private BilibiliRiskHealthProbe probe;

    @BeforeEach
    void setUp() {
        metrics = new BilibiliRiskMetrics();
        probe = new BilibiliRiskHealthProbe(metrics);
    }

    private void record(BilibiliRiskMetrics.Kind kind, int times) {
        for (int i = 0; i < times; i++) {
            metrics.record(kind, "测试桩");
        }
    }

    @Test
    @DisplayName("什么都没发生时为正常，且把各项计数显示出来")
    void okWhenQuiet() {
        HealthStatus status = probe.check();

        assertEquals(HealthStatus.Level.OK, status.level());
        assertTrue(status.summary().contains("412"), "正常时也要显示计数，否则平时无从判断趋势");
        assertTrue(status.summary().contains("快照缺失"));
    }

    @Test
    @DisplayName("412 达到 3 次/7 天才告警，2 次不告警")
    void alertsOn412Threshold() {
        record(BilibiliRiskMetrics.Kind.HTTP_412, 2);
        assertEquals(HealthStatus.Level.OK, probe.check().level(), "2 次未到阈值");

        record(BilibiliRiskMetrics.Kind.HTTP_412, 1);
        HealthStatus status = probe.check();
        assertEquals(HealthStatus.Level.DEGRADED, status.level());
        assertTrue(status.summary().contains("412"));
        assertTrue(status.advice().contains("浏览器"), "建议里要点明这是重新评估浏览器方案的触发条件");
    }

    @Test
    @DisplayName("-352 达到 5 次/小时才告警")
    void alertsOn352Threshold() {
        record(BilibiliRiskMetrics.Kind.CODE_352, 4);
        assertEquals(HealthStatus.Level.OK, probe.check().level());

        record(BilibiliRiskMetrics.Kind.CODE_352, 1);
        assertEquals(HealthStatus.Level.DEGRADED, probe.check().level());
    }

    @Test
    @DisplayName("出现任何一次风控质询即告警")
    void alertsOnAnyChallenge() {
        record(BilibiliRiskMetrics.Kind.GAIA, 1);

        HealthStatus status = probe.check();
        assertEquals(HealthStatus.Level.DEGRADED, status.level());
        assertTrue(status.advice().contains("不要自行尝试绕过"), "建议里要写明红线");
    }

    @Test
    @DisplayName("出现任何一次开播快照项缺失即告警")
    void alertsOnAnySnapshotMiss() {
        metrics.record(BilibiliRiskMetrics.Kind.SNAPSHOT_MISSING, "某主播 开播快照应记 3 项、实记 2 项，缺 大航海");

        HealthStatus status = probe.check();
        assertEquals(HealthStatus.Level.DEGRADED, status.level());
        assertTrue(status.summary().contains("快照项缺失"));
        assertTrue(status.advice().contains("卡片直接消失"),
                "必须说明表现形态：按「数值变 0」去找永远找不到");
        assertTrue(status.advice().contains("大航海"), "要带上最近一次缺了哪项");
    }

    @Test
    @DisplayName("1006 单次不告警，成串才告警")
    void alertsOnDisconnectStorm() {
        record(BilibiliRiskMetrics.Kind.DISCONNECT_1006, 9);
        assertEquals(HealthStatus.Level.OK, probe.check().level(), "偶发抖动不该打扰人");

        record(BilibiliRiskMetrics.Kind.DISCONNECT_1006, 1);
        assertEquals(HealthStatus.Level.DEGRADED, probe.check().level());
    }

    @Test
    @DisplayName("多项同时异常时逐条列出")
    void reportsAllProblems() {
        record(BilibiliRiskMetrics.Kind.HTTP_412, 3);
        record(BilibiliRiskMetrics.Kind.GAIA, 1);

        HealthStatus status = probe.check();
        assertTrue(status.summary().contains("412"));
        assertTrue(status.summary().contains("质询"));
    }

    @Test
    @DisplayName("窗口之外的记录不计入")
    void windowExcludesOldEvents() {
        record(BilibiliRiskMetrics.Kind.CODE_352, 5);

        assertEquals(5, metrics.count(BilibiliRiskMetrics.Kind.CODE_352, Duration.ofHours(1)));
        assertEquals(0, metrics.count(BilibiliRiskMetrics.Kind.CODE_352, Duration.ZERO),
                "零长窗口内不应有任何记录");
    }

    @Test
    @DisplayName("从未发生过的事件没有最近发生时刻")
    void noLastWhenNeverHappened() {
        assertFalse(metrics.last(BilibiliRiskMetrics.Kind.HTTP_412).isPresent());

        metrics.record(BilibiliRiskMetrics.Kind.HTTP_412, "x");
        assertTrue(metrics.last(BilibiliRiskMetrics.Kind.HTTP_412).isPresent());
    }

    @Test
    @DisplayName("UNKNOWN_OP 一条即 degraded；UNKNOWN_CMD 只进 summary 不降档")
    void unknownOpDegradesUnknownCmdStaysOk() {
        java.util.List<String> reds = new java.util.ArrayList<>();

        try {
            metrics.record(BilibiliRiskMetrics.Kind.UNKNOWN_OP, "op=9");
            HealthStatus status = probe.check();
            assertEquals(HealthStatus.Level.DEGRADED, status.level(), "未知操作码一条即应降档");
            assertTrue(status.summary().contains("未知操作码"), "summary 应写未知操作码，实际: " + status.summary());
            assertTrue(status.summary().contains("op=9"), "summary 应带 op=N，实际: " + status.summary());
            assertTrue(status.summary().contains("op=9（最近 "), "摘要应含 op=…（最近 ，实际: " + status.summary());
            assertFalse(status.summary().contains("首见"), "不得写首见，实际: " + status.summary());
            assertTrue(status.advice().contains("更新") && status.advice().contains("日志"),
                    "advice 仍要告诉使用者接下来该做什么（更新版本、看日志），实际: " + status.advice());
        } catch (AssertionError e) {
            reds.add("① " + e.getMessage());
        }

        try {
            BilibiliRiskMetrics cmdOnly = new BilibiliRiskMetrics();
            BilibiliRiskHealthProbe cmdProbe = new BilibiliRiskHealthProbe(cmdOnly);
            cmdOnly.record(BilibiliRiskMetrics.Kind.UNKNOWN_CMD, "FOO count=1 unique=1");
            HealthStatus status = cmdProbe.check();
            assertEquals(HealthStatus.Level.OK, status.level(), "未知消息类型不得降档");
            assertTrue(status.summary().contains("未知消息类型"), "summary 应含未知消息类型，实际: " + status.summary());
            assertTrue(status.summary().contains("FOO"), "summary 应含最近 cmd 名，实际: " + status.summary());
        } catch (AssertionError e) {
            reds.add("② " + e.getMessage());
        }

        try {
            BilibiliRiskMetrics many = new BilibiliRiskMetrics();
            BilibiliRiskHealthProbe manyProbe = new BilibiliRiskHealthProbe(many);
            for (int i = 0; i < 20; i++) {
                many.record(BilibiliRiskMetrics.Kind.UNKNOWN_CMD, "BAR count=" + (i + 1) + " unique=1");
            }
            assertEquals(HealthStatus.Level.OK, manyProbe.check().level(),
                    "未知消息类型记多次仍不得降档");
        } catch (AssertionError e) {
            reds.add("③ " + e.getMessage());
        }

        assertTrue(reds.isEmpty(), () -> "三问中 " + reds.size() + " 问红: " + String.join("; ", reds));
    }

    @Test
    @DisplayName("UNKNOWN_VER 一条即 degraded；解析失败/缺字段/接口缺 data 只进 summary 不降档")
    void unknownVerDegradesSilentLossStaysSummary() {
        java.util.List<String> reds = new java.util.ArrayList<>();

        try {
            BilibiliRiskMetrics verOnly = new BilibiliRiskMetrics();
            BilibiliRiskHealthProbe verProbe = new BilibiliRiskHealthProbe(verOnly);
            verOnly.record(BilibiliRiskMetrics.Kind.UNKNOWN_VER, "ver=5");
            HealthStatus status = verProbe.check();
            assertEquals(HealthStatus.Level.DEGRADED, status.level(), "未知协议版本一条即应降档");
            assertTrue(status.summary().contains("未知协议版本"), "summary 应写未知协议版本，实际: " + status.summary());
            assertTrue(status.summary().contains("ver=5"), "summary 应带 ver=N，实际: " + status.summary());
            assertTrue(status.summary().contains("ver=5（最近 "), "摘要应含 ver=5（最近 ，实际: " + status.summary());
            assertFalse(status.summary().contains("首见"), "不得写首见，实际: " + status.summary());
        } catch (AssertionError e) {
            reds.add("① " + e.getMessage());
        }

        try {
            BilibiliRiskMetrics silent = new BilibiliRiskMetrics();
            BilibiliRiskHealthProbe silentProbe = new BilibiliRiskHealthProbe(silent);
            silent.record(BilibiliRiskMetrics.Kind.PARSE_FAILURE, "LIVE count=1 unique=2");
            silent.record(BilibiliRiskMetrics.Kind.FIELD_MISSING, "DANMU_MSG:info<16 count=1 unique=3");
            silent.record(BilibiliRiskMetrics.Kind.API_DATA_MISSING,
                    "https://api.example.com/x count=1 unique=4");
            HealthStatus status = silentProbe.check();
            assertEquals(HealthStatus.Level.OK, status.level(), "三类静默损失只进 summary，不得降档");
            assertTrue(status.summary().contains("解析失败 1 次"), "应写解析失败次数，实际: " + status.summary());
            assertTrue(status.summary().contains("缺字段 1 次"), "应写缺字段次数，实际: " + status.summary());
            assertTrue(status.summary().contains("接口缺 data 1 次"), "应写缺 data 次数，实际: " + status.summary());
            assertTrue(status.summary().contains("样本 LIVE"), "应带解析失败样本的 cmd，实际: " + status.summary());
        } catch (AssertionError e) {
            reds.add("② " + e.getMessage());
        }

        try {
            HealthStatus quiet = probe.check();
            assertFalse(quiet.summary().contains("解析失败"), "没发生就不该出现这行，实际: " + quiet.summary());
            assertFalse(quiet.summary().contains("缺字段"), "没发生就不该出现这行，实际: " + quiet.summary());
            assertFalse(quiet.summary().contains("接口缺 data"), "没发生就不该出现这行，实际: " + quiet.summary());
        } catch (AssertionError e) {
            reds.add("③ " + e.getMessage());
        }

        assertTrue(reds.isEmpty(), () -> "三问中 " + reds.size() + " 问红: " + String.join("; ", reds));
    }

    @Test
    @DisplayName("UNKNOWN_FIELD 只进摘要不降档：写次数与样本名，平静时这一行不出现")
    void unknownFieldStaysInSummary() {
        java.util.List<String> reds = new java.util.ArrayList<>();

        try {
            // 出现新字段不等于坏了：它说明平台在报文里放了我们不认识的东西，
            // 取值一切照常。降档会让首页天天黄着，而真正的降级信号就此贬值
            metrics.record(BilibiliRiskMetrics.Kind.UNKNOWN_FIELD,
                    "INTERACT_WORD_V2:99 count=1 unique=2 at=2026-09-08T09:00:00Z");
            HealthStatus status = probe.check();

            assertEquals(HealthStatus.Level.OK, status.level(), "未知字段不得降档");
            assertTrue(status.summary().contains(
                            "未知字段：协议 pb 字段号／接口顶层键／枚举取值（detail 形：报文类型:字段号｜端点:键｜CMD:键=值） 1 次"),
                    "summary 应写未知字段次数，实际: " + status.summary());
            assertTrue(status.summary().contains("样本 INTERACT_WORD_V2:99"),
                    "summary 应带样本字段号，实际: " + status.summary());
        } catch (AssertionError e) {
            reds.add("① " + e.getMessage());
        }

        try {
            HealthStatus quiet = new BilibiliRiskHealthProbe(new BilibiliRiskMetrics()).check();
            assertFalse(quiet.summary().contains("未知字段"), "没发生就不该出现这行，实际: " + quiet.summary());
        } catch (AssertionError e) {
            reds.add("② " + e.getMessage());
        }

        assertTrue(reds.isEmpty(), () -> "两问中 " + reds.size() + " 问红: " + String.join("; ", reds));
    }

    @Test
    @DisplayName("获取登录账号失败有次数时单起一行：写近 24h 次数与样本名，不改档、不出解析失败行，溢出段写这一类的名，行序在解析失败之后、缺字段之前")
    void loginUidFailureLineShowsDayCountAndSample() {
        java.util.List<String> reds = new java.util.ArrayList<>();

        metrics.record(BilibiliRiskMetrics.Kind.LOGIN_UID_FAILURE, "MY_INFO_API:exception:RequestFailedException");
        metrics.record(BilibiliRiskMetrics.Kind.LOGIN_UID_FAILURE, null);
        metrics.record(BilibiliRiskMetrics.Kind.LOGIN_UID_FAILURE, null);
        HealthStatus status = probe.check();

        try {
            assertTrue(status.summary().contains("，近 24h 获取登录账号失败 3 次（样本 MY_INFO_API:exception:RequestFailedException）"),
                    "应写获取登录账号失败的近 24h 次数与样本名，实际: " + status.summary());
        } catch (AssertionError e) {
            reds.add("① " + e.getMessage());
        }

        try {
            // 与其余静默行同档：只进摘要，不降档
            assertEquals(HealthStatus.Level.OK, status.level(), "获取登录账号失败不得降档");
            assertFalse(status.summary().contains("解析失败"), "不得出解析失败那一行，实际: " + status.summary());
        } catch (AssertionError e) {
            reds.add("② " + e.getMessage());
        }

        try {
            BilibiliRiskMetrics spilled = new BilibiliRiskMetrics();
            for (int i = 0; i < BilibiliRiskMetrics.MAX_PER_KIND + 1; i++) {
                spilled.record(BilibiliRiskMetrics.Kind.LOGIN_UID_FAILURE, null);
            }
            String summary = new BilibiliRiskHealthProbe(spilled).check().summary();
            assertTrue(summary.contains("被挤掉 获取登录账号失败 1 条"),
                    "溢出段要写明是获取登录账号失败被挤掉，实际: " + summary);
        } catch (AssertionError e) {
            reds.add("③ " + e.getMessage());
        }

        try {
            // 行序由摘要的拼接次序定，与记录先后无关，所以这里故意倒着记：
            // 三类同时有数时三段须相连，获取登录账号失败夹在解析失败与缺字段之间
            BilibiliRiskMetrics ordered = new BilibiliRiskMetrics();
            ordered.record(BilibiliRiskMetrics.Kind.FIELD_MISSING, "DANMU_MSG:info<16 count=1 unique=1");
            ordered.record(BilibiliRiskMetrics.Kind.LOGIN_UID_FAILURE, "MY_INFO_API:exception:RequestFailedException");
            ordered.record(BilibiliRiskMetrics.Kind.PARSE_FAILURE, "LIVE count=1 unique=1");
            String summary = new BilibiliRiskHealthProbe(ordered).check().summary();
            assertTrue(summary.contains("，近 24h 解析失败 1 次（样本 LIVE）"
                            + "，近 24h 获取登录账号失败 1 次（样本 MY_INFO_API:exception:RequestFailedException）"
                            + "，近 24h 缺字段 1 次（样本 DANMU_MSG:info<16）"),
                    "获取登录账号失败这一行应紧跟解析失败、排在缺字段之前，实际: " + summary);
        } catch (AssertionError e) {
            reds.add("④ " + e.getMessage());
        }

        assertTrue(reds.isEmpty(), () -> "四问中 " + reds.size() + " 问红: " + String.join("; ", reds));
    }

    @Test
    @DisplayName("获取登录账号失败为 0 时这一行不出：平静时不出，只有解析失败时也不出")
    void loginUidFailureLineAbsentWhenZero() {
        java.util.List<String> reds = new java.util.ArrayList<>();

        try {
            String quiet = probe.check().summary();
            assertFalse(quiet.contains("获取登录账号失败"), "平静时不该出这一行，实际: " + quiet);
        } catch (AssertionError e) {
            reds.add("① " + e.getMessage());
        }

        try {
            metrics.record(BilibiliRiskMetrics.Kind.PARSE_FAILURE, "LIVE count=1 unique=1");
            String summary = probe.check().summary();
            assertTrue(summary.contains("解析失败 1 次"), "解析失败照旧出行，实际: " + summary);
            assertFalse(summary.contains("获取登录账号失败"), "只有解析失败时不该出这一行，实际: " + summary);
        } catch (AssertionError e) {
            reds.add("② " + e.getMessage());
        }

        assertTrue(reds.isEmpty(), () -> "两问中 " + reds.size() + " 问红: " + String.join("; ", reds));
    }

    /**
     * 平静时的摘要原文
     * <p>
     * 溢出段是「有才出」的：一类都没顶到上限时，这一行必须与加这一段之前<b>逐字相同</b>。
     * 只断言「不含溢出字样」的话，把摘要改成别的样子也照样绿。
     */
    private static final String QUIET_SUMMARY =
            "412 0 次/7 天，-352 0 次/时，-509 0 次/时，-401 0 次/日，质询 0 次/日，快照缺失 0 次/日，1006 0 次/时（0 次/日）";

    @Test
    @DisplayName("计数上限溢出：全 0 时摘要逐字不变，任一类溢出才多一段且不改档")
    void overflowAppendsOneSegmentOnlyWhenNonZero() {
        java.util.List<String> reds = new java.util.ArrayList<>();

        try {
            assertEquals(QUIET_SUMMARY, probe.check().summary(), "没有一类溢出时摘要不得改动");
        } catch (AssertionError e) {
            reds.add("① " + e.getMessage());
        }

        try {
            BilibiliRiskMetrics spilled = new BilibiliRiskMetrics();
            BilibiliRiskHealthProbe spilledProbe = new BilibiliRiskHealthProbe(spilled);
            // 未知消息类型本身不改档，溢出段也不该改档：它说的是「读数封顶了」，不是「坏了」
            for (int i = 0; i < 2010; i++) {
                spilled.record(BilibiliRiskMetrics.Kind.UNKNOWN_CMD, null);
            }
            HealthStatus status = spilledProbe.check();

            assertEquals(HealthStatus.Level.OK, status.level(), "溢出不得改档");
            assertTrue(status.summary().contains("未知消息类型 10 条"),
                    "溢出段要写明是哪一类被挤掉了几条，实际: " + status.summary());
        } catch (AssertionError e) {
            reds.add("② " + e.getMessage());
        }

        assertTrue(reds.isEmpty(), () -> "两问中 " + reds.size() + " 问红: " + String.join("; ", reds));
    }

    @Test
    @DisplayName("六类静默行报近 24h 真次数与样本名，不报 unique 种数")
    void sixSilentLinesReportDayCountAndSample() {
        java.util.List<String> reds = new java.util.ArrayList<>();

        try {
            BilibiliRiskMetrics m = new BilibiliRiskMetrics();
            BilibiliRiskHealthProbe p = new BilibiliRiskHealthProbe(m);
            m.record(BilibiliRiskMetrics.Kind.UNKNOWN_CMD, "SAMPLE count=1 unique=7");
            for (int i = 0; i < 24; i++) {
                m.record(BilibiliRiskMetrics.Kind.UNKNOWN_CMD, null);
            }
            String summary = p.check().summary();
            assertTrue(summary.contains("近 24h 未知消息类型 25 次（样本 SAMPLE）"),
                    "未知消息类型应报 25 次与样本名，实际: " + summary);
            assertFalse(summary.contains(" 7 种"), "不得报 unique 种数，实际: " + summary);
        } catch (AssertionError e) {
            reds.add("UNKNOWN_CMD " + e.getMessage());
        }

        try {
            BilibiliRiskMetrics m = new BilibiliRiskMetrics();
            BilibiliRiskHealthProbe p = new BilibiliRiskHealthProbe(m);
            m.record(BilibiliRiskMetrics.Kind.PARSE_FAILURE, "SAMPLE count=1 unique=7");
            for (int i = 0; i < 24; i++) {
                m.record(BilibiliRiskMetrics.Kind.PARSE_FAILURE, null);
            }
            String summary = p.check().summary();
            assertTrue(summary.contains("近 24h 解析失败 25 次（样本 SAMPLE）"),
                    "解析失败应报 25 次与样本名，实际: " + summary);
            assertFalse(summary.contains(" 7 类"), "不得报 unique 类数，实际: " + summary);
        } catch (AssertionError e) {
            reds.add("PARSE_FAILURE " + e.getMessage());
        }

        try {
            BilibiliRiskMetrics m = new BilibiliRiskMetrics();
            BilibiliRiskHealthProbe p = new BilibiliRiskHealthProbe(m);
            m.record(BilibiliRiskMetrics.Kind.FIELD_MISSING, "SAMPLE count=1 unique=7");
            for (int i = 0; i < 24; i++) {
                m.record(BilibiliRiskMetrics.Kind.FIELD_MISSING, null);
            }
            String summary = p.check().summary();
            assertTrue(summary.contains("近 24h 缺字段 25 次（样本 SAMPLE）"),
                    "缺字段应报 25 次与样本名，实际: " + summary);
            assertFalse(summary.contains(" 7 类"), "不得报 unique 类数，实际: " + summary);
        } catch (AssertionError e) {
            reds.add("FIELD_MISSING " + e.getMessage());
        }

        try {
            BilibiliRiskMetrics m = new BilibiliRiskMetrics();
            BilibiliRiskHealthProbe p = new BilibiliRiskHealthProbe(m);
            m.record(BilibiliRiskMetrics.Kind.API_DATA_MISSING, "SAMPLE count=1 unique=7");
            for (int i = 0; i < 24; i++) {
                m.record(BilibiliRiskMetrics.Kind.API_DATA_MISSING, null);
            }
            String summary = p.check().summary();
            assertTrue(summary.contains("近 24h 接口缺 data 25 次（样本 SAMPLE）"),
                    "接口缺 data 应报 25 次与样本名，实际: " + summary);
            assertFalse(summary.contains(" 7 个端点"), "不得报 unique 端点数，实际: " + summary);
        } catch (AssertionError e) {
            reds.add("API_DATA_MISSING " + e.getMessage());
        }

        try {
            BilibiliRiskMetrics m = new BilibiliRiskMetrics();
            BilibiliRiskHealthProbe p = new BilibiliRiskHealthProbe(m);
            m.record(BilibiliRiskMetrics.Kind.PACKET_CORRUPT, "SAMPLE count=1 unique=7");
            for (int i = 0; i < 24; i++) {
                m.record(BilibiliRiskMetrics.Kind.PACKET_CORRUPT, null);
            }
            String summary = p.check().summary();
            assertTrue(summary.contains("近 24h 数据包异常 25 次（样本 SAMPLE）"),
                    "数据包异常应报 25 次与样本名，实际: " + summary);
            assertFalse(summary.contains(" 7 类"), "不得报 unique 类数，实际: " + summary);
        } catch (AssertionError e) {
            reds.add("PACKET_CORRUPT " + e.getMessage());
        }

        try {
            BilibiliRiskMetrics m = new BilibiliRiskMetrics();
            BilibiliRiskHealthProbe p = new BilibiliRiskHealthProbe(m);
            m.record(BilibiliRiskMetrics.Kind.UNKNOWN_FIELD, "SAMPLE count=1 unique=7");
            for (int i = 0; i < 24; i++) {
                m.record(BilibiliRiskMetrics.Kind.UNKNOWN_FIELD, null);
            }
            String summary = p.check().summary();
            assertTrue(summary.contains("近 24h 未知字段：协议 pb 字段号／接口顶层键／枚举取值（detail 形：报文类型:字段号｜端点:键｜CMD:键=值） 25 次（样本 SAMPLE）"),
                    "未知字段应报 25 次与样本名，实际: " + summary);
            assertFalse(summary.contains(" 7 个"), "不得报 unique 个数，实际: " + summary);
        } catch (AssertionError e) {
            reds.add("UNKNOWN_FIELD " + e.getMessage());
        }

        assertTrue(reds.isEmpty(), () -> reds.size() + " 问红: " + String.join("; ", reds));
    }

    @Test
    @DisplayName("近 24h 读数到顶写至少 N 次，溢出段标启动以来")
    void dayCountAtCapWritesAtLeastAndOverflowMarksSinceStart() {
        java.util.List<String> reds = new java.util.ArrayList<>();
        java.util.List<String> seen = new java.util.ArrayList<>();

        BilibiliRiskMetrics m1 = new BilibiliRiskMetrics();
        for (int i = 0; i < 2010; i++) {
            m1.record(BilibiliRiskMetrics.Kind.UNKNOWN_CMD, null);
        }
        for (int i = 0; i < 2000; i++) {
            m1.record(BilibiliRiskMetrics.Kind.PARSE_FAILURE, null);
        }
        String s1 = new BilibiliRiskHealthProbe(m1).check().summary();

        BilibiliRiskMetrics m2 = new BilibiliRiskMetrics();
        for (int i = 0; i < 1999; i++) {
            m2.record(BilibiliRiskMetrics.Kind.UNKNOWN_CMD, null);
        }
        String s2 = new BilibiliRiskHealthProbe(m2).check().summary();

        try {
            assertTrue(s1.contains("启动以来因超出每类保留上限被挤掉 未知消息类型 10 条"),
                    "溢出段应标启动以来并写出被挤掉的类与条数，实际: " + s1);
            seen.add("①绿");
        } catch (AssertionError e) {
            reds.add("① " + e.getMessage());
            seen.add("①红");
        }

        try {
            assertFalse(s1.contains("真实次数还要加上"), "不得把启动以来溢出数加到窗口读数上，实际: " + s1);
            assertFalse(s1.contains("计数已顶到保留上限"), "溢出段不得写已顶到保留上限，实际: " + s1);
            seen.add("②绿");
        } catch (AssertionError e) {
            reds.add("② " + e.getMessage());
            seen.add("②红");
        }

        try {
            assertTrue(s1.contains("近 24h 未知消息类型 至少 2000 次"),
                    "未知消息类型顶格应写至少，实际: " + s1);
            seen.add("③绿");
        } catch (AssertionError e) {
            reds.add("③ " + e.getMessage());
            seen.add("③红");
        }

        try {
            assertTrue(s1.contains("近 24h 解析失败 至少 2000 次"),
                    "解析失败顶格应写至少，实际: " + s1);
            seen.add("④绿");
        } catch (AssertionError e) {
            reds.add("④ " + e.getMessage());
            seen.add("④红");
        }

        try {
            assertTrue(s2.contains("近 24h 未知消息类型 1999 次"),
                    "未顶格应写真次数，实际: " + s2);
            assertFalse(s2.contains("至少"), "未顶格不得写至少，实际: " + s2);
            seen.add("⑤绿");
        } catch (AssertionError e) {
            reds.add("⑤ " + e.getMessage());
            seen.add("⑤红");
        }

        System.out.println("五问: " + String.join("、", seen) + "；红格数=" + reds.size());
        assertTrue(reds.isEmpty(), () -> "五问中 " + reds.size() + " 问红: " + String.join("; ", reds));
    }

    @Test
    @DisplayName("阈值行与平时读数到顶写至少 N 次，平时读数含 -509 与 -401")
    void thresholdAndQuietSummaryCapAtLeastAndIncludeCode509Code401() {
        java.util.List<String> reds = new java.util.ArrayList<>();
        java.util.List<String> seen = new java.util.ArrayList<>();

        BilibiliRiskMetrics.Kind[] seven = {
                BilibiliRiskMetrics.Kind.HTTP_412,
                BilibiliRiskMetrics.Kind.CODE_352,
                BilibiliRiskMetrics.Kind.CODE_509,
                BilibiliRiskMetrics.Kind.CODE_401,
                BilibiliRiskMetrics.Kind.GAIA,
                BilibiliRiskMetrics.Kind.SNAPSHOT_MISSING,
                BilibiliRiskMetrics.Kind.DISCONNECT_1006
        };

        BilibiliRiskMetrics mA = new BilibiliRiskMetrics();
        for (BilibiliRiskMetrics.Kind kind : seven) {
            for (int i = 0; i < 2000; i++) {
                mA.record(kind, null);
            }
        }
        String sA = new BilibiliRiskHealthProbe(mA).check().summary();

        BilibiliRiskMetrics mB = new BilibiliRiskMetrics();
        for (BilibiliRiskMetrics.Kind kind : seven) {
            for (int i = 0; i < 1999; i++) {
                mB.record(kind, null);
            }
        }
        String sB = new BilibiliRiskHealthProbe(mB).check().summary();

        BilibiliRiskMetrics mC = new BilibiliRiskMetrics();
        for (int i = 0; i < 4; i++) {
            mC.record(BilibiliRiskMetrics.Kind.CODE_509, null);
        }
        for (int i = 0; i < 2; i++) {
            mC.record(BilibiliRiskMetrics.Kind.CODE_401, null);
        }
        HealthStatus statusC = new BilibiliRiskHealthProbe(mC).check();
        String sC = statusC.summary();

        try {
            assertTrue(sA.contains("7 天内真实 HTTP 412 至少 2000 次"),
                    "412 顶格应写至少，实际: " + sA);
            seen.add("①绿");
        } catch (AssertionError e) {
            reds.add("① " + e.getMessage());
            seen.add("①红");
        }

        try {
            assertTrue(sA.contains("1 小时内业务码 -352 至少 2000 次"),
                    "-352 顶格应写至少，实际: " + sA);
            assertTrue(sA.contains("1 小时内业务码 -509 至少 2000 次"),
                    "-509 顶格应写至少，实际: " + sA);
            seen.add("②绿");
        } catch (AssertionError e) {
            reds.add("② " + e.getMessage());
            seen.add("②红");
        }

        try {
            assertTrue(sA.contains("24 小时内业务码 -401 至少 2000 次"),
                    "-401 顶格应写至少，实际: " + sA);
            assertTrue(sA.contains("24 小时内风控质询/验证码 至少 2000 次"),
                    "质询顶格应写至少，实际: " + sA);
            assertTrue(sA.contains("24 小时内开播快照项缺失 至少 2000 次"),
                    "快照缺失顶格应写至少，实际: " + sA);
            seen.add("③绿");
        } catch (AssertionError e) {
            reds.add("③ " + e.getMessage());
            seen.add("③红");
        }

        try {
            assertTrue(sA.contains("1 小时内长连接 1006 断线 至少 2000 次"),
                    "1006 顶格应写至少，实际: " + sA);
            seen.add("④绿");
        } catch (AssertionError e) {
            reds.add("④ " + e.getMessage());
            seen.add("④红");
        }

        try {
            assertTrue(sB.contains("7 天内真实 HTTP 412 1999 次"),
                    "未顶格应写真次数，实际: " + sB);
            assertTrue(sB.contains("1 小时内长连接 1006 断线 1999 次"),
                    "1006 未顶格应写真次数，实际: " + sB);
            assertFalse(sB.contains("至少"), "未顶格不得写至少，实际: " + sB);
            seen.add("⑤绿");
        } catch (AssertionError e) {
            reds.add("⑤ " + e.getMessage());
            seen.add("⑤红");
        }

        try {
            assertEquals(HealthStatus.Level.OK, statusC.level(), "未越线应仍为 OK");
            assertTrue(sC.contains("-509 4 次/时"),
                    "平时读数应含 -509，实际: " + sC);
            assertTrue(sC.contains("-401 2 次/日"),
                    "平时读数应含 -401，实际: " + sC);
            seen.add("⑥绿");
        } catch (AssertionError e) {
            reds.add("⑥ " + e.getMessage());
            seen.add("⑥红");
        }

        System.out.println("六问: " + String.join("、", seen) + "；红格数=" + reds.size());
        assertTrue(reds.isEmpty(), () -> "六问中 " + reds.size() + " 问红: " + String.join("; ", reds));
    }

    @Test
    @DisplayName("平时读数八段到顶写至少，未顶格逐字裸数")
    void quietSummaryEightSegmentsCapAtLeastEachSegment() {
        java.util.List<String> reds = new java.util.ArrayList<>();
        java.util.List<String> seen = new java.util.ArrayList<>();

        BilibiliRiskMetrics mA = new BilibiliRiskMetrics();
        for (int i = 0; i < 2000; i++) {
            mA.record(BilibiliRiskMetrics.Kind.DISCONNECT_1006, null);
        }
        String sA = new BilibiliRiskHealthProbe(mA).summary(2000, 2001, 2002, 2003, 2004, 2005, 2006);

        BilibiliRiskMetrics mB = new BilibiliRiskMetrics();
        for (int i = 0; i < 1999; i++) {
            mB.record(BilibiliRiskMetrics.Kind.DISCONNECT_1006, null);
        }
        String sB = new BilibiliRiskHealthProbe(mB).summary(1992, 1993, 1994, 1995, 1996, 1997, 1998);

        try {
            assertTrue(sA.contains("412 至少 2000 次/7 天"),
                    "412 到顶应写至少，实际: " + sA);
            seen.add("①绿");
        } catch (AssertionError e) {
            reds.add("① " + e.getMessage());
            seen.add("①红");
        }

        try {
            assertTrue(sA.contains("-352 至少 2001 次/时"),
                    "-352 到顶应写至少，实际: " + sA);
            seen.add("②绿");
        } catch (AssertionError e) {
            reds.add("② " + e.getMessage());
            seen.add("②红");
        }

        try {
            assertTrue(sA.contains("-509 至少 2002 次/时"),
                    "-509 到顶应写至少，实际: " + sA);
            seen.add("③绿");
        } catch (AssertionError e) {
            reds.add("③ " + e.getMessage());
            seen.add("③红");
        }

        try {
            assertTrue(sA.contains("-401 至少 2003 次/日"),
                    "-401 到顶应写至少，实际: " + sA);
            seen.add("④绿");
        } catch (AssertionError e) {
            reds.add("④ " + e.getMessage());
            seen.add("④红");
        }

        try {
            assertTrue(sA.contains("质询 至少 2004 次/日"),
                    "质询到顶应写至少，实际: " + sA);
            seen.add("⑤绿");
        } catch (AssertionError e) {
            reds.add("⑤ " + e.getMessage());
            seen.add("⑤红");
        }

        try {
            assertTrue(sA.contains("快照缺失 至少 2005 次/日"),
                    "快照缺失到顶应写至少，实际: " + sA);
            seen.add("⑥绿");
        } catch (AssertionError e) {
            reds.add("⑥ " + e.getMessage());
            seen.add("⑥红");
        }

        try {
            assertTrue(sA.contains("1006 至少 2006 次/时（"),
                    "1006 到顶应写至少，实际: " + sA);
            seen.add("⑦绿");
        } catch (AssertionError e) {
            reds.add("⑦ " + e.getMessage());
            seen.add("⑦红");
        }

        try {
            assertTrue(sA.contains("（至少 2000 次/日）"),
                    "近 24h 的 1006 到顶应写至少，实际: " + sA);
            seen.add("⑧绿");
        } catch (AssertionError e) {
            reds.add("⑧ " + e.getMessage());
            seen.add("⑧红");
        }

        try {
            assertEquals(
                    "412 1992 次/7 天，-352 1993 次/时，-509 1994 次/时，-401 1995 次/日，质询 1996 次/日，快照缺失 1997 次/日，1006 1998 次/时（1999 次/日）",
                    sB,
                    "未顶格应逐字裸数，实际: " + sB);
            seen.add("⑨绿");
        } catch (AssertionError e) {
            reds.add("⑨ " + e.getMessage());
            seen.add("⑨红");
        }

        System.out.println("九问: " + String.join("、", seen) + "；红格数=" + reds.size());
        assertTrue(reds.isEmpty(), () -> "九问中 " + reds.size() + " 问红: " + String.join("; ", reds));
    }

    @Test
    @DisplayName("check 钉读数进段，各段数字对上")
    void checkWiresQuietSummarySegmentCounts() {
        java.util.List<String> reds = new java.util.ArrayList<>();
        java.util.List<String> seen = new java.util.ArrayList<>();

        record(BilibiliRiskMetrics.Kind.HTTP_412, 2);
        record(BilibiliRiskMetrics.Kind.CODE_352, 4);
        record(BilibiliRiskMetrics.Kind.CODE_509, 3);
        record(BilibiliRiskMetrics.Kind.CODE_401, 1);
        record(BilibiliRiskMetrics.Kind.DISCONNECT_1006, 9);

        HealthStatus status = probe.check();

        try {
            assertEquals(HealthStatus.Level.OK, status.level(), "未越线应为 OK");
            seen.add("①绿");
        } catch (AssertionError e) {
            reds.add("① " + e.getMessage());
            seen.add("①红");
        }

        try {
            assertEquals(
                    "412 2 次/7 天，-352 4 次/时，-509 3 次/时，-401 1 次/日，质询 0 次/日，快照缺失 0 次/日，1006 9 次/时（9 次/日）",
                    status.summary(),
                    "check 读数进段应对上，实际: " + status.summary());
            seen.add("②绿");
        } catch (AssertionError e) {
            reds.add("② " + e.getMessage());
            seen.add("②红");
        }

        System.out.println("两问: " + String.join("、", seen) + "；红格数=" + reds.size());
        assertTrue(reds.isEmpty(), () -> "两问中 " + reds.size() + " 问红: " + String.join("; ", reds));
    }
}
