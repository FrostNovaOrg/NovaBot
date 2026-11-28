package org.frostnova.nova.core.plugin.console;

import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 即时生效应用器的申报点
 * <p>
 * 各平台插件实现本接口并注册为 Bean，即可把自己那些「保存后立刻生效」的配置项
 * 登记进核心的落地名单。核心只保管核心自有的那张表，
 * <b>不认识任何一个具体平台的键</b>：哪一项该怎么写回运行中的程序，全在插件自己那一侧。
 * <p>
 * 名单与字段上的 {@code @ConfigEffect} 标注必须一一对应，两边对不上时构建会红。
 * 插件登记的键同样进这本账，否则界面会说「已生效」而保存那一步压根没碰它。
 */
public interface RuntimeConfigurationApplierContributor {
    /**
     * 本插件申报的即时生效项：配置项名 → 把新值落到运行中的程序
     * <p>
     * 同一条键被两方申报、或与核心自有表重复时，核心在合并时抛 {@link IllegalStateException}。
     * @return 键到落地动作，登记顺序
     */
    Map<String, Consumer<String>> appliers();

    /**
     * 需要作为一批发布的即时生效项。动作每次收到本次保存中属于这批的改动，null 表示删除配置项。
     */
    default BatchApplier batchApplier() {
        return null;
    }

    record BatchApplier(Set<String> keys, Consumer<Map<String, String>> apply) {
        public BatchApplier {
            keys = Set.copyOf(keys);
        }
    }

    /**
     * 即时生效、但落地动作不在通用保存通道上的配置项
     * <p>
     * 列表之类无法用「一个键、一个字符串」写回的项走这一支：它们另有专门入口落地，
     * 但仍须出现在「保存之后不需要重启」的名单里，否则界面会白让人重启一次。
     * 默认空表。同一条键被两方申报、或与 {@link #appliers()}／核心自有表重复时，
     * 核心在合并时抛 {@link IllegalStateException}。
     * @return 键到「谁去落地」的说明，登记顺序
     */
    default Map<String, String> appliedElsewhere() {
        return Map.of();
    }

    /**
     * 本插件申报的取值范围：配置项名 → 校验这个值合不合规矩
     * <p>
     * 回 null 表示这个值能收；回一段人话表示不能收，这段话会原样回到保存的人眼前，
     * 好让他知道该填什么。存下来再由出图那侧悄悄兜底，不如在保存这一步就说清楚。
     * <p>
     * 只对「一个键、一个字符串」那一类生效。默认空表，表示本插件的项都随便收。
     * @return 键到取值校验，登记顺序
     */
    default Map<String, Function<String, String>> valueValidators() {
        return Map.of();
    }

    /**
     * 存之前要先问一句的取值：配置项名 → 看这个值要不要问
     * <p>
     * 回 null 表示不用问，直接存；回一句话表示要问，这句话原样弹给保存的人，点了确定才写，
     * 点了取消什么都不写。只拿已过了 {@link #valueValidators()} 的值来问：写错的值照旧整批拒绝，
     * 不走这一问。同一条键被两方申报时，核心在合并时抛 {@link IllegalStateException}。
     * <p>
     * 默认空表，表示本插件的项都不用问。
     * @return 键到「要不要问、问什么」，登记顺序
     */
    default Map<String, Function<String, String>> saveConfirmations() {
        return Map.of();
    }
}
