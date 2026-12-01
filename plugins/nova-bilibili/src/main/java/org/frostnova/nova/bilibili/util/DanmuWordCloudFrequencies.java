package org.frostnova.nova.bilibili.util;

import java.util.ArrayList;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.model.DanmuRecord;
import org.frostnova.nova.core.service.live.DefaultLiveDataService;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 按弹幕原文重算一场的词频，口径与直播中入表相同。
 * <p>
 * 只计文字弹幕，分词、单条上限、词汇量上限都走原来的那一套。
 * 名单里的用户整条跳过。原文按落盘顺序走，满了之后新词不收、旧词照加。
 */
public final class DanmuWordCloudFrequencies {
    private DanmuWordCloudFrequencies() {
    }

    /** 全实例名单与主播名单叠加，不修改原名单。 */
    public static List<String> combine(List<String> global, List<String> streamer) {
        ArrayList<String> result = new ArrayList<>();
        if (global != null) result.addAll(global);
        if (streamer != null) result.addAll(streamer);
        return result;
    }

    /**
     * 把配置里的用户编号收成集合。空行与不是纯数字的行跳过。
     * @param raw 每行一个编号，可为 null
     * @return 要跳过的用户编号，没有时为空集
     */
    public static Set<Long> parseUids(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return Set.of();
        }
        Set<Long> ids = new LinkedHashSet<>();
        for (String item : raw) {
            if (item == null) {
                continue;
            }
            String trimmed = item.strip();
            if (trimmed.isEmpty() || !digits(trimmed)) {
                continue;
            }
            try {
                ids.add(Long.parseLong(trimmed));
            } catch (NumberFormatException ignored) {
                // 超长的一串数字对不上任何用户，跳过
            }
        }
        return ids;
    }

    /**
     * 从这一场的弹幕原文重算词频
     * @param platform 直播平台
     * @param streamerUid 主播 UID，词频记在这位主播名下
     * @param records 按落盘顺序的弹幕原文
     * @param exclude 不计的用户编号
     * @return 词语到次数，没有时为空表
     */
    public static Map<String, Integer> recount(String platform, long streamerUid,
                                                List<DanmuRecord> records, Set<Long> exclude) {
        return recount(platform, streamerUid, records, exclude, List.of());
    }

    /**
     * 从这一场的弹幕原文重算词频，词云屏蔽词整个留成一个词，不切出碎片
     * @param blockWords 词云屏蔽词，可为空
     * @see DanmuWordUtil#extractWords(String, java.util.Collection)
     */
    public static Map<String, Integer> recount(String platform, long streamerUid,
                                                List<DanmuRecord> records, Set<Long> exclude,
                                                List<String> blockWords) {
        NovaCoreProperties properties = new NovaCoreProperties();
        properties.getLive().setSaveLiveData(false);
        DefaultLiveDataService data = new DefaultLiveDataService(properties);
        Set<Long> skip = exclude == null ? Set.of() : exclude;
        if (records != null) {
            for (DanmuRecord record : records) {
                if (record == null || record.type() != DanmuRecord.Type.DANMU) {
                    continue;
                }
                if (record.uid() != null && skip.contains(record.uid())) {
                    continue;
                }
                for (String word : DanmuWordUtil.extractWords(record.text(), blockWords)) {
                    data.incrementLiveWordFrequency(platform, streamerUid, word);
                }
            }
        }
        return data.getLiveWordFrequencies(platform, streamerUid);
    }

    /**
     * 把配置里的词云屏蔽词收成比对用的样子：去首尾空白、丢空行、英文折成小写、去重
     * <p>
     * 🔴 空行必须丢：空串是任何词的一部分，留着它整张词云就空了
     * @param raw 每行一个词，可为 null
     * @return 折好的屏蔽词，没有时为空表
     */
    public static List<String> parseBlockWords(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        Set<String> words = new LinkedHashSet<>();
        for (String item : raw) {
            if (item == null || item.isBlank()) {
                continue;
            }
            words.add(DanmuWordUtil.foldAsciiLetters(item.strip()));
        }
        return List.copyOf(words);
    }

    /**
     * 这个词含不含任一屏蔽词，英文不分大小写
     * @param word 词云里的词
     * @param blockWords {@link #parseBlockWords} 收好的屏蔽词
     */
    public static boolean blocked(String word, List<String> blockWords) {
        if (word == null || blockWords == null || blockWords.isEmpty()) {
            return false;
        }
        String folded = DanmuWordUtil.foldAsciiLetters(word);
        for (String block : blockWords) {
            if (folded.contains(block)) {
                return true;
            }
        }
        return false;
    }

    private static boolean digits(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (!Character.isDigit(text.charAt(i))) {
                return false;
            }
        }
        return true;
    }
}
