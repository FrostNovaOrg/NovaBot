扩展接口、配置注解、数据源类型和核心服务类已换包，第三方插件需按 `docs/plugin-interface-locations.md` 的对照表更新引用并重新编译。插件可引用 `core.plugin`、`core.model`、`core.enums`、`core.event` 及其子包和 `core.exception`，其余核心实现不保证兼容。
