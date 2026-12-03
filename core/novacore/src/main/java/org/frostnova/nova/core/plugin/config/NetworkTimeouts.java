package org.frostnova.nova.core.plugin.config;

/** 供插件读取全局网络超时，单位为秒。 */
public interface NetworkTimeouts {
    int getConnectTimeout();

    int getReadTimeout();
}
