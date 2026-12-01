package org.frostnova.nova.core.plugin.data;

import com.alibaba.fastjson2.JSONObject;

import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 运行状态文件 {@code state.json} 的存取入口
 * <p>
 * 放的是<b>程序自己产生</b>的状态（订阅名单、已答谢的记录、缓存的资料之类），
 * 不放使用者手写的配置。结构是「命名空间 → 键 → 值」两层 JSON，各功能各用一个命名空间，
 * 命名空间的名字由使用方自己定，取一个不会和别人撞的。
 * <p>
 * 插件按类型注入这个接口即可；程序里只有核心提供的那一个实现。
 * 核心里实现它的类属于内部实现，不保证兼容，插件不要直接引用。
 * <p>
 * 什么时候落盘：{@link #write} 只改内存；核心按设置页里的保存间隔定时存盘，退出前再存一次。
 * 要立刻写进磁盘的（例如使用者刚点了保存）调 {@link #save} 或 {@link #trySave}。
 * 状态文件读不了的那一轮，所有改动都只留在内存里，不会存盘。
 */
public interface StateStore {
    /**
     * 读某个命名空间下的一项
     * <p>
     * 只读内存，不碰磁盘（第一次用到时除外：那时先把状态文件读进来）。
     * @param namespace 命名空间
     * @param key 键；命名空间里没有这个键时不调 {@code reader}
     * @param reader 从整个命名空间的 JSON 对象里取值的方式，在锁内调用，不要在里面做耗时的事
     * @param <T> 值类型
     * @return 取到的值；命名空间或键不存在，或 {@code reader} 回 null 时为空
     */
    <T> Optional<T> read(String namespace, String key, Function<JSONObject, T> reader);

    /**
     * 改某个命名空间
     * <p>
     * 命名空间不存在时先建一个空对象。只改内存，等定时存盘或 {@link #save} 才落盘。
     * @param namespace 命名空间
     * @param writer 修改方式，入参是该命名空间的 JSON 对象，在锁内调用
     */
    void write(String namespace, Consumer<JSONObject> writer);

    /**
     * 立即把全部状态写进磁盘
     * <p>
     * 写不进时不抛异常，内存里的改动留着，之后的定时存盘照常再试。要知道写没写进用 {@link #trySave}。
     */
    void save();

    /**
     * 立即把全部状态写进磁盘，并报告是否写进了
     * <p>
     * 与 {@link #save} 同一件事，多交回一个结果，给「写不进就把内存改回去」的调用方用。
     * @return 写进了磁盘，或从没写过东西、无须写盘时为 true；本轮停写或写盘出错时为 false
     */
    boolean trySave();
}
