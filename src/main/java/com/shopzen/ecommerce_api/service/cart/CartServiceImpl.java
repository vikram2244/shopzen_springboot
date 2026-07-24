package com.shopzen.ecommerce_api.service.cart;

import com.shopzen.ecommerce_api.dto.product.CartItemDTO;
import com.shopzen.ecommerce_api.dto.product.CartSummaryDTO;
import com.shopzen.ecommerce_api.entity.Cart;
import com.shopzen.ecommerce_api.entity.CartItem;
import com.shopzen.ecommerce_api.entity.Product;
import com.shopzen.ecommerce_api.exception.ResourceNotFoundException;
import com.shopzen.ecommerce_api.repository.CartItemRepository;
import com.shopzen.ecommerce_api.repository.CartRepository;
import com.shopzen.ecommerce_api.repository.ProductRepository;
import com.shopzen.ecommerce_api.util.EntityMapper;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Transactional
@Slf4j
public class CartServiceImpl implements CartService {

    private final CartItemRepository cartItemRepository;
    private final CartRepository cartRepository;
    private final ProductRepository productRepository;
    private final EntityMapper entityMapper;
    
    // Cache for cart items to avoid repeated DB calls
    private final Map<String, List<CartItem>> cartItemCache = new ConcurrentHashMap<>();
    private final Map<String, BigDecimal> cartSubtotalCache = new ConcurrentHashMap<>();
    
    // Cache expiry time (5 minutes)
    private static final long CACHE_EXPIRY_MS = 300_000;
    private final Map<String, Long> cacheTimestamp = new ConcurrentHashMap<>();

    @Override
    @Cacheable(value = "cartItems", key = "#userId", unless = "#result == null || #result.isEmpty()")
    public List<CartItemDTO> getCartItems(String userId) {
        log.debug("Fetching cart items for user: {}", userId);
        long startTime = System.nanoTime();
        
        // Try cache first
        List<CartItem> cachedItems = getCachedCartItems(userId);
        if (cachedItems != null) {
            log.debug("Cache hit for cart items: {}", userId);
            return cachedItems.stream()
                    .map(item -> {
                        Product product = getProductWithCache(item.getProductId());
                        item.setProduct(product);
                        return entityMapper.toCartItemDTO(item);
                    })
                    .collect(Collectors.toList());
        }
        
        // Fetch from database
        Cart cart = getOrCreateCart(userId);
        List<CartItem> cartItems = cartItemRepository.findByCartId(cart.getId());
        
        // Batch fetch all products in one query
        if (!cartItems.isEmpty()) {
            List<String> productIds = cartItems.stream()
                    .map(CartItem::getProductId)
                    .distinct()
                    .collect(Collectors.toList());
            
            Map<String, Product> productMap = productRepository.findAllById(productIds)
                    .stream()
                    .collect(Collectors.toMap(Product::getId, Function.identity()));
            
            // Set products and convert to DTOs
            List<CartItemDTO> result = cartItems.stream()
                    .map(item -> {
                        Product product = productMap.get(item.getProductId());
                        item.setProduct(product);
                        return entityMapper.toCartItemDTO(item);
                    })
                    .collect(Collectors.toList());
            
            // Cache the items
            cacheCartItems(userId, cartItems);
            
            long endTime = System.nanoTime();
            log.debug("Fetched {} cart items for user {} in {} ms", result.size(), userId, (endTime - startTime) / 1_000_000);
            
            return result;
        }
        
        return new ArrayList<>();
    }

    @Override
    @CacheEvict(value = {"cartItems", "cartSummary"}, key = "#userId")
    public CartItemDTO addToCart(String userId, String productId, Integer quantity, String color, String size) {
        log.info("Adding to cart - userId: {}, productId: {}, quantity: {}", userId, productId, quantity);
        
        // Validate product exists
        Product product = getProductWithCache(productId);
        if (product == null) {
            throw new ResourceNotFoundException("Product not found with id: " + productId);
        }

        Cart cart = getOrCreateCart(userId);
        
        // Check for existing item using optimized stream with early termination
        List<CartItem> existingItems = cartItemRepository.findByCartId(cart.getId());
        
        CartItem existingItem = existingItems.stream()
                .filter(item -> item.getProductId().equals(productId) &&
                        Objects.equals(color, item.getSelectedColor()) &&
                        Objects.equals(size, item.getSelectedSize()))
                .findFirst()
                .orElse(null);

        CartItem cartItem;
        if (existingItem != null) {
            existingItem.setQuantity(existingItem.getQuantity() + quantity);
            cartItem = cartItemRepository.save(existingItem);
        } else {
            cartItem = CartItem.builder()
                    .cart(cart)
                    .productId(productId)
                    .quantity(quantity)
                    .selectedColor(color)
                    .selectedSize(size)
                    .build();
            cartItem = cartItemRepository.save(cartItem);
        }
        
        cartItem.setProduct(product);
        
        // Clear caches
        clearCartCache(userId);
        
        return entityMapper.toCartItemDTO(cartItem);
    }

