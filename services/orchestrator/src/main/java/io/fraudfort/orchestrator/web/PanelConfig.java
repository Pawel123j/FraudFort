package io.fraudfort.orchestrator.web;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** {@code /panel} and {@code /panel/} open the analyst panel (static files in {@code static/panel}). */
@Configuration(proxyBeanMethods = false)
class PanelConfig implements WebMvcConfigurer {

    @Override
    public void addViewControllers(ViewControllerRegistry registry) {
        registry.addRedirectViewController("/panel", "/panel/index.html");
        registry.addRedirectViewController("/panel/", "/panel/index.html");
    }
}
