# 插件接口位置对照表

从本版本起，两个核心模块提供给插件的扩展接口与注解集中在 `org.frostnova.nova.core.plugin` 下，按功能分包。按旧名编译的第三方插件需要照表更新 import 和代码中的类型引用，再重新编译。

## console

插件要把设置项放进设置页，可注册一个 `org.frostnova.nova.core.plugin.console.ConfigurationGroupContributor` Bean。在 `prefixes()` 中把配置键前缀映射到同包的 `ConfigurationGroup`。例如，设 `PREFIX` 为插件配置类的 `@ConfigurationProperties` 前缀，返回 `Map.of(PREFIX, ConfigurationGroup.PUSH)` 就能把该配置节归到「推送」。九个固定分组的常量都是 `ConfigurationGroup` 的公开字段。

插件也可以创建自己的分组。例如，返回 `Map.of(PREFIX + ".archive", new ConfigurationGroup("archive", "归档", "场次存档的位置和保留时间。", false))`。最后一个参数为 `true` 时，分组列在目录分隔线之后，选中后直接显示组内字段。新分组在固定九组之后按首次申报顺序排列，一个插件申报多组时可用 `LinkedHashMap` 指定先后。

插件分组 id 必须符合 `[a-z][a-z0-9-]*`。设置页保留了 `ui`、`adv`、`members`、`ungrouped` 和所有以 `-advanced` 结尾的 id，使用这些名字或格式有误都会在启动时报出申报方和前缀。

多个前缀可以使用同一个分组 id。标题、说明和高级标记必须一致，包括与固定分组同 id 的情况。定义有差异时，程序会在启动时报出 id 和申报双方。两处登记同一前缀也会报错。

插件可注册 `org.frostnova.nova.core.plugin.console.RetiredConfigurationKeyContributor` Bean，申报撤销的键及提醒文字、撤销的前缀，以及迁移配置节的新旧前缀和叶子键改名说明。装有该插件时，核心会在启动完成后对命中的旧配置发出提醒。

插件要读写主配置文件 `application.yml` 时注入 `org.frostnova.nova.core.plugin.console.ConfigurationFile`：`write` 写前留备份，`writeWithoutBackup` 只给把明文凭据换成哈希写回用，不留含明文的副本。要改 `datasource.json` 里某个推送通道的设置时注入 `org.frostnova.nova.core.plugin.console.PushTargetStore`，改完有变化即写盘。核心里的 `org.frostnova.nova.core.config.ui.ConfigurationFileService`、`org.frostnova.nova.core.service.state.DatasourceChannelStore` 是它们的内部实现，直接引用仍能用，但不保证兼容，请改为注入上面两个接口。

插件可注册 `org.frostnova.nova.core.plugin.console.ConfigUiPermissionProvider` Bean，通过其内部类型 `Permission` 为自己的控制台接口申报成员访问权限。