    @Override
    @CacheEvict(value = {"cartItems", "cartSummary"}, key = "#userId")
    public CartItemDTO updateQuantity(String userId, String itemId, Integer quantity) {
        log.info("Updating quantity - userId: {}, itemId: {}, quantity: {}", userId, itemId, quantity);
        
        if (quantity == null || quantity < 0) {
            throw new IllegalArgumentException("Quantity must be a positive number");
        }

        CartItem cartItem = cartItemRepository.findById(itemId)
                .orElseThrow(() -> new ResourceNotFoundException("Cart item not found with id: " + itemId));

        validateCartOwnership(cartItem, userId);

        if (quantity == 0) {
            cartItemRepository.delete(cartItem);
            clearCartCache(userId);
            return null;
        }

        cartItem.setQuantity(quantity);
        CartItem saved = cartItemRepository.save(cartItem);
        
        Product product = getProductWithCache(saved.getProductId());
        saved.setProduct(product);
        
        clearCartCache(userId);
        
        return entityMapper.toCartItemDTO(saved);
    }

    @Override
    @CacheEvict(value = {"cartItems", "cartSummary"}, key = "#userId")
    public void removeFromCart(String userId, String itemId) {
        log.info("Removing from cart - userId: {}, itemId: {}", userId, itemId);
        
        CartItem cartItem = cartItemRepository.findById(itemId)
                .orElseThrow(() -> new ResourceNotFoundException("Cart item not found with id: " + itemId));

        validateCartOwnership(cartItem, userId);

        cartItemRepository.delete(cartItem);
        clearCartCache(userId);
        log.info("Cart item removed: {}", itemId);
    }

    @Override
    @CacheEvict(value = {"cartItems", "cartSummary"}, key = "#userId")
    public void clearCart(String userId) {
        log.info("Clearing cart for user: {}", userId);
        
        Cart cart = cartRepository.findByUserId(userId).orElse(null);
        if (cart != null) {
            cartItemRepository.deleteByCartId(cart.getId());
            clearCartCache(userId);
            log.info("Cart cleared for user: {}", userId);
        }
    }

    @Override
    @Cacheable(value = "cartSummary", key = "#userId", unless = "#result == null")
    public CartSummaryDTO getCartSummary(String userId) {
        log.debug("Getting cart summary for user: {}", userId);
        long startTime = System.nanoTime();
        
        // Try cache for subtotal
        BigDecimal cachedSubtotal = getCachedSubtotal(userId);
        if (cachedSubtotal != null) {
            log.debug("Cache hit for cart summary: {}", userId);
            // Get items from cache or fetch them
            List<CartItem> cartItems = getCachedCartItems(userId);
            if (cartItems != null) {
                return buildCartSummary(userId, cartItems, cachedSubtotal);
            }
        }
        
        Cart cart = cartRepository.findByUserId(userId).orElse(null);
        if (cart == null) {
            return buildEmptyCartSummary();
        }
        
        List<CartItem> cartItems = cartItemRepository.findByCartId(cart.getId());
        if (cartItems.isEmpty()) {
            cacheCartItems(userId, cartItems);
            cacheSubtotal(userId, BigDecimal.ZERO);
            return buildEmptyCartSummary();
        }
        
        // Batch fetch products
        Map<String, Product> productMap = batchFetchProducts(cartItems);
        
        // Calculate subtotal in one pass
        BigDecimal subtotal = calculateSubtotal(cartItems, productMap);
        
        // Cache results
        cacheCartItems(userId, cartItems);
        cacheSubtotal(userId, subtotal);
        
        long endTime = System.nanoTime();
        log.debug("Cart summary for user {} calculated in {} ms", userId, (endTime - startTime) / 1_000_000);
        
        return buildCartSummary(userId, cartItems, subtotal);
    }

    @Override
    public boolean isInCart(String userId, String productId) {
        Cart cart = cartRepository.findByUserId(userId).orElse(null);
        if (cart == null) return false;
        
        // Use cached items if available
        List<CartItem> cachedItems = getCachedCartItems(userId);
        if (cachedItems != null) {
            return cachedItems.stream().anyMatch(item -> item.getProductId().equals(productId));
        }
        
        return cartItemRepository.findByCartId(cart.getId()).stream()
                .anyMatch(item -> item.getProductId().equals(productId));
    }
    
