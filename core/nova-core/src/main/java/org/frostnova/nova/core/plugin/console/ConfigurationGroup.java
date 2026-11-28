package org.frostnova.nova.core.plugin.console;

/**
 * 一个分组
 *
 * @param id 组标识，界面上的锚点与药丸用它
 * @param title 组名
 * @param description 组说明，写「这一组管什么」
 * @param advanced 是否整组算高级（界面上默认收起，由组目录最底下的「高级选项」摆出来）
 */
public record ConfigurationGroup(String id, String title, String description, boolean advanced) {
}
