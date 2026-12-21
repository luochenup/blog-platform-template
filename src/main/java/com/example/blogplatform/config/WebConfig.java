package com.example.blogplatform.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.resource.PathResourceResolver;

import java.io.IOException;

/**
 * Serves the admin SPA from /admin/ with history-API fallback for deep links.
 * Unknown asset requests (paths with a file extension) still return 404.
 */
@Configuration
public class WebConfig implements WebMvcConfigurer {
    private final OnboardingGuard onboardingGuard;
    public WebConfig(OnboardingGuard onboardingGuard) { this.onboardingGuard = onboardingGuard; }
    @Override
    public void addInterceptors(org.springframework.web.servlet.config.annotation.InterceptorRegistry registry) {
        registry.addInterceptor(onboardingGuard).addPathPatterns("/api/**");
    }


    @Override
    public void addViewControllers(ViewControllerRegistry registry) {
        registry.addRedirectViewController("/", "/admin/");
        registry.addRedirectViewController("/admin", "/admin/");
        // Spring's resource handler does not serve a bare directory index for
        // classpath:/static/admin/; forward /admin/ to index.html explicitly.
        registry.addViewController("/admin/").setViewName("forward:/admin/index.html");
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        registry.addResourceHandler("/admin/**")
                .addResourceLocations("classpath:/static/admin/")
                .resourceChain(true)
                .addResolver(new PathResourceResolver() {
                    @Override
                    protected Resource getResource(String resourcePath, Resource location) throws IOException {
                        Resource requested = location.createRelative(resourcePath);
                        if (requested.exists() && requested.isReadable()) {
                            return requested;
                        }
                        // Requests with an extension look like assets; let them 404,
                        // while extension-less paths are SPA routes.
                        if (resourcePath.contains(".")) {
                            return null;
                        }
                        return new ClassPathResource("/static/admin/index.html");
                    }
                });
    }
}