    // ==================== Optimized Helper Methods ====================

    /**
     * Get or create cart - O(1)
     */
    private Cart getOrCreateCart(String userId) {
        return cartRepository.findByUserId(userId)
                .orElseGet(() -> {
                    Cart newCart = Cart.builder()
                            .userId(userId)
                            .build();
                    return cartRepository.save(newCart);
                });
    }

    /**
     * Validate cart ownership - O(1)
     */
    private void validateCartOwnership(CartItem cartItem, String userId) {
        if (!cartItem.getCart().getUserId().equals(userId)) {
            log.warn("Unauthorized access attempt - userId: {}, itemOwnerId: {}", userId, cartItem.getCart().getUserId());
            throw new RuntimeException("You don't have permission to modify this cart item");
        }
    }

    /**
     * Get product with caching - O(1)
     */
    private Product getProductWithCache(String productId) {
        // Simple cache for products (can be enhanced with proper cache)
        return productRepository.findById(productId).orElse(null);
    }

    /**
     * Batch fetch products - O(n) with single query
     */
    private Map<String, Product> batchFetchProducts(List<CartItem> cartItems) {
        List<String> productIds = cartItems.stream()
                .map(CartItem::getProductId)
                .distinct()
                .collect(Collectors.toList());
        
        return productRepository.findAllById(productIds)
                .stream()
                .collect(Collectors.toMap(Product::getId, Function.identity()));
    }

    /**
     * Calculate subtotal - O(n) with optimized BigDecimal operations
     */
    private BigDecimal calculateSubtotal(List<CartItem> cartItems, Map<String, Product> productMap) {
        return cartItems.stream()
                .map(item -> {
                    Product product = productMap.get(item.getProductId());
                    if (product == null || product.getSellingPrice() == null) {
                        return BigDecimal.ZERO;
                    }
                    return product.getSellingPrice().multiply(BigDecimal.valueOf(item.getQuantity()));
                })
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /**
     * Build cart summary - O(n)
     */
    private CartSummaryDTO buildCartSummary(String userId, List<CartItem> cartItems, BigDecimal subtotal) {
        int itemCount = cartItems.stream().mapToInt(CartItem::getQuantity).sum();
        
        List<CartItemDTO> itemDTOs = cartItems.stream()
                .map(item -> {
                    Product product = getProductWithCache(item.getProductId());
                    item.setProduct(product);
                    return entityMapper.toCartItemDTO(item);
                })
                .collect(Collectors.toList());

        return CartSummaryDTO.builder()
                .itemCount(itemCount)
                .subtotal(subtotal)
                .items(itemDTOs)
                .build();
    }

    /**
     * Build empty cart summary - O(1)
     */
    private CartSummaryDTO buildEmptyCartSummary() {
        return CartSummaryDTO.builder()
                .itemCount(0)
                .subtotal(BigDecimal.ZERO)
                .items(new ArrayList<>())
                .build();
    }

    // ==================== Caching Methods ====================

    /**
     * Get cached cart items - O(1)
     */
    private List<CartItem> getCachedCartItems(String userId) {
        Long timestamp = cacheTimestamp.get(userId);
        if (timestamp != null && System.currentTimeMillis() - timestamp < CACHE_EXPIRY_MS) {
            return cartItemCache.get(userId);
        }
        return null;
    }

    /**
     * Cache cart items - O(1)
     */
    private void cacheCartItems(String userId, List<CartItem> items) {
        cartItemCache.put(userId, items);
        cacheTimestamp.put(userId, System.currentTimeMillis());
    }

    /**
     * Get cached subtotal - O(1)
     */
    private BigDecimal getCachedSubtotal(String userId) {
        Long timestamp = cacheTimestamp.get(userId);
        if (timestamp != null && System.currentTimeMillis() - timestamp < CACHE_EXPIRY_MS) {
            return cartSubtotalCache.get(userId);
        }
        return null;
    }

    /**
     * Cache subtotal - O(1)
     */
    private void cacheSubtotal(String userId, BigDecimal subtotal) {
        cartSubtotalCache.put(userId, subtotal);
    }

    /**
     * Clear cart cache - O(1)
     */
    private void clearCartCache(String userId) {
        cartItemCache.remove(userId);
        cartSubtotalCache.remove(userId);
        cacheTimestamp.remove(userId);
    }
}