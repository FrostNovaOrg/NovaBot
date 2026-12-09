package org.frostnova.nova.core.config.ui;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.plugin.console.ConfigUiAccount;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(OutputCaptureExtension.class)
class ConfigUiNavLinksTest {
    private static final String KEY = "novabot.core.config-ui.nav-links";
    private static final ConfigUiAccount ADMIN = ConfigUiAccount.local(Instant.EPOCH);
    private static final ConfigUiAccount MEMBER = new ConfigUiAccount("member", ConfigUiAccount.Role.MEMBER,
            ConfigUiAccount.Status.ENABLED, "成员", null, null, null, List.of(), Instant.EPOCH, null, true);
    @TempDir Path directory;

    /** 配了两条入口却没有下发，或只有管理员收到。 */
    @Test
    void configuredLinksReachAdminAndMember() throws Exception {
        MockMvc mvc = pages(bound(List.of(" 服务首页 | https://example.invalid/", "服务状态|http://status.example.invalid:8080")));
        var expected = List.of(link("服务首页", "https://example.invalid/"), link("服务状态", "http://status.example.invalid:8080"));
        assertEquals(expected, navLinks(mvc, ADMIN));
        assertEquals(expected, navLinks(mvc, MEMBER));
    }

    /** 手写配置中的无效行混入回包，挤掉合格行，或对同一行反复记警告。 */
    @Test
    void malformedAndExcessLinksAreSkippedAndWarnedOnce(CapturedOutput output) throws Exception {
        String longestUrl = "https://example.invalid/";
        longestUrl += "🌐".repeat(512 - longestUrl.length());
        String longestName = "站".repeat(16);
        List<String> invalid = List.of("脚本|javascript:alert(1)", "数据|data:text/html,…", "无协议|//example.invalid",
                "凭据|https://user:pass@example.invalid", "文件|ftp://example.invalid", "长地址|" + longestUrl + "x",
                longestName + "站|https://example.invalid", "控\t制|https://example.invalid",
                " |https://example.invalid", "无主机|https:///path", "少分隔符");
        var lines = new ArrayList<>(invalid);
        lines.add(1, longestName + "|" + longestUrl);
        var expected = new ArrayList<>(List.of(link(longestName, longestUrl)));
        for (int i = 2; i <= 9; i++) {
            String name = "站点 " + i;
            String url = "https://example.invalid/" + i;
            lines.add(name + "|" + url);
            if (i <= 8) expected.add(link(name, url));
        }
        MockMvc mvc = pages(bound(lines));
        assertEquals(expected, navLinks(mvc, ADMIN));
        assertEquals(expected, navLinks(mvc, MEMBER));
        assertEquals(invalid.size() + 1L, output.getAll().lines()
                .filter(line -> line.contains("WARN") && line.contains(KEY)).count());
        for (int i = 1; i <= lines.size(); i++) {
            if (i == 2 || (i > invalid.size() + 1 && i < lines.size())) continue;
            String lineNumber = "第 " + i + " 行";
            assertEquals(1L, output.getAll().lines()
                    .filter(line -> line.contains(KEY) && line.contains(lineNumber)).count(), lineNumber);
        }
    }

    /** 手写配置下发无效端口，或丢掉省略端口及使用边界端口的链接。 */
    @Test
    void invalidPortsAreSkippedAndWarnedOnce(CapturedOutput output) throws Exception {
        MockMvc mvc = pages(bound(List.of(
                "下限|http://example.invalid:1/",
                "零端口|http://example.invalid:0/",
                "越界端口|http://example.invalid:65536/",
                "非数字端口|http://example.invalid:abc/",
                "空端口|http://example.invalid:/",
                "上限|https://[::1]:65535/",
                "省略端口|https://[::1]/状态")));
        var expected = List.of(link("下限", "http://example.invalid:1/"), link("上限", "https://[::1]:65535/"),
                link("省略端口", "https://[::1]/状态"));
        assertEquals(expected, navLinks(mvc, ADMIN));
        assertEquals(expected, navLinks(mvc, MEMBER));
        for (int i = 2; i <= 5; i++) {
            String lineNumber = "第 " + i + " 行";
            assertEquals(1L, output.getAll().lines()
                    .filter(line -> line.contains("WARN") && line.contains(KEY) && line.contains(lineNumber)).count(),
                    lineNumber);
        }
    }

    /** 保存时收下无效端口，或报错未指出出错行。 */
    @ParameterizedTest
    @ValueSource(strings = {"0", "65536", "abc", ""})
    void invalidPortSaveReportsTheLine(String port) throws Exception {
        MockMvc mvc = settingsAndPages(new NovaCoreProperties());
        Path file = directory.resolve("application.yml");
        String before = Files.readString(file);
        mvc.perform(save("有效|https://example.invalid/\n\n坏端口|http://example.invalid:" + port + "/"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.issues[0]", containsString("第 3 行")));
        assertEquals(before, Files.readString(file));
    }

    /** 中文主机名进入回包，或日志未提示转换，或转换后的主机名被误拒。 */
    @Test
    void unicodeHostIsSkippedWithConversionHint(CapturedOutput output) throws Exception {
        MockMvc mvc = pages(bound(List.of("中文域名|https://例子.测试/", "转换后的域名|https://xn--fsqu00a.xn--0zwm56d/")));
        var expected = List.of(link("转换后的域名", "https://xn--fsqu00a.xn--0zwm56d/"));
        assertEquals(expected, navLinks(mvc, ADMIN));
        assertEquals(expected, navLinks(mvc, MEMBER));
        var warnings = output.getAll().lines().filter(line -> line.contains("WARN") && line.contains(KEY)).toList();
        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).contains("第 1 行") && warnings.get(0).contains("xn--"), warnings.get(0));
    }