| 旧全限定名 | 新全限定名 |
| --- | --- |
| `org.frostnova.nova.core.config.ui.BotConnectionContributor` | `org.frostnova.nova.core.plugin.console.BotConnectionContributor` |
| `org.frostnova.nova.core.config.ui.ConfigUiController.BASE_PATH` | `org.frostnova.nova.core.plugin.console.ConsolePaths.BASE_PATH` |
| `org.frostnova.nova.core.config.ui.ConfigUiOperationProvider` | `org.frostnova.nova.core.plugin.console.ConfigUiOperationProvider` |
| `org.frostnova.nova.core.config.ui.ConfigUiOperationProvider.Operation` | `org.frostnova.nova.core.plugin.console.ConfigUiOperationProvider.Operation` |
| `org.frostnova.nova.core.config.ui.ConfigUiPermissions.Access` | `org.frostnova.nova.core.plugin.console.Access` |
| `org.frostnova.nova.core.config.ui.ConfigUiPermissions.Subject` | `org.frostnova.nova.core.plugin.console.Subject` |
| `org.frostnova.nova.core.config.ui.ConfigurationGroupContributor` | `org.frostnova.nova.core.plugin.console.ConfigurationGroupContributor` |
| `org.frostnova.nova.core.config.ui.ConfigurationGroups.Group` | `org.frostnova.nova.core.plugin.console.ConfigurationGroup` |
| `org.frostnova.nova.core.config.ui.ConfigurationKeyAliasContributor` | `org.frostnova.nova.core.plugin.console.ConfigurationKeyAliasContributor` |
| `org.frostnova.nova.core.config.ui.PushTargetDirectory` | `org.frostnova.nova.core.plugin.console.PushTargetDirectory` |
| `org.frostnova.nova.core.config.ui.PushTargetDirectory.Friend` | `org.frostnova.nova.core.plugin.console.PushTargetDirectory.Friend` |
| `org.frostnova.nova.core.config.ui.PushTargetDirectory.Group` | `org.frostnova.nova.core.plugin.console.PushTargetDirectory.Group` |
| `org.frostnova.nova.core.config.ui.PushTargetDirectory.Snapshot` | `org.frostnova.nova.core.plugin.console.PushTargetDirectory.Snapshot` |
| `org.frostnova.nova.core.config.ui.PushTargetLookup` | `org.frostnova.nova.core.plugin.console.PushTargetLookup` |
| `org.frostnova.nova.core.config.ui.PushTargetLookup.Result` | `org.frostnova.nova.core.plugin.console.PushTargetLookup.Result` |
| `org.frostnova.nova.core.config.ui.RuntimeConfigurationApplierContributor` | `org.frostnova.nova.core.plugin.console.RuntimeConfigurationApplierContributor` |
| `org.frostnova.nova.core.config.ui.RuntimeConfigurationApplierContributor.BatchApplier` | `org.frostnova.nova.core.plugin.console.RuntimeConfigurationApplierContributor.BatchApplier` |
| `org.frostnova.nova.core.config.ui.auth.ConfigUiAccount` | `org.frostnova.nova.core.plugin.console.ConfigUiAccount` |
| `org.frostnova.nova.core.config.ui.auth.ConfigUiAccount.Role` | `org.frostnova.nova.core.plugin.console.ConfigUiAccount.Role` |
| `org.frostnova.nova.core.config.ui.auth.ConfigUiAccount.Status` | `org.frostnova.nova.core.plugin.console.ConfigUiAccount.Status` |
| `org.frostnova.nova.core.config.ui.page.ConsolePageProvider` | `org.frostnova.nova.core.plugin.console.ConsolePageProvider` |
| `org.frostnova.nova.core.config.ui.page.ConsolePageSlot` | `org.frostnova.nova.core.plugin.console.ConsolePageSlot` |
| `org.frostnova.nova.core.config.ui.vocab.ConsoleVocabulary` | `org.frostnova.nova.core.plugin.console.ConsoleVocabulary` |

## command

| 旧全限定名 | 新全限定名 |
| --- | --- |
| `org.frostnova.nova.core.command.CommandContext` | `org.frostnova.nova.core.plugin.command.CommandContext` |
| `org.frostnova.nova.core.command.CommandFallback` | `org.frostnova.nova.core.plugin.command.CommandFallback` |
| `org.frostnova.nova.core.command.CommandFollowUp` | `org.frostnova.nova.core.plugin.command.CommandFollowUp` |
| `org.frostnova.nova.core.command.CommandFollowUp.Claimed` | `org.frostnova.nova.core.plugin.command.CommandFollowUp.Claimed` |
| `org.frostnova.nova.core.command.CommandReply` | `org.frostnova.nova.core.plugin.command.CommandReply` |
| `org.frostnova.nova.core.command.GroupMessageCapability` | `org.frostnova.nova.core.plugin.command.GroupMessageCapability` |
| `org.frostnova.nova.core.command.NovaCommand` | `org.frostnova.nova.core.plugin.command.NovaCommand` |
| `org.frostnova.nova.core.command.NovaCommand.StreamerSelection` | `org.frostnova.nova.core.plugin.command.NovaCommand.StreamerSelection` |
| `org.frostnova.nova.core.command.SuperAdministratorResolver` | `org.frostnova.nova.core.plugin.command.SuperAdministratorResolver` |

## push

