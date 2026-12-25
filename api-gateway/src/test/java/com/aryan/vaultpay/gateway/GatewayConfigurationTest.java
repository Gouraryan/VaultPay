package com.aryan.vaultpay.gateway;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.cloud.gateway.filter.ratelimit.RedisRateLimiter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = "management.health.redis.enabled=false")
class GatewayConfigurationTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    @Autowired RouteLocator locator;
    @Autowired RedisRateLimiter limiter;
    @Autowired KeyResolver keyResolver;

    @Test
    void routesBindTheirRedisLimitsWithoutExecutingFilters() {
        Map<String, Route> routes = locator.getRoutes().collectMap(Route::getId).block(TIMEOUT);
        assertThat(routes).containsOnlyKeys("account-service", "transaction-service", "payment-service");
        check(routes.get("account-service"), "accounts", 8081, 10, 20);
        check(routes.get("transaction-service"), "transactions", 8082, 10, 20);
        check(routes.get("payment-service"), "payments", 8083, 5, 10);
    }

    private void check(Route route, String path, int port, int rate, int burst) {
        assertThat(route.getUri().toString()).isEqualTo("http://" + route.getId() + ":" + port);
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/" + path + "/a/b"));
        assertThat(Mono.from(route.getPredicate().apply(exchange)).block(TIMEOUT)).isTrue();
        var unrelated = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/unrelated"));
        assertThat(Mono.from(route.getPredicate().apply(unrelated)).block(TIMEOUT)).isFalse();
        var config = limiter.getConfig().get(route.getId());
        assertThat(config).isNotNull();
        assertThat(config.getReplenishRate()).isEqualTo(rate);
        assertThat(config.getBurstCapacity()).isEqualTo(burst);
    }

    @Test
    void rateLimitKeyUsesRemoteIpWithoutPort() {
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/accounts/1")
                .remoteAddress(new InetSocketAddress("192.0.2.10", 54321)));
        assertThat(keyResolver.resolve(exchange).block(TIMEOUT)).isEqualTo("192.0.2.10");
    }
}
