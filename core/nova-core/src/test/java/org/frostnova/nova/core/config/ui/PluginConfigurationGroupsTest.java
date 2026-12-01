package org.frostnova.nova.core.config.ui;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.config.ui.ConfigurationMetadataService.ConfigurationField;
import org.frostnova.nova.core.plugin.console.ConfigurationGroup;
import org.frostnova.nova.core.plugin.console.ConfigurationGroupContributor;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PluginConfigurationGroupsTest {
    private static final ConfigurationGroup ARCHIVE = new ConfigurationGroup("archive", "归档", "场次存档。", false);
    private static final ConfigurationGroup EXPORT = new ConfigurationGroup("export", "导出", "导出格式。", true);

    @Test
    void schemaIncludesPluginGroupsAndTheirFields() {
        var providers = new StaticListableBeanFactory();
        providers.addBean("archivePlugin", (ConfigurationGroupContributor) () -> Map.of("example.archive", ARCHIVE));
        providers.addBean("exportPlugin", (ConfigurationGroupContributor) () -> {
            var prefixes = new LinkedHashMap<String, ConfigurationGroup>();
            prefixes.put("example.export", EXPORT);
            prefixes.put("example.storage", new ConfigurationGroup("archive", "归档", "场次存档。", false));
            prefixes.put("example.unused", new ConfigurationGroup("unused", "预览", "预览样式。", false));
            return prefixes;
        });
        var metadata = mock(ConfigurationMetadataService.class);
        when(metadata.getFields()).thenReturn(List.of(field("example.export.format"), field("example.storage.days"),
                field("example.archive.path")));
        var controller = ConfigUiControllerFixture.builder(new NovaCoreProperties())
                .groupContributors(providers.getBeanProvider(ConfigurationGroupContributor.class))
                .metadataService(metadata).build();

        JSONObject schema = controller.schema();
        assertTrue(schema.getBooleanValue("success"));
        JSONArray groups = schema.getJSONArray("groups");
        assertEquals(12, groups.size());
        assertGroup(groups, 9, ARCHIVE, List.of("example.archive.path", "example.storage.days"));
        assertGroup(groups, 10, EXPORT, List.of("example.export.format"));
        assertTrue(groups.getJSONObject(11).getJSONArray("fields").isEmpty());
        assertEquals(schema.toJSONString(), controller.schema().toJSONString());
    }

    private static ConfigurationField field(String name) {
        return new ConfigurationField(name, "java.lang.String", "", "");
    }

    private static void assertGroup(JSONArray groups, int order, ConfigurationGroup expected, List<String> fields) {
        JSONObject group = groups.getJSONObject(order);
        assertEquals(order, group.getIntValue("order"));
        assertEquals(expected.id(), group.getString("group"));
        assertEquals(expected.title(), group.getString("title"));
        assertEquals(expected.description(), group.getString("description"));
        assertEquals(expected.advanced(), group.getBoolean("advanced"));
        assertEquals(fields, group.getJSONArray("fields").toList(JSONObject.class).stream()
                .map(item -> item.getString("name")).toList());
    }

    private record ArchivePlugin() implements ConfigurationGroupContributor {
        public Map<String, ConfigurationGroup> prefixes() {
            return Map.of("example.archive", ARCHIVE);
        }
    }

    private record ExportPlugin(ConfigurationGroup group) implements ConfigurationGroupContributor {
        public Map<String, ConfigurationGroup> prefixes() {
            return Map.of("example.export", group);
        }
    }

    @Test
    void conflictingGroupIdsPreventStartup() {
        for (ConfigurationGroup conflict : List.of(
                new ConfigurationGroup("archive", "历史", ARCHIVE.description(), false),
                new ConfigurationGroup("archive", ARCHIVE.title(), "导出历史。", false),
                new ConfigurationGroup("archive", ARCHIVE.title(), ARCHIVE.description(), true),
                new ConfigurationGroup("push", "外发", "推送到外部。", false))) {
            try (var context = new AnnotationConfigApplicationContext()) {
                context.registerBean(ArchivePlugin.class, ArchivePlugin::new);
                context.registerBean(ExportPlugin.class, () -> new ExportPlugin(conflict));
                context.register(ConfigurationGroups.class);
                var failure = assertThrows(BeanCreationException.class, context::refresh);
                String message = failure.getMostSpecificCause().getMessage();
                assertTrue(message.contains(conflict.id()), message);
                assertTrue(message.contains(conflict.id().equals("push") ? "核心" : "ArchivePlugin"), message);
                assertTrue(message.contains("ExportPlugin"), message);
            }
        }
    }

    @Test
    void pluginFieldsAppearInNavigationAndContent() throws IOException, InterruptedException {
        FrontendFixture.runFromModule("src/test/resources/frontend/settings-plugin-groups.mjs", "插件设置分组");
    }
}