| 旧全限定名 | 新全限定名 |
| --- | --- |
| `org.frostnova.nova.core.handler.NovaEventHandler` | `org.frostnova.nova.core.plugin.push.NovaEventHandler` |
| `org.frostnova.nova.core.sender.AtAllPermissionResolver` | `org.frostnova.nova.core.plugin.push.AtAllPermissionResolver` |
| `org.frostnova.nova.core.sender.PlatformDeliveryGate` | `org.frostnova.nova.core.plugin.push.PlatformDeliveryGate` |
| `org.frostnova.nova.core.service.ReportDeliveryListener` | `org.frostnova.nova.core.plugin.push.ReportDeliveryListener` |
| `org.frostnova.nova.core.service.ReportDeliveryListener.Kind` | `org.frostnova.nova.core.plugin.push.ReportDeliveryListener.Kind` |
| `org.frostnova.nova.core.service.ReportDeliveryListener.Report` | `org.frostnova.nova.core.plugin.push.ReportDeliveryListener.Report` |
| `org.frostnova.nova.core.service.SessionMemberNames` | `org.frostnova.nova.core.plugin.push.SessionMemberNames` |

## report

| 旧全限定名 | 新全限定名 |
| --- | --- |
| `org.frostnova.nova.core.analytics.LiveDetail` | `org.frostnova.nova.core.plugin.report.LiveDetail` |
| `org.frostnova.nova.core.analytics.LiveHighlightFinder.Highlight` | `org.frostnova.nova.core.plugin.report.LiveHighlight` |
| `org.frostnova.nova.core.analytics.LiveMetricCatalog` | `org.frostnova.nova.core.plugin.report.LiveMetricCatalog` |
| `org.frostnova.nova.core.analytics.LiveMetricCatalog.Insights` | `org.frostnova.nova.core.plugin.report.LiveMetricCatalog.Insights` |
| `org.frostnova.nova.core.analytics.LiveMetricCatalog.Metric` | `org.frostnova.nova.core.plugin.report.LiveMetricCatalog.Metric` |
| `org.frostnova.nova.core.analytics.StreamerCalendar.Day` | `org.frostnova.nova.core.plugin.report.StreamerCalendarDay` |
| `org.frostnova.nova.core.analytics.StreamerCalendar.Result` | `org.frostnova.nova.core.plugin.report.StreamerCalendarResult` |
| `org.frostnova.nova.core.analytics.StreamerInsights.Comparison` | `org.frostnova.nova.core.plugin.report.StreamerComparison` |
| `org.frostnova.nova.core.analytics.StreamerInsights.Composition` | `org.frostnova.nova.core.plugin.report.StreamerComposition` |
| `org.frostnova.nova.core.analytics.StreamerInsights.Coverage` | `org.frostnova.nova.core.plugin.report.StreamerCoverage` |
| `org.frostnova.nova.core.analytics.StreamerInsights.Fans` | `org.frostnova.nova.core.plugin.report.StreamerFans` |
| `org.frostnova.nova.core.analytics.StreamerInsights.Range` | `org.frostnova.nova.core.plugin.report.StreamerRange` |
| `org.frostnova.nova.core.analytics.WeeklyReport` | `org.frostnova.nova.core.plugin.report.WeeklyReport` |
| `org.frostnova.nova.core.analytics.WeeklyReport.CalendarTotals` | `org.frostnova.nova.core.plugin.report.WeeklyReport.CalendarTotals` |
| `org.frostnova.nova.core.analytics.WeeklyReport.Card` | `org.frostnova.nova.core.plugin.report.WeeklyReport.Card` |
| `org.frostnova.nova.core.analytics.WeeklyReport.Data` | `org.frostnova.nova.core.plugin.report.WeeklyReport.Data` |
| `org.frostnova.nova.core.analytics.WeeklyReport.Day` | `org.frostnova.nova.core.plugin.report.WeeklyReport.Day` |
| `org.frostnova.nova.core.analytics.WeeklyReport.Preview` | `org.frostnova.nova.core.plugin.report.WeeklyReport.Preview` |
| `org.frostnova.nova.core.analytics.WeeklyReport.Session` | `org.frostnova.nova.core.plugin.report.WeeklyReport.Session` |
| `org.frostnova.nova.core.assistant.AssistantChartRenderer` | `org.frostnova.nova.core.plugin.report.AssistantChartRenderer` |
| `org.frostnova.nova.core.assistant.AssistantChartRenderer.Chart` | `org.frostnova.nova.core.plugin.report.AssistantChartRenderer.Chart` |
| `org.frostnova.nova.core.assistant.AssistantChartRenderer.ReferenceLine` | `org.frostnova.nova.core.plugin.report.AssistantChartRenderer.ReferenceLine` |
| `org.frostnova.nova.core.assistant.AssistantChartRenderer.Row` | `org.frostnova.nova.core.plugin.report.AssistantChartRenderer.Row` |
| `org.frostnova.nova.core.assistant.AssistantChartRenderer.Sketch` | `org.frostnova.nova.core.plugin.report.AssistantChartRenderer.Sketch` |
| `org.frostnova.nova.core.assistant.AssistantChartRenderer.SketchRejected` | `org.frostnova.nova.core.plugin.report.AssistantChartRenderer.SketchRejected` |
| `org.frostnova.nova.core.assistant.AssistantChartRenderer.Type` | `org.frostnova.nova.core.plugin.report.AssistantChartRenderer.Type` |
| `org.frostnova.nova.core.assistant.AssistantChartRenderer.Value` | `org.frostnova.nova.core.plugin.report.AssistantChartRenderer.Value` |
| `org.frostnova.nova.core.service.LiveReportRedrawer` | `org.frostnova.nova.core.plugin.report.LiveReportRedrawer` |
| `org.frostnova.nova.core.service.WeeklyReportLayout` | `org.frostnova.nova.core.plugin.report.WeeklyReportLayout` |
| `org.frostnova.nova.core.service.WeeklyReportRenderer` | `org.frostnova.nova.core.plugin.report.WeeklyReportRenderer` |

