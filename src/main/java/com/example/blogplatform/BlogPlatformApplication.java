package com.example.blogplatform;

import com.example.blogplatform.config.PlatformProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableAsync;

@SpringBootApplication(exclude = UserDetailsServiceAutoConfiguration.class)
@EnableConfigurationProperties(PlatformProperties.class)
@EnableAsync
public class BlogPlatformApplication {

    public static void main(String[] args) {
        if (Boolean.getBoolean("platform.desktop")) DesktopRuntime.configure();
        var context = SpringApplication.run(BlogPlatformApplication.class, args);
        if (Boolean.getBoolean("platform.desktop")) DesktopRuntime.ready(context);
    }
}
