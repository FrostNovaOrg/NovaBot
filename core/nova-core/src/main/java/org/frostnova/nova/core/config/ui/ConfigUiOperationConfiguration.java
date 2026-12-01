package org.frostnova.nova.core.config.ui;

import org.frostnova.nova.core.plugin.console.ConfigUiOperationProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "novabot.core.config-ui.enabled", havingValue = "true", matchIfMissing = true)
public class ConfigUiOperationConfiguration {
    @Bean
    public FilterRegistrationBean<ConfigUiOperationFilter> configUiOperationFilter(
            ConfigUiOperationStore store, ObjectProvider<ConfigUiOperationProvider> operations) {
        var registration = new FilterRegistrationBean<>(new ConfigUiOperationFilter(store, operations.orderedStream().toList()));
        registration.addUrlPatterns("/config/*");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return registration;
    }

    @Bean
    public ConfigUiOperationCheck configUiOperationCheck(ObjectProvider<ConfigUiOperationProvider> operations,
                                                         ObjectProvider<RequestMappingHandlerMapping> mappings) {
        return new ConfigUiOperationCheck(operations, mappings);
    }
}