## data

插件要在运行状态文件 `state.json` 里存取自己的状态时注入 `org.frostnova.nova.core.plugin.data.StateStore`，用一个不与别人重名的命名空间：`write` 只改内存，由核心定时存盘、退出前再存一次，要立刻落盘时调 `save` 或 `trySave`。核心里的 `org.frostnova.nova.core.service.state.NovaStateStore` 是它的内部实现，直接引用仍能用，但不保证兼容，请改为注入这个接口。

| 旧全限定名 | 新全限定名 |
| --- | --- |
| `org.frostnova.nova.core.analytics.LiveGiftTotal` | `org.frostnova.nova.core.plugin.data.LiveGiftTotal` |
| `org.frostnova.nova.core.service.LiveDataService` | `org.frostnova.nova.core.plugin.data.LiveDataService` |
| `org.frostnova.nova.core.timeline.TimelineCategory` | `org.frostnova.nova.core.plugin.data.TimelineCategory` |
| `org.frostnova.nova.core.timeline.TimelineEvent` | `org.frostnova.nova.core.plugin.data.TimelineEvent` |
| `org.frostnova.nova.core.timeline.TimelineEvent.Builder` | `org.frostnova.nova.core.plugin.data.TimelineEvent.Builder` |
| `org.frostnova.nova.core.timeline.TimelineEvent.Level` | `org.frostnova.nova.core.plugin.data.TimelineEvent.Level` |
| `org.frostnova.nova.core.timeline.TimelineEventType` | `org.frostnova.nova.core.plugin.data.TimelineEventType` |
| `org.frostnova.nova.core.timeline.TimelineWriter` | `org.frostnova.nova.core.plugin.data.TimelineWriter` |

## health

| 旧全限定名 | 新全限定名 |
| --- | --- |
| `org.frostnova.nova.core.alert.AlertChannel` | `org.frostnova.nova.core.plugin.health.AlertChannel` |
| `org.frostnova.nova.core.alert.AlertChannel.SendResult` | `org.frostnova.nova.core.plugin.health.AlertChannel.SendResult` |
| `org.frostnova.nova.core.alert.AlertChannel.SendResult.Status` | `org.frostnova.nova.core.plugin.health.AlertChannel.SendResult.Status` |
| `org.frostnova.nova.core.alert.AlertRecipientField` | `org.frostnova.nova.core.plugin.health.AlertRecipientField` |
| `org.frostnova.nova.core.health.HealthProbe` | `org.frostnova.nova.core.plugin.health.HealthProbe` |
| `org.frostnova.nova.core.health.HealthProbe.Scope` | `org.frostnova.nova.core.plugin.health.HealthProbe.Scope` |
| `org.frostnova.nova.core.health.HealthStatus` | `org.frostnova.nova.core.plugin.health.HealthStatus` |
| `org.frostnova.nova.core.health.HealthStatus.Level` | `org.frostnova.nova.core.plugin.health.HealthStatus.Level` |

## account

