# 架构说明

面向要改这个项目的人。目标是把「改错会出问题、但从代码里看不出来」的约定写清楚——
能就地写成注释的都已经写在代码里了，这里只留跨文件、跨模块的部分。

- 想知道怎么用：[用户手册第 1 章](../manual/01-what-novabot-does.md)
- 想知道出问题怎么办：[用户手册第 14 章](../manual/14-troubleshooting.md)
- 想知道跑起来占多少资源：[性能实测](performance.md)

## 1. 模块与依赖方向

```
仓根
├── core/novacore/                                      核心：事件模型、数据源接口
├── core/nova-core/                                  壳：应用宿主、控制台、配置、推送与命令框架
├── plugins/nova-bilibili/                           采集侧
├── plugins/nova-bilibili-interact/                  直播间互动：发言账号、发弹幕与试发（依赖 nova-bilibili，可不装）
├── plugins/nova-onebot-adapter/                     投递侧
├── plugins/nova-onebot-adapter-napcat-extension/    依赖 onebot-adapter
├── plugins/nova-qqbot-adapter/                      QQ 官方机器人凭据与接口
├── plugins/nova-report/                             直播报告 / 动态图 / 数据查询图（依赖 nova-bilibili）
├── plugins/nova-console/                    控制台产品页（主播 / 推送 / 向导）
└── templates/                                          第三方插件模板
```

核心（`novacore`）保管事件模型与数据源接口；壳（`nova-core`）是能跑起来的宿主；插件放在 `plugins/`，第三方从 `templates/` 照抄。

**依赖方向只有一个：插件依赖核心，核心永不依赖插件。**

按各模块 pom 里的依赖画出来，箭头指向被依赖方：

```mermaid
flowchart TB
  novacore["core/novacore"]
  nova_core["core/nova-core"]
  onebot_adapter["plugins/nova-onebot-adapter"]
  napcat_extension["plugins/nova-onebot-adapter-napcat-extension"]
  qqbot_adapter["plugins/nova-qqbot-adapter"]
  nova_bilibili["plugins/nova-bilibili"]
  nova_interact["plugins/nova-bilibili-interact"]
  nova_console["plugins/nova-console"]
  nova_report["plugins/nova-report"]
  nova_core --> novacore
  onebot_adapter --> nova_core
  onebot_adapter --> novacore
  napcat_extension --> nova_core
  napcat_extension --> novacore
  napcat_extension --> onebot_adapter
  qqbot_adapter --> nova_core
  qqbot_adapter --> novacore
  nova_bilibili --> nova_core
  nova_interact --> nova_core
  nova_interact --> novacore
  nova_interact --> nova_bilibili
  nova_console --> nova_core
  nova_console --> novacore
  nova_report --> nova_core
  nova_report --> novacore
  nova_report --> nova_bilibili
```

这条约束不是洁癖。核心要能在只装了部分插件时正常启动——只装 OneBot 适配器不装哔哩哔哩、
或者反过来，都得跑得起来。核心一旦 `import` 了插件的类，缺少该插件时就是 `NoClassDefFoundError`。

需要核心调用插件能力时，一律走 SPI：核心定义接口，插件实现并注册为 Bean，
核心用 `ObjectProvider<T>` 取（没有实现时得到空流，而不是启动失败）。

| SPI | 位置 | 谁实现 | 用途 |
|---|---|---|---|
| `HealthProbe` | `core.plugin.health` | 各模块 | 汇总健康状况，供首页、告警共用 |
| `AccountLoginProvider` | `core.plugin.account` | 哔哩哔哩 | 界面内扫码登录、退出登录 |
| `BotConnectionTester` | `core.plugin.account` | OneBot 适配器 | 连通性测试与连接参数回填 |
| `DataSourceService` | `core.plugin.datasource` | 直播平台插件 | 按平台查询主播并补全推送用户信息 |
| `AlertChannel` | `core.plugin.health` | 核心（邮件、Webhook）、OneBot 适配器（QQ） | 告警投递 |
| `NovaCommand` | `core.plugin.command` | 各模块 | 群内聊天命令 |
| `AtAllPermissionResolver` | `core.plugin.push` | OneBot 适配器 | 机器人在某会话能否 @全体成员 |
| `LiveMetricCatalog` | `core.plugin.report` | 报告插件（nova-report） | 直播指标的中文名与**能否累加**；快照指标（粉丝数等）的名称另由 `snapshotMetrics()` 自报，一律不进可累加集 |
| `ConsoleVocabulary` | `core.plugin.console` | OneBot 适配器 | 控制台人话平台词（`bot.platform`／`bot.impl`／`bot.family`／`bot.impl.hint`／`bot.target.group`／`bot.target.user`／`bot.targets`）；核心界面只写中性兜底 |

新增一个跨模块能力时，先问「核心需不需要 import 插件的类」。需要，就说明该抽成 SPI。

后两个 SPI 的划分方式值得单说，它们都是**核心定策略、插件供事实**：

