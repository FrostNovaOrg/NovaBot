package org.frostnova.nova.core.config.ui;

import org.frostnova.nova.core.plugin.console.BotConnectionContributor;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.properties.DatasourceProperties;
import org.frostnova.nova.core.plugin.data.TimelineWriter;
import org.springframework.beans.BeanUtils;
import org.springframework.util.ReflectionUtils;

import java.lang.reflect.Constructor;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Collection;
import java.util.List;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/** Builds a file service on a test-owned configuration path. */
public final class ConfigurationFileServiceFixture {
    private static final Constructor<ConfigurationFileService> CONSTRUCTOR = productionConstructor();

    private final Path path;
    private Supplier<String> initialContent;
    private int backupKeep = TimestampedFileBackup.DEFAULT_KEEP;
    private Clock backupClock = Clock.systemDefaultZone();
    private TimelineWriter timeline = TimelineWriter.NONE;
    private Collection<BotConnectionContributor> contributors = List.of();

    private ConfigurationFileServiceFixture(Path path) {
        this.path = path;
    }

    public static ConfigurationFileService configFiles(Path path) {
        return builder(path).build();
    }

    public static ConfigurationFileServiceFixture builder(Path path) {
        return new ConfigurationFileServiceFixture(path);
    }

    public ConfigurationFileServiceFixture initialContent(Supplier<String> initialContent) {
        this.initialContent = initialContent;
        return this;
    }

    public ConfigurationFileServiceFixture backupKeep(int backupKeep) {
        this.backupKeep = backupKeep;
        return this;
    }

    public ConfigurationFileServiceFixture backupClock(Clock backupClock) {
        this.backupClock = backupClock;
        return this;
    }

    public ConfigurationFileServiceFixture timeline(TimelineWriter timeline) {
        this.timeline = timeline;
        return this;
    }

    public ConfigurationFileServiceFixture contributors(Collection<BotConnectionContributor> contributors) {
        this.contributors = contributors;
        return this;
    }

    public ConfigurationFileService build() {
        var content = initialContent;
        if (content == null) {
            var blankMeansAbsent = ConfigurationFileService.mergeBlankMeansAbsent(contributors);
            content = () -> ConfigurationTemplate.render(new ConfigurationMetadataService().getFields(),
                    ConfigurationPropertyFields.values(List.of(new NovaCoreProperties(), new DatasourceProperties())),
                    blankMeansAbsent);
        }
        int keep = backupKeep;
        return BeanUtils.instantiateClass(CONSTRUCTOR, path, content, (IntSupplier) () -> keep,
                backupClock, timeline, contributors, new ConfigurationMetadataService());
    }

    private static Constructor<ConfigurationFileService> productionConstructor() {
        // Spring fixes the path to application.yml. Use the same initialization with the test's path.
        try {
            return ReflectionUtils.accessibleConstructor(ConfigurationFileService.class,
                    Path.class, Supplier.class, IntSupplier.class, Clock.class, TimelineWriter.class,
                    Collection.class, ConfigurationMetadataService.class);
        } catch (NoSuchMethodException e) {
            throw new ExceptionInInitializerError(e);
        }
    }
}
