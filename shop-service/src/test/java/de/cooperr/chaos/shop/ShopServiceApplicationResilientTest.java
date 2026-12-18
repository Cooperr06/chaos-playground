package de.cooperr.chaos.shop;

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.junit.jupiter.api.Assertions.assertEquals;

@SpringBootTest(properties = "shop.resilience-enabled=true")
class ShopServiceApplicationResilientTest {

    @Autowired
    private RetryRegistry retryRegistry;

    @Autowired
    private CircuitBreakerRegistry circuitBreakerRegistry;

    @Test
    void contextLoads() {
    }

    @Test
    void retryRegistry_inventoryService_usesConfigFromYaml() {
        assertEquals(3, retryRegistry.retry("inventory-service").getRetryConfig().getMaxAttempts());
    }

    @Test
    void circuitBreakerRegistry_inventoryService_usesConfigFromYaml() {
        assertEquals(5, circuitBreakerRegistry.circuitBreaker("inventory-service")
                .getCircuitBreakerConfig().getMinimumNumberOfCalls());
    }
}
