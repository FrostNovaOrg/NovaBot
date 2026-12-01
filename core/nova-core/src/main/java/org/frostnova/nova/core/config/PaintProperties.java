package org.frostnova.nova.core.config;

import lombok.AccessLevel;
import lombok.Getter;
import lombok.Setter;
import org.frostnova.nova.core.model.TextWithStyle;
import org.frostnova.nova.core.plugin.config.ConfigEffect;
import org.frostnova.nova.core.plugin.config.ConfigFileOnly;
import org.frostnova.nova.core.plugin.config.ConfigLabel;
import org.frostnova.nova.core.plugin.config.ConfigLevel;
import org.frostnova.nova.core.plugin.config.ConfigSummary;

import java.util.ArrayList;
import java.util.List;

/**
 * 绘图相关
 */
@Getter
@Setter
public class PaintProperties {
    /**
     * 绘图字体列表，每行一个：系统里的字体名，或以 .ttf 结尾的字体文件路径；靠前的优先。
     */
    @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
    @ConfigLabel("图片字体")
    @ConfigLevel(ConfigLevel.Level.COMMON)
    @ConfigSummary("每行一个字体名称或 .ttf 文件路径，排在前面的优先使用。")
    private volatile List<String> fonts = new ArrayList<>();

    /**
     * 画布不够用时一次扩展的高度，单位：像素；设得过大占内存，设得过小会频繁扩展拖慢速度。
     */
    @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
    @ConfigLabel("画布扩展步长")
    @ConfigLevel(ConfigLevel.Level.ADVANCED)
    @ConfigSummary("")
    @ConfigFileOnly
    private volatile int autoExpandHeight = 5000;

    /**
     * 绘图底部附加的自定义版权信息。
     */
    @ConfigEffect(ConfigEffect.Effect.RESTART)
    @ConfigLabel("图片底部附加版权信息")
    // 同上：结构复杂，控制台改不了，收进高级里
    @ConfigLevel(ConfigLevel.Level.ADVANCED)
    @ConfigSummary(value = "", details = false)
    @ConfigFileOnly
    private List<TextWithStyle> extraCopyrights = new ArrayList<>();

    /**
     * 挑字真正用的字体表：使用者那张，后接本系统默认表，由 {@link NovaCoreProperties#init()} 排好
     * <p>
     * 不写回 {@link #fonts}：配置文件第一次写出时取的是配置对象此刻的值，
     * 默认表一旦混进 {@code fonts}，就跟着写进文件、在那里定格，以后默认表改了也用不上。
     * 不给 getter／setter：有 getter 的表会被编译期元数据当成一个配置项，出现在设置页上。
     */
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    volatile List<String> fontChain;

    /**
     * 设置页上换了一张字体表：配置项与挑字用的那张一起换
     * <p>
     * 挑字的表按启动时那一路重排（{@link NovaCoreProperties#fontChain}），旧版默认表照旧按未设处理、
     * 本系统默认表照旧接在后面——新表里有装不上的，画图那一侧照旧跳过它，由后面的接着补。
     * 两张都换成新的对象，画图那一侧比一比对象就知道该重新装字体了。
     * @param fonts 使用者的字体表
     */
    public void replaceFonts(List<String> fonts) {
        List<String> configured = fonts == null ? new ArrayList<>() : new ArrayList<>(fonts);
        this.fontChain = List.copyOf(NovaCoreProperties.fontChain(configured, System.getProperty("os.name")));
        this.fonts = configured;
    }

    /**
     * 挑字用的字体表，顺序即优先级
     * <p>
     * 没走过启动装配（单测里直接 new 出来）时就是使用者那张表本身。
     * @return 字体表
     */
    public List<String> fontChain() {
        return fontChain != null ? fontChain : fonts;
    }
}
