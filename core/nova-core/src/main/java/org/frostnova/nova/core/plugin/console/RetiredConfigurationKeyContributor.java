package org.frostnova.nova.core.plugin.console;

import java.util.List;
import java.util.Map;

/**
 * 插件注册此类型的 Bean，申报启动完成后要提醒使用者清理或手工迁移的配置。
 * 各类申报默认均为空。这些提醒只指导使用者手工调整配置文件。
 * 旧键或旧前缀重复登记时，启动会抛出列明旧名和双方来源的 {@link IllegalStateException}。
 */
public interface RetiredConfigurationKeyContributor {
    /** @return 已撤销的完整键名及其提醒文字，值为 {@code null} 时静默忽略该键 */
    default Map<String, String> retiredKeys() {
        return Map.of();
    }

    /** @return 已撤销的前缀（含分隔符），每个命中前缀只提醒一次 */
    default List<String> retiredPrefixes() {
        return List.of();
    }

    /** @return 已迁移的配置节，每个命中的旧前缀只提醒一次 */
    default List<MovedSection> movedSections() {
        return List.of();
    }

    /**
     * @param oldPrefix 旧键共同的开头，含分隔符
     * @param newPrefix 提醒中显示的新前缀，含分隔符
     * @param renameNote 叶子键名的改法，叶名不变时用空串
     */
    record MovedSection(String oldPrefix, String newPrefix, String renameNote) {}
}