    /** 中文主机名保存失败时没有转换提示，或转换后保存成功却未下发。 */
    @Test
    void unicodeHostSaveReportsConversionHintAndAcceptsPunycode() throws Exception {
        MockMvc mvc = settingsAndPages(new NovaCoreProperties());
        mvc.perform(save("有效|https://example.invalid/\n中文域名|https://例子.测试/"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.issues[0]", containsString("第 2 行")))
                .andExpect(jsonPath("$.issues[0]", containsString("xn--")));
        mvc.perform(save("转换后的域名|https://xn--fsqu00a.xn--0zwm56d/"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.success").value(true));
        assertEquals(List.of(link("转换后的域名", "https://xn--fsqu00a.xn--0zwm56d/")), navLinks(mvc, MEMBER));
    }

    /** 没配置时接口省略字段，或给出一条空入口。 */
    @Test
    void unconfiguredLinksAreAnEmptyArrayForBothRoles() throws Exception {
        MockMvc mvc = pages(new NovaCoreProperties());
        assertEquals(List.of(), navLinks(mvc, ADMIN));
        assertEquals(List.of(), navLinks(mvc, MEMBER));
    }

    /** 设置能保存但回包仍是旧值，或清空后入口仍在。 */
    @Test
    void savingAndClearingLinksUpdatesPagesWithoutRestart() throws Exception {
        MockMvc mvc = settingsAndPages(new NovaCoreProperties());
        mvc.perform(save("服务状态|https://status.example.invalid/path?q=a,b"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.restartRequired").isEmpty());
        var expected = List.of(link("服务状态", "https://status.example.invalid/path?q=a,b"));
        assertEquals(expected, navLinks(mvc, MEMBER));
        var restarted = new NovaCoreProperties();
        var environment = new StandardEnvironment();
        new YamlPropertySourceLoader().load("settings", new FileSystemResource(directory.resolve("application.yml")))
                .forEach(environment.getPropertySources()::addFirst);
        Binder.get(environment).bind("novabot.core", Bindable.ofInstance(restarted));
        assertEquals(expected, navLinks(pages(restarted), MEMBER));
        mvc.perform(save("")).andExpect(status().isOk()).andExpect(jsonPath("$.success").value(true));
        assertEquals(List.of(), navLinks(mvc, MEMBER));
    }

    /** 保存前校验没有指出具体行号，或部分坏配置仍被写入。 */
    @Test
    void invalidSaveReportsTheLineAndLeavesFileAlone() throws Exception {
        MockMvc mvc = settingsAndPages(new NovaCoreProperties());
        Path file = directory.resolve("application.yml");
        String before = Files.readString(file);
        String body = mvc.perform(save("有效|https://example.invalid\n\n坏地址|//example.invalid"))
                .andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        var issues = JSONObject.parseObject(body).getJSONArray("issues");
        assertNotNull(issues, "错误回包应指出出错行");
        String issue = issues.getString(0);
        assertTrue(issue.contains(KEY) && issue.contains("第 3 行"), issue);
        assertEquals(before, Files.readString(file));
    }

    private NovaCoreProperties bound(List<String> lines) {
        var source = new MapConfigurationPropertySource();
        for (int i = 0; i < lines.size(); i++) source.put(KEY + "[" + i + "]", lines.get(i));
        var properties = new NovaCoreProperties();
        new Binder(source).bind("novabot.core", Bindable.ofInstance(properties));
        return properties;
    }

    private MockMvc pages(NovaCoreProperties properties) {
        return MockMvcBuilders.standaloneSetup(ConfigUiControllerFixture.builder(properties).buildPage()).build();
    }

    private MockMvc settingsAndPages(NovaCoreProperties properties) throws Exception {
        Path file = directory.resolve("application.yml");
        Files.writeString(file, "novabot:\n  core:\n    name: Test\n");
        var fixture = ConfigUiControllerFixture.builder(properties).metadataService(new ConfigurationMetadataService())
                .fileService(ConfigurationFileServiceFixture.configFiles(file));
        return MockMvcBuilders.standaloneSetup(fixture.build(), fixture.buildPage()).build();
    }

    private static MockHttpServletRequestBuilder save(String value) {
        return post("/config/api/values").requestAttr(ConfigUiAccess.ACCOUNT, ADMIN)
                .contentType(MediaType.APPLICATION_JSON).content(JSONObject.of(KEY, value).toJSONString());
    }

    private JSONArray navLinks(MockMvc mvc, ConfigUiAccount account) throws Exception {
        String body = mvc.perform(get("/config/api/pages").requestAttr(ConfigUiAccess.ACCOUNT, account))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JSONArray links = JSONObject.parseObject(body).getJSONArray("navLinks");
        assertNotNull(links, "页面清单应包含 navLinks");
        return links;
    }

    private static JSONObject link(String name, String url) {
        return JSONObject.of("name", name, "url", url);
    }
}