- `AtAllPermissionResolver` —— 核心不知道「群管理员」是什么，那是推送平台的概念；
  但「没权限就把 @全体成员 摘掉」是核心的策略。所以核心只问「能不能」，适配器回答。
  **查不出来时约定返回 true**：宁可保持原有行为，也不要因为一次接口抖动就悄悄吞掉
  使用者明确配置过的 @全体成员
- `LiveMetricCatalog` —— 归档里的指标是 `danmu_count` 这样的裸键，核心既不知道它叫什么，
  **也不知道它能不能相加**。后者不是格式问题而是对错问题：把「开播时的粉丝数」在一个月里
  累加十次，得到的数字纯属无中生有。因此聚合只处理明确声明为可累加的指标，
  没有对应实现时降级为只统计场次与时长——这两项核心自己就算得出，且永远正确。
  `snapshotMetrics()` 说的是另一档：快照记的是「开播那一刻的粉丝数」这类**存量**，
  按固定间隔采样留档、与某一场直播无关，所以一律不进可累加集，理由与上一句是同一个。
  两边的键因此不许重合——同一个键既算得又算不得，看的人无从分辨。
  不实现时回空表，界面照旧原样显示裸键：**裸键不许藏起来**，藏起来之后，
  插件新采了一项指标的那一天，屏幕上不会有任何变化

## 2. 事件流

```
采集                       事件总线                  匹配                渲染         投递
─────────────────────────  ────────────────────────  ─────────────────  ──────────  ──────────────
直播间 WebSocket 长连接 ┐                            NovaHandler-     各 Push-    NovaMessage-
动态轮询               ├→ ApplicationEventPublisher  Listener            Handler     Sender
备用直播状态轮询       ┘   (Interruptible-           ↓                   ↓           ↓
                           EventMulticaster)         按 uid 查数据源     生成文本    队列 → OneBot
                                                     按事件类型匹配      与图片      HTTP 接口
                                                     已配置的处理器
```

同一条链画成图：

```mermaid
flowchart LR
  subgraph collect["采集"]
    ws["直播间 WebSocket 长连接"]
    dyn["动态轮询"]
    backup["备用直播状态轮询"]
  end
  subgraph bus["事件总线"]
    pub["ApplicationEventPublisher(InterruptibleEventMulticaster)"]
  end
  subgraph match["匹配"]
    listener["NovaHandlerListener(按 uid 查数据源、按事件类型匹配已配置的处理器)"]
  end
  subgraph render["渲染"]
    handler["各 PushHandler(生成文本与图片)"]
  end
  subgraph deliver["投递"]
    sender["NovaMessageSender(队列)"]
    onebot["OneBot HTTP 接口"]
  end
  ws --> pub
  dyn --> pub
  backup --> pub
  pub --> listener
  listener --> handler
  handler --> sender
  sender --> onebot
```

要点：

- **事件总线就是 Spring 的 `ApplicationEventPublisher`**，没有另造一套。
  `InterruptibleEventMulticaster` 只加了一件事：事件被标记为 `stopped` 后不再投给后续监听器，
  供插件拦截事件。
- **匹配发生在 `NovaHandlerListener`**：按 `事件平台 + uid` 从数据源找到 `PushUser`，
  再遍历其 `targets → messages`，事件类与 `message.eventClass` 相同才调用对应处理器。
  配错 uid 的表现是「什么都不发生」，因为这里根本匹配不上——这也是配置界面要在添加主播时
  先拉昵称让人确认的原因。
- **处理器抛异常只记日志，不会中断其他处理器**。一个目标配置有误不应连累其他目标。
- **`datasource.json` 里写的是处理器全限定类名**，由 `NovaEventHandlerService` 在
  `ContextRefreshedEvent` 时建立 `类名 → 实例` 的映射。类名写错在运行期表现为
  「不存在的事件处理器」日志，因此保存配置时就会校验（见第 6 节）。

## 3. 并发与生命周期

### 线程池清单

| 位置 | 类型 | 由谁关闭 |
|---|---|---|
| `networkThreadPool` | `ThreadPoolTaskExecutor` Bean | Spring |
| `oneBotThreadPool` | `ThreadPoolTaskExecutor` Bean | Spring |
| `bilibiliTaskScheduler` | `ThreadPoolTaskScheduler` Bean | Spring |
| `JsonDataSource.executor` / `.scheduler` | 手工创建 | 自身的 `@PreDestroy` |
| `NovaMessageSender.executor` | 手工创建 | 自身的 `@PreDestroy` |
| `DefaultLiveDataService.scheduler` | 手工创建 | 自身监听 `ContextClosedEvent` 时关闭 |

**手工创建的线程池必须自己关。** Spring 只负责它自己创建的 Bean；`Executors.newXxx()` 出来的
线程池是非守护线程，不关就会拖着 JVM 不退出。新增线程池时一并加 `@PreDestroy`。

`DefaultLiveDataService` 是个例外，它在 `ContextClosedEvent` 里关：那里还要做一次收尾保存，
必须先停掉自动保存的定时任务，否则两者会同时写同一个文件。

### 停机时序

这是本项目踩过最贵的坑，写在这里避免重蹈：

