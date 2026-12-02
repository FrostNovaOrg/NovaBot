package org.frostnova.nova.core.plugin.console;

/**
 * 一个分组
 *
 * @param id 设置页的分组锚点，须符合 {@code [a-z][a-z0-9-]*}。
 *           设置页保留了 {@code ui}、{@code adv}、{@code members}、{@code ungrouped} 和所有以 {@code -advanced} 结尾的标识。
 * @param title 组名
 * @param description 组说明，写「这一组管什么」
 * @param advanced 是否整组算高级（列在目录分隔线之后，组内字段直接显示）
 */
public record ConfigurationGroup(String id, String title, String description, boolean advanced) {
    /**
     * 常用七组，顺序即界面上的顺序
     */
    public static final ConfigurationGroup PUSH = new ConfigurationGroup("push", "推送",
            "推送的发送时段与发送数量。", false);

    public static final ConfigurationGroup ALERT = new ConfigurationGroup("alert", "告警",
            "发生故障时的通知方式。关闭告警后不再发送通知，时间线里的「告警」也不再新增记录；故障仍会写入「工程日志」。", false);

    public static final ConfigurationGroup COMMAND = new ConfigurationGroup("cmd", "命令与权限",
            "群内命令的管理权限。群主与群管理员默认可以使用启用命令与禁用命令；超级管理员的权限在所有群生效。", false);

    public static final ConfigurationGroup COLLECT = new ConfigurationGroup("collect", "采集",
            "从直播平台获取数据的方式与数据的保存位置。修改前请先阅读各项说明。", false);

    public static final ConfigurationGroup REPORT = new ConfigurationGroup("report", "报告外观",
            "报告图与动态图中显示的内容。", false);

    public static final ConfigurationGroup AUTH = new ConfigurationGroup("auth", "登录与安全",
            "控制台的访问方式与登录安全。", false);

    public static final ConfigurationGroup ASSISTANT = new ConfigurationGroup("assistant", "智能助手",
            "智能助手的模型连接、主播额度与每周总额。", false);

    /**
     * 以下两组列在目录分隔线之后，选中后直接显示组内字段。
     */
    public static final ConfigurationGroup LOG_DEBUG = new ConfigurationGroup("logdbg", "日志与调试",
            "通常仅在排查问题时需要修改。", true);

    public static final ConfigurationGroup SERVICE = new ConfigurationGroup("svc", "服务",
            "控制台的服务端口与监听地址，以及各处的连接、线程与超时设置。", true);
}
