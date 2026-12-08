// src/main/java/com/shopzen/ecommerce_api/config/CacheConfig.java
package com.shopzen.ecommerce_api.config;

import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.caffeine.CaffeineCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import java.util.Arrays;
import java.util.concurrent.TimeUnit;

@Configuration
@EnableCaching
public class CacheConfig {

    @Bean
    @Primary
    public CacheManager cacheManager() {
        CaffeineCacheManager cacheManager = new CaffeineCacheManager();
        cacheManager.setCacheNames(Arrays.asList(
            "user", "userProfile", "userDetails",
            "activeBanners", "allBanners", "banner",
            "activeBrands", "brand", "allBrands",
            "cartItems", "cartSummary",
            "allCategories", "activeCategories", "category", "subCategories", "categoryTree",
            "publicCoupons", "coupon",
            "product", "products", "productsByCategory", "featuredProducts", "trendingProducts",
            "newArrivals", "bestSellers", "relatedProducts", "adminProducts",
            "order", "userOrders", "allOrders", "ordersByStatus", "adminOrders",
            "wishlist", "wishlistCheck",
            "userAddresses", "address"
        ));

        // Larger cache + async refresh characteristics for read-heavy catalog endpoints
        cacheManager.setCaffeine(Caffeine.newBuilder()
            .initialCapacity(256)
            .expireAfterWrite(10, TimeUnit.MINUTES)
            .maximumSize(5000)
            .recordStats()
        );

        return cacheManager;
    }
}