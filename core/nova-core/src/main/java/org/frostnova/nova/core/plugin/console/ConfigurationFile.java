package org.frostnova.nova.core.plugin.console;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * 主配置文件 {@code application.yml} 的读写入口
 * <p>
 * 插件要读或改主配置文件里的配置项时依赖这个接口，按类型注入即可；程序里只有核心提供的那一个实现。
 * 核心里实现它的类属于内部实现，不保证兼容，插件不要直接引用。
 * <p>
 * 键一律是完整路径，例如 {@code novabot.core.push.enabled}。写入只改文件、不改运行中的配置：
 * 要立即生效的项由调用方另行处理，否则要等下次启动才读到。
 */
public interface ConfigurationFile {
    /**
     * 读出配置文件中的全部键值
     * <p>
     * 每次调用都从磁盘现读，不落盘。列表结构不在这里展开。
     * @return 完整路径的键到取值
     * @throws IOException 读取失败时抛出
     */
    Map<String, String> read() throws IOException;

    /**
     * 把一批配置项写进配置文件，写之前在同目录留一份备份
     * <p>
     * 方法返回时已经落盘；文件不存在时先建出来。备份按份数轮换，是使用者能反悔的那一份，
     * 普通保存都走这里。取值为 {@code null} 表示把这一项从文件里删掉。
     * @param changes 待写入的配置项名到取值
     * @return 实际发生改动的配置项名，没有改动时为空表
     * @throws IOException 读写失败、改了不许改的项、取值不合这一项的格式，或在文件里找不到上级块时抛出
     */
    List<String> write(Map<String, String> changes) throws IOException;

    /**
     * 把一批配置项写进配置文件，这次<b>不留备份</b>
     * <p>
     * 只给写凭据用：把明文令牌或口令换成哈希写回时，被换掉的旧值正是那段明文，
     * 留备份等于把它又抄一份放进同一个目录，而且要等之后再存够若干次才被轮换挤掉。
     * 写到一半出错时会按写之前的原文尽力写回。其余与 {@link #write(Map)} 相同，方法返回时已经落盘。
     * @param changes 待写入的配置项名到取值
     * @return 实际发生改动的配置项名，没有改动时为空表
     * @throws IOException 与 {@link #write(Map)} 相同
     */
    List<String> writeWithoutBackup(Map<String, String> changes) throws IOException;

    /**
     * 配置文件同目录里还有没有含某段明文的副本，给日志用的一句说明
     * <p>
     * 只读不写。{@link #writeWithoutBackup} 这次不留备份，不等于更早的保存没把明文抄进过备份，
     * 写完凭据后用这句如实告诉使用者。说明里只点文件名，不带明文本身；查不成时也回一句说明，不抛异常。
     * @param key 那段明文所在的配置项，完整路径
     * @param plaintext 刚从配置文件里换掉的那段明文
     * @return 同目录的实况
     */
    String backupSituation(String key, String plaintext);
}
