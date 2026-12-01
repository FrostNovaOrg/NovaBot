package org.frostnova.nova.core.config.ui;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.stereotype.Controller;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** 只在核心模块里跑：核心自己提供的控制台接口，每一个都在核心的权限表里有明确登记 */
class ConfigUiCorePermissionsTest {
    // 核心新增接口忘了登记时在这里报出来：否则它悄悄落到「只给管理员」，成员本该能用的被拒了；
    // 登记在核心表里，也保证插件的申报碰不到核心的接口（重复即启动失败）。
    @Test void coreEndpointMissingFromCoreTableIsReported() throws Exception {
        var mapping = coreHandlerMapping();
        var keys = ConfigUiPermissionCheck.handlers(mapping.getHandlerMethods()).keySet();
        assertTrue(keys.size() > 50, "扫到的核心接口过少，扫描范围可能失效：" + keys);
        var missing = new TreeSet<>(keys);
        missing.removeAll(ConfigUiPermissions.coreEntries().keySet());
        assertEquals(Set.of(), missing, "这些核心接口没有在 ConfigUiPermissions 里登记");
        var findings = ConfigUiPermissionCheck.check(ConfigUiPermissions.core(), mapping.getHandlerMethods());
        assertEquals(List.of(), findings.failures());
        assertEquals(List.of(), findings.warnings());
        System.out.println("Core config handlers: " + keys.size() + "; core table: " + ConfigUiPermissions.coreEntries().size());
    }

    // 核心操作目录的一条与控制器的映射写法对不上：启动核对按字面找不到它的处理方法，核不了它是不是核心自己的接口
    @Test void coreOperationCatalogEntryWithoutCoreEndpointIsReported() throws Exception {
        var mapping = coreHandlerMapping();
        var keys = ConfigUiPermissionCheck.handlers(mapping.getHandlerMethods()).keySet();
        var unmatched = ConfigUiOperationCatalog.coreEntries().stream().map(ConfigUiOperationCatalog.Entry::key)
                .filter(key -> !keys.contains(key)).toList();
        assertEquals(List.of(), unmatched, "核心操作目录里这些条目在核心的接口里没有字面相同的");
        var findings = ConfigUiOperationCheck.check(List.of(), mapping.getHandlerMethods());
        assertEquals(List.of(), findings.failures());
        assertEquals(List.of(), findings.warnings());
        System.out.println("Core operation catalog: " + ConfigUiOperationCatalog.coreEntries().size());
    }

    private static RequestMappingHandlerMapping coreHandlerMapping() throws Exception {
        // 只认核心两个模块的主码：测试里临时写的控制器不算核心的接口
        var own = List.of(location(ConfigUiPermissions.class), location(org.frostnova.nova.core.enums.LivePlatform.class));
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(Controller.class));
        var controllers = new ArrayList<Object>();
        for (var bean : scanner.findCandidateComponents("org.frostnova.nova")) {
            Class<?> type = Class.forName(bean.getBeanClassName());
            if (own.contains(location(type))) controllers.add(mock(type));
        }
        var mvc = MockMvcBuilders.standaloneSetup(controllers.toArray()).build();
        return mvc.getDispatcherServlet().getWebApplicationContext().getBean(RequestMappingHandlerMapping.class);
    }

    private static String location(Class<?> type) {
        URL url = type.getProtectionDomain().getCodeSource().getLocation();
        return url.toString();
    }
}
