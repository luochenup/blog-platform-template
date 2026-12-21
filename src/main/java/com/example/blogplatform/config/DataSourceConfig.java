package com.example.blogplatform.config;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The embedded H2 database lives under the platform data directory, next to
 * publish logs and drafts, so the blog repository is never polluted.
 */
@Configuration
public class DataSourceConfig {

    @Bean
    public DataSource dataSource(WorkspaceService workspace, PlatformProperties properties) {
        String url = properties.getDatabaseUrl();
        if (url == null || url.isBlank()) {
            Path dbDir = workspace.dataDir().resolve("db");
            try {
                Files.createDirectories(dbDir);
            } catch (IOException e) {
                throw new IllegalStateException("无法创建数据库目录：" + dbDir, e);
            }
            url = "jdbc:h2:file:" + dbDir.resolve("blog-platform").toAbsolutePath() + ";DB_CLOSE_ON_EXIT=FALSE";
        }
        return DataSourceBuilder.create()
                .type(HikariDataSource.class)
                .driverClassName("org.h2.Driver")
                .url(url)
                .username("sa")
                .password("")
                .build();
    }
}
