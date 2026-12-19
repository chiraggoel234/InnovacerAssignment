package com.example.memberhub.config;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

/**
 * Hosts such as Render and Heroku hand out DATABASE_URL as postgres://user:pass@host:port/db.
 * When it is set we turn it into a JDBC URL; otherwise the spring.datasource defaults (H2) apply.
 */
@Configuration
public class DataSourceConfig {

    @Bean
    public DataSource dataSource(DataSourceProperties props,
                                 @Value("${DATABASE_URL:}") String databaseUrl) {
        HikariDataSource ds;
        if (databaseUrl != null && databaseUrl.startsWith("postgres")) {
            URI uri = URI.create(databaseUrl.replaceFirst("^postgres(ql)?://", "http://"));
            String[] userInfo = uri.getRawUserInfo().split(":", 2);
            int port = uri.getPort() > 0 ? uri.getPort() : 5432;
            String jdbc = "jdbc:postgresql://" + uri.getHost() + ":" + port + uri.getPath();
            if (uri.getQuery() != null) {
                jdbc += "?" + uri.getQuery();
            }
            ds = new HikariDataSource();
            ds.setJdbcUrl(jdbc);
            ds.setUsername(URLDecoder.decode(userInfo[0], StandardCharsets.UTF_8));
            ds.setPassword(userInfo.length > 1 ? URLDecoder.decode(userInfo[1], StandardCharsets.UTF_8) : "");
        } else {
            ds = props.initializeDataSourceBuilder().type(HikariDataSource.class).build();
        }
        ds.setMaximumPoolSize(10);
        return ds;
    }
}
