package com.zenmanage.sdk.spring;

import com.zenmanage.sdk.Zenmanage;
import com.zenmanage.sdk.cache.Cache;
import com.zenmanage.sdk.cache.InMemoryCache;
import com.zenmanage.sdk.config.Config;
import com.zenmanage.sdk.flags.FlagManager;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ZenmanageAutoConfigurationTest {
    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(ZenmanageAutoConfiguration.class));

    @Test
    void createsZenmanageBeansWhenTokenProvided() {
        contextRunner
            .withPropertyValues(
                "zenmanage.environment-token=srv_test_token",
                "zenmanage.cache-ttl-seconds=120",
                "zenmanage.cache-backend=memory",
                "zenmanage.usage-reporting=false",
                "zenmanage.api-endpoint=https://example.com"
            )
            .run(context -> {
                assertThat(context).hasSingleBean(Zenmanage.class);
                assertThat(context).hasSingleBean(Config.class);
                assertThat(context).hasSingleBean(FlagManager.class);

                Config config = context.getBean(Config.class);
                assertThat(config.getEnvironmentToken()).isEqualTo("srv_test_token");
                assertThat(config.getCacheTtlSeconds()).isEqualTo(120);
                assertThat(config.getApiEndpoint()).isEqualTo("https://example.com");
                assertThat(config.isUsageReportingEnabled()).isFalse();
            });
    }

    @Test
    void backsOffWithoutRequiredToken() {
        contextRunner.run(context -> {
            assertThat(context).doesNotHaveBean(Zenmanage.class);
            assertThat(context).doesNotHaveBean(Config.class);
        });
    }

    @Test
    void prefersUserProvidedCacheBean() {
        contextRunner
            .withBean(Cache.class, InMemoryCache::new)
            .withPropertyValues("zenmanage.environment-token=srv_test_token")
            .run(context -> {
                Config config = context.getBean(Config.class);
                assertThat(config.getCustomCache()).isSameAs(context.getBean(Cache.class));
            });
    }

    @Test
    void theBeansShareTheRulesAndSaveThemInTheAppsOwnCache() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
        AtomicInteger loads = new AtomicInteger();
        server.createContext("/", exchange -> {
            boolean isFile = exchange.getRequestURI().getPath().equals("/rules.json");
            if (isFile) {
                loads.incrementAndGet();
            }
            byte[] body = (isFile ? "{\"version\":\"1\",\"flags\":[]}"
                : "{\"data\":{\"cdn\":\"" + endpoint + "\",\"path\":\"/rules.json\"}}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        Cache cache = mock(Cache.class);
        when(cache.get(anyString())).thenReturn(Optional.empty());

        try {
            contextRunner
                .withBean(Cache.class, () -> cache)
                .withPropertyValues("zenmanage.environment-token=srv_test_token", "zenmanage.cache-ttl-seconds=120",
                    "zenmanage.usage-reporting=false", "zenmanage.api-endpoint=" + endpoint)
                .run(context -> {
                    assertThat(context.getBean(FlagManager.class).single("flag", true).isEnabled()).isTrue();
                    assertThat(context.getBean(Zenmanage.class).flags().all()).isEmpty();
                });
        } finally {
            server.stop(0);
        }

        assertThat(loads).hasValue(1);
        verify(cache).set(eq("zenmanage_rules_v3"), contains("zenmanage_asked_at"), eq(120L + 30 * 24 * 3600));
    }

    @Test
    void rejectsATtlOfZero() {
        contextRunner
            .withPropertyValues("zenmanage.environment-token=srv_test_token", "zenmanage.cache-ttl-seconds=0")
            .run(context -> assertThat(context).hasFailed());
    }
}