```
SIGTERM
  ↓
发布 ContextClosedEvent          ← 此时业务代码还在跑
  ↓
lifecycleProcessor.onClose()     ← 停 SmartLifecycle，默认最多等 30 秒
  ↓
销毁单例 Bean（@PreDestroy）
```

关键点：

1. **`ContextClosedEvent` 早于 `SmartLifecycle.stop()`**，所以「感知停机」要监听前者。
2. **`SmartLifecycle.stop()` 只是等待，不会中断线程**。一个跑在 `Thread.sleep` 里的轮询循环
   不会因为停机而醒来，Spring 会老实等满 30 秒超时。曾经的现象是「SIGTERM 后进程要 31 秒才退出」，
   而首次部署尚未扫码时必然命中——因为扫码轮询是个可能持续数分钟的循环。
3. 因此**所有长时间等待都不要用 `Thread.sleep`**，改用一个由 `ContextClosedEvent` 放行的
   `CountDownLatch.await(timeout)`：正常超时返回 `false`，收到停机信号立即返回 `true`。
   参考 `BilibiliAccountService#sleep`。

### 状态可见性

跨线程读写的字段一律 `volatile`（登录态、uid、待扫码内容等）。这些字段由调度线程写、
由 Web 线程（配置界面）读，不加 `volatile` 时界面可能长时间读到旧值。

## 4. 运行期状态与数据

配置之外还有几份**运行期产生**的数据，都不该混进 `application.yml`：

| 文件 | 谁写 | 内容 | 丢了会怎样 |
|---|---|---|---|
| `state.json` | `NovaStateStore` | 控制台的账号（含统一登录身份与成员的指定主播）、通行密钥、`@我` 订阅名单、第三方插件命令的按群开关等；旧版本留下的账号绑定记录还在文件里，但已不再写入、也没人读 | 成员账号与通行密钥丢失，只剩本地管理员；群里的订阅与插件命令开关回到默认 |
| `sessions.jsonl` | `LiveSessionArchive` | 每场直播的时长与全部指标 | **运营分析的历史永久消失，补不回来** |
| `data.json` | `DefaultLiveDataService` | 本场直播数据与采集状态 | 重启后无法接续这一场的采集数据 |

三者的写入时机与取舍：

- **`state.json` 不是每次改动都写盘。** `NovaStateStore.write()` 只改内存；
  整份状态默认每 300 秒写回一次（`novabot.core.live.auto-save-live-data-interval`），
  退出前再写一次。控制台上的开关改动会当场 `save()` 落盘；
  聊天里开关主播命令时，开关记在这位主播的推送通道上，由 `DatasourceChannelStore` 当场写进推送配置文件；
  第三方插件命令的按群开关与 `@我` 订阅只进内存，最多晚一个保存周期才落盘
- **`sessions.jsonl` 只追加，不改写**。每行一条 JSON，文件可直接查看和导出。追加写能在写入中断时保留已有记录。
- **归档必须发生在下播那一刻**。本场数据会在**下次开播时清零**，
  因此每场结束时就保存归档。
- **还有第二个归档时机：开播。** 程序在一场直播进行中崩溃时那一场没有下播事件，
  于是从未被归档，而下一次开播的清零会把它连同全部统计一起抹掉。
  所以 `LiveSessionRecovery` 在**清零之前**先检查「状态还挂在在播、开播时间不是这一次的」，
  命中就按「异常中断未闭合」归档。
  <br>**为什么不在启动那一刻判**：启动时并不知道那一场结束了没有——主播可能还在播
  （此时不该归档），也可能早就下播了（此时必须归档）。问平台要当前状态得各平台各写一套，
  而备用轮询是可以关掉的。开播这个时刻则必然到来、且信息完备
- **停机缺口按全局区间存**，不按主播存：停机是进程层面的事，
  同时监听 10 位主播时 10 场直播共享同一段缺口，各自的报告只截取与自己场次重叠的部分。
  缺口的起点是**最后一次落盘的时刻**而不是进程死掉的时刻——
  那之后收到的消息随进程一起没了，同样没进任何统计

`data.json` 中的 `Downtimes` 保存程序停机区间，`RoomOutages:<平台>` 按房间 uid
保存断线区间。两者保留 400 天，供以后判断近一年每天机器人是否一直在看（一年加余量）；
停机表与每个房间的断线表各限 5000 条，超过时删掉时间最早的记录，剩余记录的先后顺序不变。

各名单无法识别观众而跳过计分的次数存于 `data.json` 的 `LiveAnonymousCounts:<平台>`，
按房间 uid、计分表名分层，与名单一起随本场数据保存、重启继续累加、开播清零。
正常下播与未闭合恢复都把它写入 `sessions.jsonl` 的 `anonymousCounts`（计分表名 → 次数），
只记大于 0 的项；新记录没有匿名事件时也写出 `"anonymousCounts":{}`，表示已记录且为零。
这是跳过计分的次数，不是人数；匿名事件仍不进名单。
旧归档缺少这一项时读为 `null`，表示当时未记录、无法得知，不能解释成 0，也不能与新记录的空表混同。