| 旧全限定名 | 新全限定名 |
| --- | --- |
| `org.frostnova.nova.core.account.AccountLoginProvider` | `org.frostnova.nova.core.plugin.account.AccountLoginProvider` |
| `org.frostnova.nova.core.account.BotConnectionTester` | `org.frostnova.nova.core.plugin.account.BotConnectionTester` |
| `org.frostnova.nova.core.account.BotConnectionTester.Applied` | `org.frostnova.nova.core.plugin.account.BotConnectionTester.Applied` |
| `org.frostnova.nova.core.account.BotConnectionTester.ChannelSwitch` | `org.frostnova.nova.core.plugin.account.BotConnectionTester.ChannelSwitch` |
| `org.frostnova.nova.core.account.BotConnectionTester.Connection` | `org.frostnova.nova.core.plugin.account.BotConnectionTester.Connection` |
| `org.frostnova.nova.core.account.BotConnectionTester.Result` | `org.frostnova.nova.core.plugin.account.BotConnectionTester.Result` |

## http

| 旧全限定名 | 新全限定名 |
| --- | --- |
| `org.frostnova.nova.core.api.NovaApiCaller` | `org.frostnova.nova.core.plugin.http.NovaApiCaller` |
| `org.frostnova.nova.core.api.NovaApiException` | `org.frostnova.nova.core.plugin.http.NovaApiException` |
| `org.frostnova.nova.core.api.NovaApiProvider` | `org.frostnova.nova.core.plugin.http.NovaApiProvider` |
| `org.frostnova.nova.core.api.NovaApiRequest` | `org.frostnova.nova.core.plugin.http.NovaApiRequest` |
| `org.frostnova.nova.core.api.NovaApiRoute` | `org.frostnova.nova.core.plugin.http.NovaApiRoute` |
| `org.frostnova.nova.core.api.NovaApiRoute.Handler` | `org.frostnova.nova.core.plugin.http.NovaApiRoute.Handler` |
| `org.frostnova.nova.core.api.NovaApiScope` | `org.frostnova.nova.core.plugin.http.NovaApiScope` |
| `org.frostnova.nova.core.api.NovaApiToken` | `org.frostnova.nova.core.plugin.http.NovaApiToken` |

## config

所在模块为 `novacore`。

| 旧全限定名 | 新全限定名 |
| --- | --- |
| `org.frostnova.nova.core.config.ConfigDanger` | `org.frostnova.nova.core.plugin.config.ConfigDanger` |
| `org.frostnova.nova.core.properties.ConfigChoices` | `org.frostnova.nova.core.plugin.config.ConfigChoices` |
| `org.frostnova.nova.core.properties.ConfigEffect` | `org.frostnova.nova.core.plugin.config.ConfigEffect` |
| `org.frostnova.nova.core.properties.ConfigEffect.Effect` | `org.frostnova.nova.core.plugin.config.ConfigEffect.Effect` |
| `org.frostnova.nova.core.properties.ConfigFormat` | `org.frostnova.nova.core.plugin.config.ConfigFormat` |
| `org.frostnova.nova.core.properties.ConfigFormat.Format` | `org.frostnova.nova.core.plugin.config.ConfigFormat.Format` |
| `org.frostnova.nova.core.properties.ConfigLabel` | `org.frostnova.nova.core.plugin.config.ConfigLabel` |
| `org.frostnova.nova.core.properties.ConfigLevel` | `org.frostnova.nova.core.plugin.config.ConfigLevel` |
| `org.frostnova.nova.core.properties.ConfigLevel.Level` | `org.frostnova.nova.core.plugin.config.ConfigLevel.Level` |
| `org.frostnova.nova.core.properties.ConfigSummary` | `org.frostnova.nova.core.plugin.config.ConfigSummary` |

## datasource

所在模块为 `novacore`。

| 旧全限定名 | 新全限定名 |
| --- | --- |
| `org.frostnova.nova.core.datasource.DataSource` | `org.frostnova.nova.core.plugin.datasource.DataSource` |
| `org.frostnova.nova.core.datasource.DataSourceService` | `org.frostnova.nova.core.plugin.datasource.DataSourceService` |
| `org.frostnova.nova.core.datasource.DataSourceService.StreamerWithFans` | `org.frostnova.nova.core.plugin.datasource.DataSourceService.StreamerWithFans` |
| `org.frostnova.nova.core.datasource.DataSourceServiceConfig` | `org.frostnova.nova.core.plugin.datasource.DataSourceServiceConfig` |

