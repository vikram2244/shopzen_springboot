package com.shopzen.ecommerce_api.service.wishlist;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.shopzen.ecommerce_api.dto.wishlist.WishlistItemDTO;
import com.shopzen.ecommerce_api.entity.Product;
import com.shopzen.ecommerce_api.entity.WishlistItem;
import com.shopzen.ecommerce_api.exception.ResourceNotFoundException;
import com.shopzen.ecommerce_api.repository.ProductRepository;
import com.shopzen.ecommerce_api.repository.WishlistItemRepository;
import com.shopzen.ecommerce_api.util.EntityMapper;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Transactional
@Slf4j
public class WishlistServiceImpl implements WishlistService {

    private final WishlistItemRepository wishlistItemRepository;
    private final ProductRepository productRepository;
    private final EntityMapper entityMapper;
    
    // Cache for wishlist items
    private final Map<String, List<WishlistItemDTO>> wishlistCache = new ConcurrentHashMap<>();
    private final Map<String, Boolean> wishlistCheckCache = new ConcurrentHashMap<>();
    private final Map<String, Long> cacheTimestamp = new ConcurrentHashMap<>();
    private static final long CACHE_EXPIRY_MS = 300_000; // 5 minutes
    
    // Product cache - separate map for products
    private final Map<String, Product> productCache = new ConcurrentHashMap<>();

    @Override
    @Cacheable(value = "wishlist", key = "#userId", unless = "#result == null || #result.isEmpty()")
    public List<WishlistItemDTO> getWishlistItems(String userId) {
        log.debug("Fetching wishlist items for user: {}", userId);
        long startTime = System.nanoTime();
        
        // Check cache first
        List<WishlistItemDTO> cachedItems = getCachedWishlist(userId);
        if (cachedItems != null) {
            log.debug("Wishlist cache hit for user: {}", userId);
            return cachedItems;
        }
        
        List<WishlistItem> items = wishlistItemRepository.findByUserIdOrderByCreatedAtDesc(userId);
        
        if (items.isEmpty()) {
            cacheWishlist(userId, Collections.emptyList());
            return Collections.emptyList();
        }
        
        // Batch fetch all products in one query
        List<String> productIds = items.stream()
                .map(WishlistItem::getProductId)
                .distinct()
                .collect(Collectors.toList());
        
        Map<String, Product> productMap = fetchProductsBatch(productIds);
        
        // Build DTOs
        List<WishlistItemDTO> result = items.stream()
                .map(item -> {
                    Product product = productMap.get(item.getProductId());
                    item.setProduct(product);
                    return toDTO(item);
                })
                .collect(Collectors.toList());
        
        // Cache the result
        cacheWishlist(userId, result);
        
        long endTime = System.nanoTime();
        log.debug("Fetched {} wishlist items for user {} in {} ms", result.size(), userId, (endTime - startTime) / 1_000_000);
        
        return result;
    }

    @Override
    @CacheEvict(value = {"wishlist", "wishlistCheck"}, key = "#userId", allEntries = true)
    public WishlistItemDTO addToWishlist(String userId, String productId) {
        log.info("Adding product {} to wishlist for user: {}", productId, userId);
        long startTime = System.nanoTime();
        
        // Validate product exists (with cache)
        Product product = getProductWithCache(productId);
        if (product == null) {
            throw new ResourceNotFoundException("Product not found");
        }

        // 🔥 FIXED: Check if already in wishlist using exists method
        if (wishlistItemRepository.existsByUserIdAndProductId(userId, productId)) {
            throw new RuntimeException("Product already in wishlist");
        }

        // Create wishlist item
        WishlistItem item = WishlistItem.builder()
                .userId(userId)
                .productId(productId)
                .build();

        item = wishlistItemRepository.save(item);
        item.setProduct(product);
        
        WishlistItemDTO dto = toDTO(item);
        
        // Clear caches
        clearWishlistCache(userId);
        
        long endTime = System.nanoTime();
        log.info("Product added to wishlist in {} ms", (endTime - startTime) / 1_000_000);
        
        return dto;
    }

    @Override
    @CacheEvict(value = {"wishlist", "wishlistCheck"}, key = "#userId", allEntries = true)
    public void removeFromWishlist(String userId, String productId) {
        log.info("Removing product {} from wishlist for user: {}", productId, userId);
        long startTime = System.nanoTime();
        
        // 🔥 FIXED: Get all items and delete them all (handles duplicates)
        List<WishlistItem> items = wishlistItemRepository.findByUserIdAndProductId(userId, productId);
        
        if (items.isEmpty()) {
            throw new ResourceNotFoundException("Item not found in wishlist");
        }
        
        // Delete all matching items (handles duplicates gracefully)
        wishlistItemRepository.deleteAll(items);
        
        // Alternatively, use the delete method directly
        // wishlistItemRepository.deleteByUserIdAndProductId(userId, productId);
        
        // Clear caches
        clearWishlistCache(userId);
        
        long endTime = System.nanoTime();
        log.info("Removed {} items from wishlist in {} ms", items.size(), (endTime - startTime) / 1_000_000);
    }

    @Override
    public boolean isInWishlist(String userId, String productId) {
        log.debug("Checking if product {} is in wishlist for user: {}", productId, userId);
        
        // Check cache first
        String cacheKey = userId + "_" + productId;
        Boolean cached = getCachedWishlistCheck(cacheKey);
        if (cached != null) {
            return cached;
        }
        
        boolean result = wishlistItemRepository.existsByUserIdAndProductId(userId, productId);
        
        // Cache the result
        cacheWishlistCheck(cacheKey, result);
        
        return result;
    }

