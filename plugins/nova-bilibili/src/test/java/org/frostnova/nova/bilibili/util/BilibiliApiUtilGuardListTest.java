package org.frostnova.nova.bilibili.util;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.bilibili.config.NovaBilibiliProperties;
import org.frostnova.nova.bilibili.health.BilibiliRiskMetrics;
import org.frostnova.nova.bilibili.model.GuardMember;
import org.frostnova.nova.bilibili.service.GuardRosterFile;
import org.frostnova.nova.core.util.HttpUtil;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.mock;

/**
 * 大航海名单翻页
 */
@DisplayName("大航海名单翻页")
class BilibiliApiUtilGuardListTest {
    private static final Pattern PAGE = Pattern.compile("[?&]page=(\\d+)");

    @Test
    @DisplayName("两页 20+5 去重后正好 25 条")
    void paginatesTwoPagesAndDedupes() {
        BilibiliApiUtil api = new BilibiliApiUtil(
                mock(HttpUtil.class), new NovaBilibiliProperties(), mock(BilibiliRiskMetrics.class)) {
            @Override
            public JSONObject requestBilibiliApi(String url) {
                int page = pageOf(url);
                JSONObject data = new JSONObject();
                JSONObject info = new JSONObject();
                info.put("num", 25);
                info.put("page", 2);
                data.put("info", info);

                JSONArray list = new JSONArray();
                JSONArray top3 = new JSONArray();
                if (page == 1) {
                    for (int i = 1; i <= 20; i++) {
                        list.add(member(i, "u" + i, 3, i).fluentPut("accompany", 100 + i));
                    }
                    for (int i = 1; i <= 3; i++) {
                        top3.add(member(i, "u" + i, 3, i).fluentPut("accompany", 200 + i));
                    }
                } else if (page == 2) {
                    for (int i = 21; i <= 25; i++) {
                        list.add(member(i, "u" + i, 3, i).fluentPut("accompany", 100 + i));
                    }
                } else {
                    fail("不该再翻到第 " + page + " 页: " + url);
                }
                data.put("list", list);
                data.put("top3", top3);
                return data;
            }
        };

        Optional<List<GuardMember>> fetched = api.getGuardList(20002L, 10001L);
        assertTrue(fetched.isPresent(), "两页都成功时名单不该为空");
        List<GuardMember> members = fetched.get();
        assertEquals(25, members.size(), "去重后应正好 25 条，实际 " + members.size());

        Set<Long> uids = new HashSet<>();
        for (GuardMember member : members) {
            assertTrue(uids.add(member.uid()), "uid " + member.uid() + " 重复了");
            int expectedDays = (member.uid() <= 3 ? 200 : 100) + (int) member.uid();
            assertEquals(expectedDays, member.accompanyDays(), "uid " + member.uid() + " 的陪伴天数");
        }
        JSONArray archived = JSON.parseObject(GuardRosterFile.toJson(1L, 25, members)).getJSONArray("members");
        assertAll(
                () -> assertEquals(201, archived.getJSONObject(24).getInteger("days"), "top3 的陪伴天数"),
                () -> assertEquals(125, archived.getJSONObject(0).getInteger("days"), "list 的陪伴天数"));
    }

    @ParameterizedTest
    @DisplayName("陪伴天数无效或缺失时仍保留成员")
    @CsvSource({
            "365, 365",
            "'',",
            "null,",
            "0,",
            "-3,",
            "\"abc\",",
            "36500, 36500",
            "36501,",
            "4294967661,",
            "18446744073709551981,",
            "365.5,",
            "\"365\",",
            "true,"
    })
    void readsOnlyPositiveBoundedIntegerDays(String accompany, Integer expectedDays) {
        JSONObject item = member(1, "u1", 3, 1);
        if (!accompany.isEmpty()) {
            item.putAll(JSON.parseObject("{\"accompany\":" + accompany + "}"));
        }
        BilibiliApiUtil api = apiReturning(JSONObject.of("list", JSONArray.of(item)));

        List<GuardMember> members = api.getGuardList(20002L, 10001L).orElseThrow();

        assertEquals(List.of(new GuardMember(1L, "u1", 3, 1L, null, expectedDays)), members);
    }

    @Test
    @DisplayName("旧版扁平名单也读取顶层陪伴天数")
    void readsDaysFromFlatMembers() {
        JSONObject withDays = JSONObject.of("uid", 1, "username", "u1", "guard_level", 3, "accompany", 365);
        JSONObject withoutDays = JSONObject.of("uid", 2, "username", "u2", "guard_level", 3);
        BilibiliApiUtil api = apiReturning(JSONObject.of("list", JSONArray.of(withDays, withoutDays)));

        List<GuardMember> members = api.getGuardList(20002L, 10001L).orElseThrow();

        assertEquals(List.of(
                new GuardMember(1L, "u1", 3, 0L, null, 365),
                new GuardMember(2L, "u2", 3, 0L, null, null)), members);
    }

    private static BilibiliApiUtil apiReturning(JSONObject data) {
        return new BilibiliApiUtil(
                mock(HttpUtil.class), new NovaBilibiliProperties(), mock(BilibiliRiskMetrics.class)) {
            @Override
            public JSONObject requestBilibiliApi(String url) {
                return data;
            }
        };
    }

    private static int pageOf(String url) {
        Matcher matcher = PAGE.matcher(url);
        assertTrue(matcher.find(), "请求地址里没有 page=: " + url);
        return Integer.parseInt(matcher.group(1));
    }

    private static JSONObject member(long uid, String name, int level, long score) {
        JSONObject item = new JSONObject();
        JSONObject uinfo = new JSONObject();
        uinfo.put("uid", uid);
        JSONObject base = new JSONObject();
        base.put("name", name);
        uinfo.put("base", base);
        JSONObject guard = new JSONObject();
        guard.put("level", level);
        uinfo.put("guard", guard);
        item.put("uinfo", uinfo);
        item.put("score", score);
        return item;
    }
}