## 核心内部服务

这些类属于核心内部实现。直接引用它们的插件需要按下表更新类型引用并重新编译。

| 旧全限定名 | 新全限定名 |
| --- | --- |
| `org.frostnova.nova.core.service.AtSubscriptionService` | `org.frostnova.nova.core.service.state.AtSubscriptionService` |
| `org.frostnova.nova.core.service.ChannelSettingsMigration` | `org.frostnova.nova.core.service.state.ChannelSettingsMigration` |
| `org.frostnova.nova.core.service.DatasourceChannelStore` | `org.frostnova.nova.core.service.state.DatasourceChannelStore` |
| `org.frostnova.nova.core.service.NovaStateStore` | `org.frostnova.nova.core.service.state.NovaStateStore` |
| `org.frostnova.nova.core.service.RevenueVisibilityService` | `org.frostnova.nova.core.service.state.RevenueVisibilityService` |
| `org.frostnova.nova.core.service.SessionKey` | `org.frostnova.nova.core.service.state.SessionKey` |
| `org.frostnova.nova.core.service.SessionQuietHoursService` | `org.frostnova.nova.core.service.state.SessionQuietHoursService` |
| `org.frostnova.nova.core.service.SessionSettingsTypeMigration` | `org.frostnova.nova.core.service.state.SessionSettingsTypeMigration` |
| `org.frostnova.nova.core.service.UserBindingService` | `org.frostnova.nova.core.service.state.UserBindingService` |
| `org.frostnova.nova.core.service.AutoSaveIntervalListener` | `org.frostnova.nova.core.service.live.AutoSaveIntervalListener` |
| `org.frostnova.nova.core.service.DefaultLiveDataService` | `org.frostnova.nova.core.service.live.DefaultLiveDataService` |
| `org.frostnova.nova.core.service.LiveDetailArchive` | `org.frostnova.nova.core.service.live.LiveDetailArchive` |
| `org.frostnova.nova.core.service.LiveInterventionTracker` | `org.frostnova.nova.core.service.live.LiveInterventionTracker` |
| `org.frostnova.nova.core.service.LiveRoomInfoHistory` | `org.frostnova.nova.core.service.live.LiveRoomInfoHistory` |
| `org.frostnova.nova.core.service.LiveSessionArchive` | `org.frostnova.nova.core.service.live.LiveSessionArchive` |
| `org.frostnova.nova.core.service.LiveSessionDetailArchiver` | `org.frostnova.nova.core.service.live.LiveSessionDetailArchiver` |
| `org.frostnova.nova.core.service.LiveSessionRecovery` | `org.frostnova.nova.core.service.live.LiveSessionRecovery` |
| `org.frostnova.nova.core.service.StreamerSnapshotArchive` | `org.frostnova.nova.core.service.live.StreamerSnapshotArchive` |
| `org.frostnova.nova.core.service.StreamerCalendarService` | `org.frostnova.nova.core.service.streamer.StreamerCalendarService` |
| `org.frostnova.nova.core.service.StreamerDirectory` | `org.frostnova.nova.core.service.streamer.StreamerDirectory` |
| `org.frostnova.nova.core.service.StreamerNames` | `org.frostnova.nova.core.service.streamer.StreamerNames` |
| `org.frostnova.nova.core.service.AtAllQuotaService` | `org.frostnova.nova.core.service.push.AtAllQuotaService` |
| `org.frostnova.nova.core.service.HandlerPackageNames` | `org.frostnova.nova.core.service.push.HandlerPackageNames` |
| `org.frostnova.nova.core.service.NovaEventHandlerService` | `org.frostnova.nova.core.service.push.NovaEventHandlerService` |
| `org.frostnova.nova.core.service.NovaSenderService` | `org.frostnova.nova.core.service.push.NovaSenderService` |
| `org.frostnova.nova.core.service.PushTemplateDefaults` | `org.frostnova.nova.core.service.push.PushTemplateDefaults` |
| `org.frostnova.nova.core.service.ReportPaletteSettings` | `org.frostnova.nova.core.service.push.ReportPaletteSettings` |
| `org.frostnova.nova.core.service.LiveReportDeliveryService` | `org.frostnova.nova.core.service.report.LiveReportDeliveryService` |
| `org.frostnova.nova.core.service.WeeklyReportContentService` | `org.frostnova.nova.core.service.report.WeeklyReportContentService` |
| `org.frostnova.nova.core.service.WeeklyReportDeliveryService` | `org.frostnova.nova.core.service.report.WeeklyReportDeliveryService` |
| `org.frostnova.nova.core.service.WeeklyReportDeliveryStore` | `org.frostnova.nova.core.service.report.WeeklyReportDeliveryStore` |
| `org.frostnova.nova.core.service.NovaMailService` | `org.frostnova.nova.core.alert.NovaMailService` |