`LiveDataService` 由 `DefaultLiveDataService` 实现。本场数据写入 `data.json`，
主播页的场次、时长等历史统计从 `sessions.jsonl` 读取。

## 5. 群内命令

`CommandDispatcher` 收到消息事件后按「命令名开头」匹配，因此群里正常聊天时
随口说到某个命令名不会触发。**机器人只在已配置推送的群里应答**，其他群一律沉默。

命令实现 `NovaCommand`，用 `@NovaComponent` 注册（插件模块）或 `@Component`（核心）。
接口上有两个决定行为的方法：

- `category()` —— `菜单` 据此分组，按首次出现顺序排列
- `requiresAdmin()` —— 是否只有管理员能用

**管理员 = 群主 / 群管理员 / 配置的超管名单**（`novabot.core.command.admins`）。
群主与管理员的角色由推送平台在消息事件里带上；超管名单是跨群生效的，
因为机器人的主人未必是每个群的管理员。**私聊一律不算管理员**——
私聊没有「群管理员」这个概念，放行等于给所有人开后门。授权与拒绝都会记日志。

同一个群 3 秒内只响应一条命令，防刷屏。

## 6. 配置体系

### 单一事实来源

```
配置类的字段 + Javadoc
  ↓ spring-boot-configuration-processor（编译期）
META-INF/spring-configuration-metadata.json
  ↓ ConfigurationMetadataService（运行期读取）
配置界面的字段、说明、默认值、类型校验
```

**配置界面的字段不是手工维护的。** 在配置类里加一个字段并写好 Javadoc，界面就自动多一项；
删掉字段，界面自动少一项。因此：

- 配置项的说明**写在 Javadoc 里**，不要写在别处
- 配置字段注解由 `novacore` 的 `org.frostnova.nova.core.plugin.config` 包提供。用 `@ConfigLevel` 标注分层（`BASIC` / `COMMON` / `ADVANCED`），默认 `ADVANCED`（界面折叠）
- 在配置类的字段上加同包的 `@ConfigFileOnly`，设置页会略过该项。这个键照常写入配置元数据，也照常从配置文件绑定。
  标注应写在与配置键末段同名的字段上（如 `quiet-start` 对应 `quietStart`），使用 Spring `@Name` 改名的字段上的标注不生效，这类键照常显示在设置页。
- 类型校验也取自同一份元数据，不需要另行维护类型表

### 三条不变量

`nova-console` 模块的 `ConfigurationConsistencyTest` 读取全模块的配置元数据。
控制台对其余插件都有测试依赖，反应堆会先构建这些插件。`build.sh` 在全模块打包后运行该测试。
如果单独运行该测试，请先用 `mvn -B -Pinstall -DskipTests install` 打包，供首次保存的配置文件检查使用。

以下三条是构建时检查的不变量，破坏任一条都会让构建失败。

1. **不存在声明了却从未生效的配置项**——即改了没反应的虚空配置
2. **`dist/templates/application.example.yml` 中不含已删除的配置项**
3. **每个配置项都有中文说明**——界面依赖它生成字段提示

这个测试已经拦下过两次真实的回归。改配置类时如果它红了，先看是不是真的漏了什么，
而不是先想怎么让它变绿。

### 配置文件写入

`ConfigurationFileService` 采用**逐行定位、就地替换**，而不是「反序列化再序列化」。
后者会把用户文件里的注释、顺序、缩进全部抹掉。代价是要自己处理 YAML 的缩进规则，
其中一条容易搞错：**列表项的缩进比列表键更深**，不能假定二者相等。

每次写入前自动备份（保留最近 10 份）。界面上没有回滚入口——列出备份与回滚那两个端点在 5.1 随配置编辑器一并撤掉了；要退回某一份，到服务器上把那份备份改回原名再重启。

### 配置写坏了怎么办

`application.yml` 语法错误会让 Spring 直接启动失败，那时配置界面也起不来——人就被锁在门外了。
为此 `NovaCoreApplication` 捕获**仅限配置类**的启动失败（`BindException`、snakeyaml 异常、
`ConfigDataResourceNotFoundException` 等），转而启动安全模式。

安全模式**刻意不是 Spring 应用**，用的是 JDK 自带的 `HttpServer`：一份坏掉的 `application.yml`
会让第二个 Spring 上下文以同样的方式失败，那就毫无意义。它只绑回环、带随机令牌、
只提供「看/改 application.yml」，同样没有回滚入口。

## 7. 插件机制

### 注册

插件的组件用 **`@NovaComponent`**。它的元注解就是 Spring 的 `@Component`，
因此由组件扫描当成普通组件收走；按约定一律用它而不用 `@Component`，
是为了在源码里一眼看出哪些类属于插件。

每个插件模块自带一份
`META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`，
里面写着本模块那个 `@AutoConfiguration @ComponentScan` 类的全类名。启动时 Spring Boot
用 `ClassLoader.getResources` 收齐类路径上所有同名文件，把里面写的配置类逐个装进容器，
配置类上的 `@ComponentScan` 再把本模块的组件扫进来。应用自身的扫描基包只有
`org.frostnova.nova.core`，插件的包都在那之外，这份自报就是它们被看见的唯一通道。

