package org.frostnova.nova.core.config.ui;

import org.frostnova.nova.core.plugin.console.BotConnectionContributor;
import org.frostnova.nova.core.plugin.console.ConfigurationGroupContributor;
import org.frostnova.nova.core.plugin.console.ConfigurationKeyAliasContributor;
import org.frostnova.nova.core.plugin.console.RuntimeConfigurationApplierContributor;
import org.frostnova.nova.core.plugin.account.AccountLoginProvider;
import org.frostnova.nova.core.plugin.account.BotConnectionTester;
import org.frostnova.nova.core.plugin.health.AlertChannel;
import org.frostnova.nova.core.alert.AlertService;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.config.SettingsAppliedListener;
import org.frostnova.nova.core.config.StandbyBoundConfig;
import org.frostnova.nova.core.config.ui.auth.ConfigUiAuthService;
import org.frostnova.nova.core.plugin.console.ConsolePageProvider;
import org.frostnova.nova.core.plugin.console.ConsoleVocabulary;
import org.frostnova.nova.core.datasource.AbstractDataSource;
import org.frostnova.nova.core.datasource.DataSourceServiceRegistry;
import org.frostnova.nova.core.plugin.health.HealthProbe;
import org.frostnova.nova.core.sender.NovaMessageSender;
import org.frostnova.nova.core.sender.PushGate;
import org.frostnova.nova.core.plugin.data.LiveDataService;
import org.frostnova.nova.core.service.live.LiveSessionArchive;
import org.frostnova.nova.core.service.push.NovaEventHandlerService;
import org.frostnova.nova.core.service.push.NovaSenderService;
import org.frostnova.nova.core.service.push.PushTemplateDefaults;
import org.frostnova.nova.core.service.streamer.StreamerNames;
import org.frostnova.nova.core.timeline.TimelineStore;
import org.frostnova.nova.core.plugin.data.TimelineWriter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.info.BuildProperties;
import org.springframework.context.ApplicationContext;

import java.time.Clock;
import java.util.Collection;
import java.util.List;
import java.util.stream.Stream;

import static org.mockito.Mockito.mock;

/** Builds a console controller with only the dependencies a test needs to supply. */
public final class ConfigUiControllerFixture {
    private final NovaCoreProperties properties;
    // Use real resolvers with an empty context so their annotation handling is available.
    private final ApplicationContext emptyContext = mock(ApplicationContext.class);
    private ConfigurationMetadataService metadataService = mock(ConfigurationMetadataService.class);
    private ConfigurationFileService fileService = mock(ConfigurationFileService.class);
    private AbstractDataSource dataSource = mock(AbstractDataSource.class);
    private ObjectProvider<HealthProbe> healthProbes = emptyProvider(HealthProbe.class);
    private ConfigurationValidator validator = mock(ConfigurationValidator.class);
    private NovaSenderService senderService = mock(NovaSenderService.class);
    private NovaMessageSender messageSender = mock(NovaMessageSender.class);
    private ObjectProvider<AccountLoginProvider> loginProviders = emptyProvider(AccountLoginProvider.class);
    private NovaEventHandlerService handlerService = mock(NovaEventHandlerService.class);
    private ConfigurationLevelResolver levelResolver = mock(ConfigurationLevelResolver.class);
    private ConfigurationLabelResolver labelResolver = new ConfigurationLabelResolver(emptyContext);
    private ConfigurationEffectResolver effectResolver = new ConfigurationEffectResolver(emptyContext);
    private ConfigurationDangerResolver dangerResolver = new ConfigurationDangerResolver(emptyContext);
    private RuntimeConfigurationApplier runtimeApplier;
    private ObjectProvider<BotConnectionTester> connectionTesters = emptyProvider(BotConnectionTester.class);
    private ObjectProvider<BuildProperties> buildProperties = emptyProvider(BuildProperties.class);
    private PushGate pushGate = mock(PushGate.class);
    private LiveDataService liveDataService = mock(LiveDataService.class);
    private TimelineStore timeline = mock(TimelineStore.class);
    private ConfigUiAuthService authService = mock(ConfigUiAuthService.class);
    private PushTemplateDefaults templateDefaults = new PushTemplateDefaults(new NovaCoreProperties());
    private UpdateCheckService updateCheck = mock(UpdateCheckService.class);
    private ObjectProvider<ConfigurationGroupContributor> groupContributors = emptyProvider(ConfigurationGroupContributor.class);
    private ObjectProvider<ConfigurationKeyAliasContributor> aliasContributors = emptyProvider(ConfigurationKeyAliasContributor.class);
    private AlertService alertService;
    private ObjectProvider<BotConnectionContributor> botConnections = emptyProvider(BotConnectionContributor.class);
    private Clock backupClock = Clock.systemDefaultZone();

