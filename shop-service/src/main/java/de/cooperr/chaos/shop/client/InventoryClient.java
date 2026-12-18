package de.cooperr.chaos.shop.client;

import de.cooperr.chaos.shop.config.ShopProperties;
import de.cooperr.chaos.shop.dto.ReservationRequest;
import de.cooperr.chaos.shop.dto.ReservationResponse;
import de.cooperr.chaos.shop.exception.ProductNotFoundException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryRegistry;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.util.UUID;

@Component
public class InventoryClient extends ServiceClient {

    private static final String SERVICE = "inventory-service";

    @Autowired
    public InventoryClient(ShopProperties properties, CircuitBreakerRegistry circuitBreakerRegistry,
                           RetryRegistry retryRegistry) {
        super(SERVICE, createRestClient(properties),
                properties.resilienceEnabled() ? circuitBreaker(circuitBreakerRegistry, SERVICE) : null,
                properties.resilienceEnabled() ? retry(retryRegistry, SERVICE) : null);
    }

    InventoryClient(RestClient restClient) {
        super(SERVICE, restClient);
    }

    InventoryClient(RestClient restClient, @Nullable CircuitBreaker circuitBreaker, @Nullable Retry retry) {
        super(SERVICE, restClient, circuitBreaker, retry);
    }

    // Known limit: a repeated POST can reserve twice if the first call reached the inventory and only the
    // response was lost (read timeout, paused container). The inventory keeps no stock, so a double
    // reservation does no harm here. The usual fix is an idempotency key per order that the inventory recognizes.
    public UUID reserve(String productId, int quantity) {
        ReservationResponse response = call(() -> restClient.post()
                .uri("/inventory/{productId}/reservations", productId)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new ReservationRequest(quantity))
                .retrieve()
                .onStatus(status -> status.isSameCodeAs(HttpStatus.NOT_FOUND), (_, _) -> {
                    throw new ProductNotFoundException(productId);
                })
                .body(ReservationResponse.class));
        return response.reservationId();
    }

    private static RestClient createRestClient(ShopProperties properties) {
        RestClient.Builder builder = RestClient.builder().baseUrl(properties.inventoryUrl());

        if (properties.resilienceEnabled()) {
            // connect timeout: stopped container, the name does not resolve or the connection is refused
            HttpClient httpClient = HttpClient.newBuilder()
                    .connectTimeout(properties.inventoryConnectTimeout())
                    .build();
            JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
            // read timeout: paused container, the connection works but no response comes
            requestFactory.setReadTimeout(properties.inventoryTimeout());
            builder.requestFactory(requestFactory);
        }
        return builder.build();
    }
}
