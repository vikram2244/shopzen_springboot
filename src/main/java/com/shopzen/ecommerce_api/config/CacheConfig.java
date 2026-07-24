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
            // User caches
            "user",
            "userProfile",
            "userDetails",
            
            // Banner caches
            "activeBanners",
            "allBanners",
            "banner",
            
            // Brand caches
            "activeBrands",
            "brand",
            "allBrands",
            
            // Cart caches
            "cartItems",
            "cartSummary",
            
            // Category caches
            "allCategories",
            "activeCategories",
            "category",
            "subCategories",
            "categoryTree",
            
            // Coupon caches
            "publicCoupons",
            "coupon",
            
            // Product caches
            "product",
            "products",
            "productsByCategory",
            "featuredProducts",
            "trendingProducts",
            "newArrivals",
            "bestSellers",
            "relatedProducts",
            "adminProducts",
            
            // Order caches
            "order",
            "userOrders",
            "allOrders",
            "ordersByStatus",
            "adminOrders",
            
            // Wishlist caches
            "wishlist",
            "wishlistCheck",
            
            // Address caches
            "userAddresses",
            "address"
        ));
        
        cacheManager.setCaffeine(Caffeine.newBuilder()
            .expireAfterWrite(5, TimeUnit.MINUTES)
            .maximumSize(1000)
            .recordStats()
        );
        
        return cacheManager;
    }
    
    // Optional: Bean for cache statistics monitoring
    @Bean
    public CacheManager cacheManagerWithStats() {
        CaffeineCacheManager cacheManager = new CaffeineCacheManager();
        cacheManager.setCacheNames(Arrays.asList("product", "user", "category"));
        cacheManager.setCaffeine(Caffeine.newBuilder()
            .expireAfterWrite(5, TimeUnit.MINUTES)
            .maximumSize(1000)
            .recordStats()
        );
        return cacheManager;
    }
}