    private ConfigUiControllerFixture(NovaCoreProperties properties) {
        this.properties = properties;
        runtimeApplier = runtimeApplier(properties).build();
        alertService = new AlertService(properties, emptyProvider(AlertChannel.class), TimelineWriter.NONE);
    }

    public static ConfigUiControllerFixture builder(NovaCoreProperties properties) {
        return new ConfigUiControllerFixture(properties);
    }

    public ConfigUiControllerFixture metadataService(ConfigurationMetadataService metadataService) {
        this.metadataService = metadataService;
        return this;
    }

    public ConfigUiControllerFixture fileService(ConfigurationFileService fileService) {
        this.fileService = fileService;
        return this;
    }

    public ConfigUiControllerFixture dataSource(AbstractDataSource dataSource) {
        this.dataSource = dataSource;
        return this;
    }

    public ConfigUiControllerFixture healthProbes(ObjectProvider<HealthProbe> healthProbes) {
        this.healthProbes = healthProbes;
        return this;
    }

    public ConfigUiControllerFixture validator(ConfigurationValidator validator) {
        this.validator = validator;
        return this;
    }

    public ConfigUiControllerFixture senderService(NovaSenderService senderService) {
        this.senderService = senderService;
        return this;
    }

    public ConfigUiControllerFixture messageSender(NovaMessageSender messageSender) {
        this.messageSender = messageSender;
        return this;
    }

    public ConfigUiControllerFixture loginProviders(ObjectProvider<AccountLoginProvider> loginProviders) {
        this.loginProviders = loginProviders;
        return this;
    }

    public ConfigUiControllerFixture handlerService(NovaEventHandlerService handlerService) {
        this.handlerService = handlerService;
        return this;
    }

    public ConfigUiControllerFixture levelResolver(ConfigurationLevelResolver levelResolver) {
        this.levelResolver = levelResolver;
        return this;
    }

    public ConfigUiControllerFixture labelResolver(ConfigurationLabelResolver labelResolver) {
        this.labelResolver = labelResolver;
        return this;
    }

    public ConfigUiControllerFixture effectResolver(ConfigurationEffectResolver effectResolver) {
        this.effectResolver = effectResolver;
        return this;
    }

    public ConfigUiControllerFixture dangerResolver(ConfigurationDangerResolver dangerResolver) {
        this.dangerResolver = dangerResolver;
        return this;
    }

    public ConfigUiControllerFixture runtimeApplier(RuntimeConfigurationApplier runtimeApplier) {
        this.runtimeApplier = runtimeApplier;
        return this;
    }

    public ConfigUiControllerFixture connectionTesters(ObjectProvider<BotConnectionTester> connectionTesters) {
        this.connectionTesters = connectionTesters;
        return this;
    }

    public ConfigUiControllerFixture buildProperties(ObjectProvider<BuildProperties> buildProperties) {
        this.buildProperties = buildProperties;
        return this;
    }

    public ConfigUiControllerFixture pushGate(PushGate pushGate) {
        this.pushGate = pushGate;
        return this;
    }

    public ConfigUiControllerFixture liveDataService(LiveDataService liveDataService) {
        this.liveDataService = liveDataService;
        return this;
    }

    public ConfigUiControllerFixture timeline(TimelineStore timeline) {
        this.timeline = timeline;
        return this;
    }

    public ConfigUiControllerFixture authService(ConfigUiAuthService authService) {
        this.authService = authService;
        return this;
    }

    public ConfigUiControllerFixture templateDefaults(PushTemplateDefaults templateDefaults) {
        this.templateDefaults = templateDefaults;
        return this;
    }

    public ConfigUiControllerFixture updateCheck(UpdateCheckService updateCheck) {
        this.updateCheck = updateCheck;
        return this;
    }

