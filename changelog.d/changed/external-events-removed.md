对外事件输出（`/nova/events`）与外部面板只读口令已撤下，控制台连接页的「外部面板」卡也一并去掉。这是不兼容变更，依赖这项功能的外部程序升级后将无法连接；配置文件里 `novabot.core.event-stream` 一组设置与数据目录里的 `event-stream-tokens.jsonl` 已不再使用，可以删掉。