这条通道要插件 jar 在应用类路径上才开：启动参数是
`-Dloader.path=lib,plugins,plugins-lib`，少了 `plugins` 一段，插件 jar 谁也看不见，
表现是那些插件安安静静地整个不见。

### 类加载

插件与核心在**同一个应用类加载器**里：没有插件优先，也没有版本隔离，
插件用的是核心解析出来的那一份依赖版本。

由此而来的两条：

- 插件与核心天生共享核心导出的类（事件、模型、SPI 接口），不会出现「同名不同类」的
  `ClassCastException`。核心对插件开放 `core.plugin` 及其子包中的接口，以及
  `core.model`、`core.enums`、`core.event`（均含子包）和 `core.exception` 中的数据类型。
  核心其余类属于内部实现，可能随版本变化，兼容性不受保证。
- 插件之间没有隔离：它们共用 `lib/` 与 `plugins-lib/` 下的依赖。同一个库的两个版本同时
  出现在这两个目录里时，谁被先找到并不确定，构建产物因此要去重（`build.sh` 已经这么做）

启动时会读取插件 jar 中类文件的类型引用。引用了当前版本已删除的核心类型时，程序会跳过该 jar 的自动配置及配置元数据，
在启动日志和控制台首页「健康自检」提示缺少的类型，插件需要改用当前版本的接口并重新编译。

### 依赖下载

插件的运行期依赖须由构建产物一次放齐，核心不再下载依赖。

### 可监听的事件类型

内置推送处理器只覆盖开播、下播、动态三类。**弹幕、礼物等事件不带默认处理器**，
需要自己写插件用 `@EventListener` 监听。

直播事件在 `org.frostnova.nova.bilibili.event.live` 包下：

| 事件 | 触发时机 |
|---|---|
| `BilibiliLiveOnEvent` / `BilibiliLiveOffEvent` | 开播 / 下播 |
| `BilibiliDanmuEvent` / `BilibiliEmojiEvent` | 弹幕 / 表情弹幕 |
| `BilibiliEnterRoomEvent` / `BilibiliFollowEvent` / `BilibiliShareEvent` | 进入直播间 / 关注 / 分享 |
| `BilibiliLikeEvent` / `BilibiliLikeUpdateEvent` | 点赞 / 点赞数更新 |
| `BilibiliFreeGiftEvent` / `BilibiliPaidGiftEvent` / `BilibiliRandomGiftEvent` | 免费礼物 / 付费礼物 / 盲盒 |
| `BilibiliSuperChatEvent` | 醒目留言 |
| `BilibiliGovernorEvent` / `BilibiliCommanderEvent` / `BilibiliCaptainEvent` | 总督 / 提督 / 舰长 |
| `BilibiliPkBattleEvent` | PK 开打与结算（票数不是钱，不进任何收入口径） |
| `BilibiliConnectedEvent` / `BilibiliDisconnectedEvent` | 直播间长连接建立 / 断开 |

动态事件只有一个：`org.frostnova.nova.bilibili.event.dynamic.BilibiliDynamicUpdateEvent`。

### 扩展点清单

第三方插件升级时可按[插件接口位置对照表](plugin-interface-locations.md)更新 import 并重新编译。

编写扩展时，请使用 `core.plugin` 及其子包中的接口，以及 `core.model`、`core.enums`、
`core.event`（均含子包）和 `core.exception` 中的数据类型。核心内部实现类可能随版本变化，兼容性不受保证。

前面几小节讲的是插件怎么被装进来、能监听哪些事件。这一节反过来列**插件能往核心贡献什么**。
接口路径相对 `org.frostnova.nova.core` 包根书写；「现有实现」取自仓库自带的平台插件
（nova-bilibili、onebot-adapter、nova-report，见第 1 节），写新插件时可以逐行当参照。

