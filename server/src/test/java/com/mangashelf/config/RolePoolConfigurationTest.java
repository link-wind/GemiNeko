package com.mangashelf.config;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.autoconfigure.AutoConfigurations;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RolePoolConfigurationTest {

    @ParameterizedTest
    @CsvSource({
            "default, 12, 2, 5000, true",
            "api, 16, 4, 3000, true",
            "worker, 8, 2, 10000, false"
    })
    void loadsPoolBudgetFromRoleProfile(String role, int max, int idle, long timeout, boolean flyway) {
        new ApplicationContextRunner()
                .withPropertyValues("spring.profiles.active=" + role)
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withConfiguration(AutoConfigurations.of(DataSourceAutoConfiguration.class))
                .run(context -> {
                    var pool = context.getBean(HikariDataSource.class);
                    assertEquals("mangashelf-" + role, pool.getPoolName());
                    assertEquals(max, pool.getMaximumPoolSize());
                    assertEquals(idle, pool.getMinimumIdle());
                    assertEquals(timeout, pool.getConnectionTimeout());
                    assertEquals(300_000, pool.getIdleTimeout());
                    assertEquals(1_800_000, pool.getMaxLifetime());
                    assertEquals(flyway, context.getEnvironment().getProperty("spring.flyway.enabled", Boolean.class));
                    assertEquals("false", context.getEnvironment().getProperty("spring.threads.virtual.enabled"));
                    assertEquals("2", context.getEnvironment().getProperty("mangashelf.jobs.resolve-concurrency"));
                    assertEquals("1", context.getEnvironment().getProperty("mangashelf.jobs.process-concurrency"));
                    assertEquals("1", context.getEnvironment().getProperty("mangashelf.jobs.index-concurrency"));
                });
    }

    @org.junit.jupiter.api.Test
    void loweringMaxPoolSizeBelowDefaultMinIdleStillValidatesWithinCap() {
        new ApplicationContextRunner()
                .withPropertyValues(
                        "spring.profiles.active=api",
                        "MANGASHELF_API_DB_POOL_MAX=2")
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withConfiguration(AutoConfigurations.of(DataSourceAutoConfiguration.class))
                .run(context -> {
                    var pool = context.getBean(HikariDataSource.class);
                    pool.validate();
                    assertEquals(2, pool.getMaximumPoolSize());
                    org.junit.jupiter.api.Assertions.assertTrue(
                            pool.getMinimumIdle() <= pool.getMaximumPoolSize(),
                            "单独调低最大连接数后，HikariCP 校验应将 minimumIdle 收敛至 <= maximumPoolSize");
                });
    }
}