## 其他核心内部类型

以下类型不在插件可引用的范围内，也不保证兼容。下表供直接引用过这些类型的插件作者查找去向。

### 配置前缀 `NovaBotPrefixes`

`org.frostnova.nova.core.properties.NovaBotPrefixes` 现在只保留 `CORE`。

| 6.2.2 的常量 | 现在的位置 |
| --- | --- |
| `NovaBotPrefixes.EVENT_STREAM` | 随对外事件输出功能撤下 |
| `NovaBotPrefixes.BILIBILI` | `nova-bilibili` 的 `org.frostnova.nova.bilibili.config.BilibiliConfigurationGroups.PREFIX`（私有常量），同一前缀也用于 `NovaBilibiliProperties` 的 `@ConfigurationProperties` |
| `NovaBotPrefixes.ADAPTER` | `nova-onebot-adapter` 的 `org.frostnova.nova.adapter.onebot.config.OneBotPrefixes.ADAPTER` |
| `NovaBotPrefixes.ADAPTER_ALERT` | `nova-onebot-adapter` 的 `org.frostnova.nova.adapter.onebot.config.OneBotPrefixes.ADAPTER_ALERT` |
| `NovaBotPrefixes.ADAPTER_NAPCAT` | `nova-onebot-adapter` 的 `org.frostnova.nova.adapter.onebot.config.OneBotPrefixes.ADAPTER_NAPCAT` |
| `NovaBotPrefixes.NAPCAT_EXT` | `nova-onebot-adapter` 的 `org.frostnova.nova.adapter.onebot.config.OneBotPrefixes.NAPCAT_EXT` |

### 配置总表 `NovaCoreProperties`

原来的内部类拆成 `org.frostnova.nova.core.config` 包里的独立类。源码里通过总表的 getter 取值的写法不受影响，例如 `properties.getPush()`，显式引用旧类型时才需要更新类型名。

| 6.2.2 的写法 | 新全限定名 |
| --- | --- |
| `NovaCoreProperties.Push` | `org.frostnova.nova.core.config.PushProperties` |
| `NovaCoreProperties.Alert` | `org.frostnova.nova.core.config.AlertProperties` |
| `NovaCoreProperties.Paint` | `org.frostnova.nova.core.config.PaintProperties` |
| `NovaCoreProperties.Exec` | `org.frostnova.nova.core.config.ExecProperties` |
| `NovaCoreProperties.ExecRule` | `org.frostnova.nova.core.config.ExecRuleProperties` |
| `NovaCoreProperties.Command` | `org.frostnova.nova.core.config.CommandProperties` |
| `NovaCoreProperties.Mail` | `org.frostnova.nova.core.config.CoreMailProperties` |
| `NovaCoreProperties.Timeline` | `org.frostnova.nova.core.config.TimelineProperties` |

### 控制台控制器 `ConfigUiController`

`org.frostnova.nova.core.config.ui.ConfigUiController` 仍负责设置字段、设置值和会话检查。其余职责中的下列部分已拆到同包的控制器。

| 新控制器 | 职责 |
| --- | --- |
| `ConfigUiAccountLoginController` | 平台账号的登录状态、扫码登录和退出 |
| `ConfigUiBotConnectionController` | 初始设置中的机器人连接查询、测试和保存 |
| `ConfigUiDatasourceController` | 可用直播平台清单、推送配置及按主播读写配置 |
| `ConfigUiPageController` | 控制台页面、静态资源、插件页面清单和界面用语 |
| `ConfigUiStatusController` | 控制台状态与健康自检、版本更新提醒 |
| `ConfigUiTestMessageController` | 向会话发送测试消息 |

拆出的功能现在用各自的控制器类名写日志。按类名筛日志时，请改用表中对应的类名。
