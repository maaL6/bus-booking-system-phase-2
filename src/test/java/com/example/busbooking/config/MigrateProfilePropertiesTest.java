package com.example.busbooking.config;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;

import java.io.IOException;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

class MigrateProfilePropertiesTest {

    @Test
    void migrateProfileDisablesWebAndBackgroundWorkAndExitsAfterStartup() throws IOException {
        Properties props = PropertiesLoaderUtils.loadProperties(
                new ClassPathResource("application-migrate.properties"));

        assertThat(props.getProperty("spring.main.web-application-type")).isEqualTo("none");
        assertThat(props.getProperty("spring.flyway.enabled")).isEqualTo("true");
        assertThat(props.getProperty("spring.jpa.hibernate.ddl-auto")).isEqualTo("validate");
        assertThat(props.getProperty("app.cache.enabled")).isEqualTo("false");
        assertThat(props.getProperty("app.outbox.relay.enabled")).isEqualTo("false");
        assertThat(props.getProperty("app.worker.enabled")).isEqualTo("false");
        assertThat(props.getProperty("app.migrate.exit-after-startup")).isEqualTo("true");
        assertThat(props.getProperty("auth.bootstrap-super-admin.enabled")).isEqualTo("false");
    }
}