| 扩展点 | 核心接口（相对路径） | 现有实现（模块） | 一句话 |
|---|---|---|---|
| 控制台页 | `plugin/console/ConsolePageProvider` | `BilibiliConsolePageProvider` 与页面脚本 `config-ui-pages/bilibili.js`（nova-bilibili）；主播页 `StreamersConsolePageProvider`、推送页 `PushConsolePageProvider`、向导主播步 `SetupStreamerStepProvider`、首页今日卡 `TodayHomeCardProvider`（nova-console） | 往控制台添自己的页；挂在连接页、设置页、顶级页、首页卡还是向导步骤由 `ConsolePageSlot` 申报；除 `script()` 外可再报 `assets()`（同目录其它 `.js`，按登记名取）。顶级页的 `refresh` 会收到 `{sub, tail}`（地址栏第二、三段） |
| 配置节 | `@ConfigurationProperties`（编译期元数据由 `config/ui/ConfigurationMetadataService` 读取） | 各模块的配置类 | 设置项按最长匹配前缀归组。插件实现 `ConfigurationGroupContributor`，可引用 `core.plugin.console.ConfigurationGroup` 的固定分组常量或创建自己的分组。自建分组 id 须符合 `[a-z][a-z0-9-]*`，避开设置页保留的 `ui`、`adv`、`members`、`ungrouped` 和 `-advanced` 后缀。同 id 定义冲突时启动报错。[申报示例](plugin-interface-locations.md#console) |
| 聊天命令 | `plugin/command/NovaCommand` | `command/` 下的一族命令（nova-bilibili 与 nova-report） | 实现接口并注册为 Bean，群里即多一条命令 |
| 直播平台数据源 | `plugin/datasource/DataSourceService` | `BilibiliDataSourceService`（nova-bilibili） | 用 `@DataSourceServiceConfig` 标明平台，登记后可按平台查询主播 |
| 健康探针 | `plugin/health/HealthProbe` | 直播间、登录、风控三件（nova-bilibili）与 `OneBotHealthProbe`（onebot-adapter） | 探测结果汇总进首页，与告警共用 |
| 账号登录 | `plugin/account/AccountLoginProvider` | `BilibiliAccountLoginProvider`（nova-bilibili） | 界面内扫码登录、退出登录 |
| 机器人连接测试 | `plugin/account/BotConnectionTester` | `OneBotConnectionTester`（onebot-adapter） | 连接页上的连通性测试与连接参数回填 |
| @全体权限 | `plugin/push/AtAllPermissionResolver` | `OneBotAtAllPermissionService`（onebot-adapter） | 「能不能 @全体成员」由平台侧回答，核心只拿答案决定摘不摘 |
| 告警通道 | `plugin/health/AlertChannel` | `MailAlertChannel`、`WebhookAlertChannel`（核心自带）与 `QqAlertChannel`（onebot-adapter） | 告警往哪儿投；`isAvailable()` 由通道自己答，没配好的通道核心不去试 |
| 直播指标目录 | `plugin/report/LiveMetricCatalog` | `BilibiliLiveMetricCatalog`（nova-report） | 把归档里的裸键换成人话，并声明哪几项能相加；快照指标另走 `snapshotMetrics()`，一律不进可累加集 |
| 控制台词表 | `plugin/console/ConsoleVocabulary` | `OneBotConsoleVocabulary`（onebot-adapter） | 控制台上的平台词（`bot.platform` 一族）由平台插件供，核心界面只写中性兜底 |
| 消息出口 | `service/push/NovaSenderService` 登记的 `model/Sender` | `OneBotController`（onebot-adapter） | 推送平台向核心登记出口，核心按名字投递 |
| REST 接口 | 无专用接口：`@RestController` 照常写，仍需 `@NovaComponent` | `BilibiliReportLayoutController`（nova-report）、`OneBotTargetController`（onebot-adapter） | 插件 jar 里的控制器与核心的合在同一个 Web 服务里 |
| 控制台接口访问档 | `plugin/console/ConfigUiPermissionProvider` | 每个有控制台接口的插件一个，如 `ConsolePluginPermissions`（nova-console）、`ReportConsolePermissions`（nova-report） | 给自己 `/config` 下的接口申报成员能用到哪一步，见下文 |
| 控制台操作记录 | `plugin/console/ConfigUiOperationProvider` | `ConsolePluginOperations`（nova-console）、`ReportConsoleOperations`（nova-report）、`NapCatConsoleOperations`（onebot-adapter） | 给自己 `/config/api` 下的写操作申报在操作记录里记成什么动作、要不要记对象，见下文 |

`config-ui-pages/<script>` 对 `setup_step` 槽须 `export function render(host, ctx)`（把这一步画进 host）与 `export async function done(ctx)` → boolean（这一步成立了没有）；`ctx`＝`{status, login, api, pickTargets}`（`api` 即初始设置页现用的请求函数，`pickTargets(keys)` 把这一步选中的推送目标交回向导，供小结那几行用）。四个可选导出：

- `export const skippable`：缺省 false；真时该步底下出跳过按钮。**写成串就是按钮上的字**（「先不加主播」这类）——只当真假用的话，每个许跳过的步都只能写「跳过」，而跳过它们各自意味着什么并不相同。
- `export async function next(ctx)` → boolean：**放行由那一步自己判**，回 `false` 即不往下走（拦住的理由由这一步自己说）。核心不知道它在收什么、缺什么算没填完；缺这个导出时一律放行，那一步就变成点一下就过，而它该做的落盘根本没发生。
- `export async function skip(ctx)` → boolean：跳过前的那段后果确认由这一步自己弹（它才知道后果是什么），回 `false` 即取消、留在原地。
- `export function doneLink(ctx)` → `{text, href}` 或 null：向导走完那一屏上多一个去处。地址由这一页自己拼——核心抄一份的话，两份分叉的那天点进去会落到别处，而屏幕上看不出任何异常。

装不上时该步 `done` 恒假，界面画一句「这一步的界面没装上」，不让整页失败。

**控制台接口的访问档**：插件的控制器路径在 `/config` 之下时，实现 `ConfigUiPermissionProvider` 并用 `@NovaComponent` 注册，按「方法 + 路径模式」逐条申报，启动时与核心的表合成一张。四档：

- `EVERYONE`：登录了的成员都能用，返回给谁都一样。
- `FILTERED`：成员能用，但只交出这位成员该看到的那部分由接口自己负责，核心原样放行。
- `STREAMER`：只针对一位主播，须带主播取法（路径 `PATH`、查询参数 `QUERY`，或请求体里的 `LOOKUP`、`SUBSCRIPTION`、`PREVIEW`）；不是这位成员名下的主播，一律回 404「没有这位主播」。
- `ADMIN`：只给管理员。

没申报的接口一律只给管理员；管理员不受这张表限制，未登录一律 401。**只能申报自己的接口**：启动时核对处理每条路径的控制器与申报类是否出自同一个 jar（从目录运行时是同一个类目录），给核心或别的插件的接口申报、两处申报同一条，都会让启动失败并写明是哪一条；别处的控制器映射到已申报的路径上，报错指向占路径的那个处理类。核心表里的路径同样只许核心自己的控制器处理：插件的控制器在核心已登记的「方法 + 路径模式」上另加处理方法（带 `params`、`headers` 这类附加条件也算），会沿用核心那一条的权限档位，启动时即失败，报错写明那一条、处理它的类和方法与双方的位置。路径按字面比，用通配、正则写出的与别人重叠而字面不同的路径不在核对之内。往推送通道发东西的接口，在按路径取主播的 `STREAMER` 申报后加 `.toOwnChannelOnly()`：核心再核查询参数 `pushPlatform`、`type`、`num` 指的是这位主播已保存的通道，不是的回 403「只能发送到这位主播自己的通道」；这个标记加在别的申报上同样启动失败。细节见该接口的文档注释。

**控制台操作记录**：插件在 `/config/api` 下的写操作，实现 `ConfigUiOperationProvider` 并用 `@NovaComponent` 注册，按「方法 + 路由」逐条申报动作名与一句说明。四个参数的 `Operation` 只记动作与结果；加上 `.withTarget()` 的，还像核心自己的操作那样记下对象：路径变量、查询参数与 JSON 请求体里的主播（`platform`/`uid`、`streamerPlatform`/`streamerUid`）与推送通道（`pushPlatform` 或 `platform`、`type`、`num`），请求体里的 `targets`、`user`、命令名与 `className`。接口的权限申报说主播在订阅名单请求体里（`SUBSCRIPTION`）的，请求体按订阅名单读（`platform` 与 `num` 是群，`type` 是名单种类）。取法只有核心这一套，插件不能另写。申报同样**只能申报自己的接口**，启动时与权限申报同一时机、同样的判法核对：路由要与控制器的映射写法一样（路径变量名也一样），处理它的控制器必须与申报类出自同一个 jar；申报到核心或别的插件的接口上、与核心的操作重复、两处申报同一条或同一处写了两遍，都会让启动失败，报错写明是哪一条、谁申报的，落在别人接口上的还写明实际处理它的类和方法与双方的位置；找不到对应接口的只告警。核心自己的操作目录也照此核：其中每一条都得由核心的控制器处理，核心不替插件写条目。没申报的写操作记成笼统的「执行控制台操作」，看不出是哪一项。

这张表不改变第 1 节定下的依赖方向：核心只保管清单上的接口，不认识任何一个具体平台。

反过来，插件要用核心保管的文件时，也按接口注入，不直接引用核心的实现类（程序里每个接口只有核心那一个实现）：

| 接口（相对路径） | 管的文件 | 一句话 |
|---|---|---|
| `plugin/console/ConfigurationFile` | `application.yml` | 读写配置项；`write` 写前留备份，`writeWithoutBackup` 只给把明文凭据换成哈希写回用，不留含明文的副本 |
| `plugin/data/StateStore` | `state.json` | 按命名空间存取程序自己产生的状态；`write` 只改内存，由核心定时存盘，`save`／`trySave` 立即落盘 |
| `plugin/console/PushTargetStore` | `datasource.json` | 改某个会话的推送通道设置，改完有变化即校验并写盘 |

## 8. 反射相关的坑

一处**只有踩过才知道**的行为：标注了 `@Configuration` 的类会被 CGLIB 代理，
代理类上只有合成字段，直接反射拿不到真正的配置字段。反射前必须先还原：

```java
Class<?> type = ClassUtils.getUserClass(bean);
```

`ConfigurationLevelResolver` 就因为漏了这一步，只解析到 17 个字段中的 8 个。

## 9. 测试约定

- `@DisplayName` 用中文，描述**行为**而不是方法名
- 断言带消息，说明「为什么这样才对」，而不只是「期望 X 实际 Y」
- **不要用 mock 造出现实中不存在的前提**。曾经有一个校验缺陷因为单元测试里 mock 出了
  真实系统中并不存在的元数据而被漏掉，端到端跑一遍才发现
- 涉及时间的测试用假调度器/假时钟，不要 `Thread.sleep` 等真实时间
- 测试 fixture 里的隐性依赖**就地写注释**。例如 `ConfigurationFileServiceTest` 的 YAML
  fixture 中不能加入 `novabot.bilibili.dynamic.auto-save-image`，因为另一个用例依赖该键不存在——
  这条注释就写在 fixture 上方

### 界面 JS 怎么验证

配置界面的 `<script>` 无法用浏览器面板打开（本机策略拦截 localhost），替代做法是：

1. 抽出 `<script>` 内容，用 `node --check` 查语法
2. 用**真实接口返回的数据**在 node 里跑同一段渲染表达式并逐条断言
   （从 HTML 源码里正则抠出待测函数，而不是手抄一份副本——手抄的副本永远是对的）
3. 结构性检查：所有 `$('#id')` 引用的 id 都能对应到 DOM 定义，页签按钮与 section 一一对应

## 10. 构建

```bash
./build.sh [--skip-tests]
```

**分两步构建**：`build-tools/nova-plugin-processor` 是各插件模块在 build 阶段要调用的
Maven 插件，而 Maven 不支持在同一 reactor 内构建并使用同一个插件，因此必须先单独安装它。
`build.sh` 已处理这一点——直接 `mvn package` 会失败。

**发布与安装版本号**：`tools/release/release.sh` 与 `install.sh` 只接受三段纯数字
（如 `5.9.3`）或三段数字加 `-beta.N`（如 `6.0.0-beta.1`，`N` 为正整数，不带前导零）。
beta 发布到 GitHub 时标为预发布，不标最新版，控制台的「检查更新」不会提示正式版用户升级到 beta。
安装时按语义版本挑上一版：`5.9.2 < 6.0.0-beta.1 < 6.0.0-beta.2 < 6.0.0`。
根 pom 为 beta 时，试装的 `auto` 仍取前两段，在 `6.0.90` 与 `6.0.91` 间轮换。
发行说明取 `CHANGELOG.md` 中版本号完全相同的 `## [版本号]` 一节。
使用者可见的改动先写入 [`changelog.d/`](../changelog.d/README.md) 碎片；发版前在干净工作树运行
`tools/release/set-version.sh VER`，统一版本号并将碎片合成该版更新日志，提交并合进主线后再发布。

**恒清理**：两步都带 `clean`（`--clean` 因此成了空动作，保留只为兼容旧命令行）。
Maven 只往 `target/` 里写，从不为「源码里已经没有的东西」做删除：源文件删掉或改名之后，
上一次构建留下的那一份照旧躺在 `target/classes` 里、照旧进 jar，而**包上看不出来**。
配置界面的资源出口又是「核心里有就用核心的，没有才回落到插件」，于是这种旧文件会
**静默压过**插件那一份——请求 200、长度正常，内容却出自一个源码里根本不存在的版本。
理由与「清不到哪里」写在 `build.sh` 顶部。

**产物守卫**：收尾一步跑 `tools/artifact-ui-resource-check.sh`，判据是
「核心格 ⊆ 源码目录；插件格 ⊆ 登记清单（provider 申报＋控制器直取）」
（核心 `BOOT-INF/classes/config-ui/` 与各插件 jar 的 `config-ui-pages/`），
多出即退非 0 并逐条点名。它与上面那道 `clean`
答的是两个问题——前者问「构建有没有从空目录开始」，后者问「打出来的包里有没有脏东西」，
产物是从多处拷进 `dist/build` 的，清理管不着拷进来的那些。这把尺也可单独跑：
`tools/artifact-ui-resource-check.sh [产物目录]`。

**起动冒烟**：最后一格把产物拷到临时目录、删掉全部配置文件后真起一次
（`tools/boot-smoke.sh`），答不出「还没做过初始设置」即退非 0。它钉住的是前面所有格子
都钉不住的那一句：单元测试里每个类都是自己 new 出来的，谁也不经过容器，而容器到启动
那一刻才第一次按类型去凑构造参数——「整测全绿、包起不来」在结构上可能。机器上没有
可运行的 JDK、或 CI 把冒烟拆成单独一步时，`--no-smoke` 跳过。单独跑：
`bash tools/boot-smoke.sh [产物目录]`——**要带 `bash`**，这把尺在仓库里不带执行位，
直接敲 `tools/boot-smoke.sh` 会 `Permission denied`（不写下来就得每个人自己踩一次）。
端口与超时用 `BOOT_SMOKE_PORT`／`BOOT_SMOKE_TIMEOUT` 调，默认 7827／90 秒。

**只想跑某一条测试时也不能用 `mvn test`。** 那个插件要求 `nova-core` 是一个 jar，
而停在 `test` 阶段时 core 只有 `target/classes`，于是报
`core/nova-core/target/classes (Is a directory)`——`mvn -pl <模块>` 失败是同一个原因。
正确写法是走到 `install`，用 `-Dtest=` 挑测试：

```bash
mvn -B -Pinstall install -Dtest=某个测试类 -DfailIfNoTests=false \
    -Dsurefire.failIfNoSpecifiedTests=false
```

产物在 `dist/build/`，其中 `application.yml` 来自 `dist/templates/`。
**本机联调用的令牌只写在 `dist/build/`**（构建产物，已 gitignore），不要写进 `dist/templates/`。