    public ConfigUiControllerFixture groupContributors(ObjectProvider<ConfigurationGroupContributor> groupContributors) {
        this.groupContributors = groupContributors;
        return this;
    }

    public ConfigUiControllerFixture aliasContributors(ObjectProvider<ConfigurationKeyAliasContributor> aliasContributors) {
        this.aliasContributors = aliasContributors;
        return this;
    }

    public ConfigUiControllerFixture alertService(AlertService alertService) {
        this.alertService = alertService;
        return this;
    }

    public ConfigUiControllerFixture botConnections(ObjectProvider<BotConnectionContributor> botConnections) {
        this.botConnections = botConnections;
        return this;
    }

    public ConfigUiControllerFixture backupClock(Clock backupClock) {
        this.backupClock = backupClock;
        return this;
    }

    public ConfigUiController build() {
        return new ConfigUiController(
                metadataService,
                fileService,
                properties,
                levelResolver,
                labelResolver,
                effectResolver,
                dangerResolver,
                runtimeApplier,
                connectionTesters,
                authService,
                ConfigurationGroups.of(groupContributors.orderedStream().toList()),
                aliasContributors);
    }

    public ConfigUiStatusController buildStatus() {
        return new ConfigUiStatusController(
                properties,
                dataSource,
                healthProbes,
                senderService,
                messageSender,
                fileService,
                runtimeApplier,
                connectionTesters,
                buildProperties,
                pushGate,
                liveDataService,
                timeline,
                authService,
                updateCheck,
                alertService,
                new StreamerNames(new LiveSessionArchive(properties)));
    }

    public ConfigUiPageController buildPage() {
        return new ConfigUiPageController(
                emptyProvider(ConsolePageProvider.class),
                emptyProvider(ConsoleVocabulary.class),
                buildProperties,
                properties);
    }

    public ConfigUiDatasourceController buildDatasource() {
        return new ConfigUiDatasourceController(
                properties,
                dataSource,
                validator,
                senderService,
                handlerService,
                mock(DataSourceServiceRegistry.class),
                timeline,
                templateDefaults,
                backupClock);
    }

    public ConfigUiAccountLoginController buildAccountLogin() {
        return new ConfigUiAccountLoginController(loginProviders);
    }

    public ConfigUiTestMessageController buildTestMessage() {
        return new ConfigUiTestMessageController(messageSender);
    }

    public ConfigUiBotConnectionController buildBotConnection() {
        return new ConfigUiBotConnectionController(connectionTesters, botConnections, fileService);
    }

    private static <T> ObjectProvider<T> emptyProvider(Class<T> type) {
        return new StaticListableBeanFactory().getBeanProvider(type);
    }

    public static RuntimeApplierBuilder runtimeApplier(NovaCoreProperties properties) {
        return new RuntimeApplierBuilder(properties);
    }

    /** Builds a real runtime applier for configuration save tests. */
    public static final class RuntimeApplierBuilder {
        private final NovaCoreProperties properties;
        private List<RuntimeConfigurationApplierContributor> contributors = List.of();
        private ConfigurationFileService fileService;
        private TimelineWriter timeline = TimelineWriter.NONE;
        private List<SettingsAppliedListener> listeners = List.of();

        private RuntimeApplierBuilder(NovaCoreProperties properties) {
            this.properties = properties;
        }

        public RuntimeApplierBuilder listeners(SettingsAppliedListener... listeners) {
            this.listeners = List.of(listeners);
            return this;
        }

        public RuntimeApplierBuilder contributors(Collection<RuntimeConfigurationApplierContributor> contributors) {
            this.contributors = List.copyOf(contributors);
            return this;
        }

        public RuntimeApplierBuilder configFile(ConfigurationFileService fileService) {
            this.fileService = fileService;
            return this;
        }

        public RuntimeApplierBuilder timeline(TimelineWriter timeline) {
            this.timeline = timeline;
            return this;
        }

        public RuntimeConfigurationApplier build() {
            return new RuntimeConfigurationApplier(properties, providerOf(contributors), fileService, timeline,
                    emptyProvider(StandbyBoundConfig.class), providerOf(listeners));
        }

        private static <T> ObjectProvider<T> providerOf(List<T> values) {
            return new ObjectProvider<>() {
                @Override
                public Stream<T> orderedStream() {
                    return values.stream();
                }
            };
        }
    }
}
