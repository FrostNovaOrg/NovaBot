package org.frostnova.nova.core.config.ui;

import org.frostnova.nova.core.plugin.console.ConfigUiPermissionProvider;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * 启动时把核心的权限表与各插件的 {@link ConfigUiPermissionProvider} 合成一张，拦截器与请求体核查都读它
 * <p>
 * 合成时的冲突（重复申报、申报核心或公开路径）当场抛错；对照实际装上的接口的那几条核对见 {@link ConfigUiPermissionCheck}。
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "novabot.core.config-ui.enabled", havingValue = "true", matchIfMissing = true)
public class ConfigUiPermissionConfiguration {
    @Bean
    public ConfigUiPermissions configUiPermissions(ObjectProvider<ConfigUiPermissionProvider> providers) {
        return ConfigUiPermissions.merge(providers.orderedStream().toList());
    }

    @Bean
    public ConfigUiPermissionCheck configUiPermissionCheck(ConfigUiPermissions permissions,
                                                           ObjectProvider<RequestMappingHandlerMapping> mappings) {
        return new ConfigUiPermissionCheck(permissions, mappings);
    }
}