    @Override
    @CacheEvict(value = {"wishlist", "wishlistCheck"}, key = "#userId", allEntries = true)
    public void clearWishlist(String userId) {
        log.info("Clearing wishlist for user: {}", userId);
        long startTime = System.nanoTime();
        
        wishlistItemRepository.deleteByUserId(userId);
        
        // Clear caches
        clearWishlistCache(userId);
        
        long endTime = System.nanoTime();
        log.info("Wishlist cleared in {} ms", (endTime - startTime) / 1_000_000);
    }

    // ==================== Optimized Helper Methods ====================

    /**
     * Batch fetch products - O(n) with single query
     */
    private Map<String, Product> fetchProductsBatch(List<String> productIds) {
        if (productIds == null || productIds.isEmpty()) {
            return Collections.emptyMap();
        }
        
        // Check cache for each product
        Map<String, Product> result = new HashMap<>();
        List<String> uncachedIds = new ArrayList<>();
        
        for (String id : productIds) {
            Product cached = getCachedProduct(id);
            if (cached != null) {
                result.put(id, cached);
            } else {
                uncachedIds.add(id);
            }
        }
        
        // Fetch uncached products
        if (!uncachedIds.isEmpty()) {
            List<Product> products = productRepository.findAllById(uncachedIds);
            for (Product product : products) {
                cacheProduct(product);
                result.put(product.getId(), product);
            }
        }
        
        return result;
    }

    /**
     * Get product with cache - O(1)
     */
    private Product getProductWithCache(String productId) {
        Product cached = getCachedProduct(productId);
        if (cached != null) {
            return cached;
        }
        
        Product product = productRepository.findById(productId).orElse(null);
        if (product != null) {
            cacheProduct(product);
        }
        return product;
    }

    /**
     * Check if in wishlist with cache - O(1)
     */
    private boolean isInWishlistWithCache(String userId, String productId) {
        String cacheKey = userId + "_" + productId;
        Boolean cached = getCachedWishlistCheck(cacheKey);
        if (cached != null) {
            return cached;
        }
        return wishlistItemRepository.existsByUserIdAndProductId(userId, productId);
    }

    /**
     * Convert to DTO - O(1)
     */
    private WishlistItemDTO toDTO(WishlistItem item) {
        if (item == null) return null;
        
        return WishlistItemDTO.builder()
                .id(item.getId())
                .productId(item.getProductId())
                .userId(item.getUserId())
                .createdAt(item.getCreatedAt() != null ? item.getCreatedAt().toString() : null)
                .product(item.getProduct() != null ? entityMapper.toProductDTO(item.getProduct()) : null)
                .build();
    }

    // ==================== Caching Methods ====================

    /**
     * Get cached wishlist - O(1)
     */
    private List<WishlistItemDTO> getCachedWishlist(String userId) {
        if (userId == null) return null;
        String key = "wishlist_" + userId;
        Long timestamp = cacheTimestamp.get(key);
        if (timestamp != null && System.currentTimeMillis() - timestamp < CACHE_EXPIRY_MS) {
            return wishlistCache.get(key);
        }
        return null;
    }

    /**
     * Cache wishlist - O(1)
     */
    private void cacheWishlist(String userId, List<WishlistItemDTO> items) {
        if (userId == null) return;
        String key = "wishlist_" + userId;
        wishlistCache.put(key, items);
        cacheTimestamp.put(key, System.currentTimeMillis());
    }

    /**
     * Get cached wishlist check - O(1)
     */
    private Boolean getCachedWishlistCheck(String cacheKey) {
        if (cacheKey == null) return null;
        String key = "check_" + cacheKey;
        Long timestamp = cacheTimestamp.get(key);
        if (timestamp != null && System.currentTimeMillis() - timestamp < CACHE_EXPIRY_MS) {
            return wishlistCheckCache.get(key);
        }
        return null;
    }

    /**
     * Cache wishlist check - O(1)
     */
    private void cacheWishlistCheck(String cacheKey, boolean result) {
        if (cacheKey == null) return;
        String key = "check_" + cacheKey;
        wishlistCheckCache.put(key, result);
        cacheTimestamp.put(key, System.currentTimeMillis());
    }

    /**
     * Get cached product - O(1)
     */
    private Product getCachedProduct(String productId) {
        if (productId == null) return null;
        String key = "product_" + productId;
        Long timestamp = cacheTimestamp.get(key);
        if (timestamp != null && System.currentTimeMillis() - timestamp < CACHE_EXPIRY_MS) {
            return productCache.get(key);
        }
        return null;
    }

    /**
     * Cache product - O(1)
     */
    private void cacheProduct(Product product) {
        if (product == null) return;
        String key = "product_" + product.getId();
        productCache.put(key, product);
        cacheTimestamp.put(key, System.currentTimeMillis());
    }

    /**
     * Clear wishlist cache - O(1)
     */
    private void clearWishlistCache(String userId) {
        if (userId == null) return;
        String key = "wishlist_" + userId;
        wishlistCache.remove(key);
        cacheTimestamp.remove(key);
        
        // Clear check cache entries for this user
        wishlistCheckCache.entrySet().removeIf(entry -> entry.getKey().startsWith("check_" + userId + "_"));
        cacheTimestamp.entrySet().removeIf(entry -> entry.getKey().startsWith("check_" + userId + "_"));
        
        log.debug("Wishlist cache cleared for user: {}", userId);
    }
}