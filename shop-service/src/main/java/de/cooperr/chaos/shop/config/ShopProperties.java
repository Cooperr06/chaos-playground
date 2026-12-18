package de.cooperr.chaos.shop.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties("shop")
public record ShopProperties(String inventoryUrl, String paymentUrl,
                             boolean resilienceEnabled, Duration paymentTimeout,
                             Duration inventoryConnectTimeout, Duration inventoryTimeout) {
}
