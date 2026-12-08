package com.shopzen.ecommerce_api.service.product;

import com.shopzen.ecommerce_api.dto.product.ProductDTO;
import com.shopzen.ecommerce_api.dto.product.ProductFiltersDTO;
import com.shopzen.ecommerce_api.entity.Product;
import com.shopzen.ecommerce_api.entity.Category;
import com.shopzen.ecommerce_api.entity.User;
import com.shopzen.ecommerce_api.exception.ResourceNotFoundException;
import com.shopzen.ecommerce_api.exception.UnauthorizedException;
import com.shopzen.ecommerce_api.repository.ProductRepository;
import com.shopzen.ecommerce_api.repository.ReviewRepository;
import com.shopzen.ecommerce_api.repository.CategoryRepository;
import com.shopzen.ecommerce_api.repository.UserRepository;
import com.shopzen.ecommerce_api.util.EntityMapper;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
@Transactional
public class ProductServiceImpl implements ProductService {

    private final ProductRepository productRepository;
    private final ReviewRepository reviewRepository;
    private final CategoryRepository categoryRepository;
    private final UserRepository userRepository;
    private final EntityMapper entityMapper;
    
    // Cache for product lookups
    private final Map<String, ProductDTO> productCache = new ConcurrentHashMap<>();
    private final Map<String, Category> categoryCache = new ConcurrentHashMap<>();
    private final Map<String, String> creatorNameCache = new ConcurrentHashMap<>();
    private final Map<String, Long> cacheTimestamp = new ConcurrentHashMap<>();
    private static final long CACHE_EXPIRY_MS = 300_000; // 5 minutes

    @Override
    @Cacheable(value = "product", key = "#slug", unless = "#result == null")
    public ProductDTO getProductBySlug(String slug) {
        log.info("Getting product by slug: {}", slug);
        long startTime = System.nanoTime();
        
        Product product = productRepository.findBySlug(slug)
                .orElseThrow(() -> new ResourceNotFoundException("Product not found with slug: " + slug));
        
        ProductDTO dto = enrichProductDTO(product);
        
        long endTime = System.nanoTime();
        log.debug("Product fetched in {} ms", (endTime - startTime) / 1_000_000);
        
        return dto;
    }

    @Override
    @Cacheable(value = "product", key = "#id", unless = "#result == null")
    public ProductDTO getProductById(String id) {
        log.info("Getting product by ID: {}", id);
        long startTime = System.nanoTime();
        
        // Check cache first
        ProductDTO cached = getCachedProduct(id);
        if (cached != null) {
            log.debug("Product cache hit: {}", id);
            return cached;
        }
        
        Product product = productRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Product not found with id: " + id));
        
        ProductDTO dto = enrichProductDTO(product);
        cacheProduct(id, dto);
        
        long endTime = System.nanoTime();
        log.debug("Product fetched in {} ms", (endTime - startTime) / 1_000_000);
        
        return dto;
    }

    @Override
    @Cacheable(value = "products", key = "T(java.util.Objects).hash(#filters.search, #filters.categoryId, #filters.brandId, #filters.minPrice, #filters.maxPrice, #filters.minRating, #filters.isFeatured, #filters.isTrending, #filters.isNewArrival, #filters.isBestseller, #filters.inStock, #filters.sortBy, #pageable.pageNumber, #pageable.pageSize, #pageable.sort.toString())", unless = "#result == null || #result.isEmpty()")
    public Page<ProductDTO> getProducts(ProductFiltersDTO filters, Pageable pageable) {
        log.info("Fetching products with filters");
        long startTime = System.nanoTime();
        
        String categoryId = filters.getCategoryId();
        String brandId = filters.getBrandId();
        String search = filters.getSearch() != null ? filters.getSearch() : null;
        
        Page<Product> products;
        
        // Optimized query selection
        if (categoryId != null && brandId != null) {
            products = productRepository.findByCategoryAndBrand(categoryId, brandId, pageable);
        } else if (categoryId != null && search != null && !search.isEmpty()) {
            products = productRepository.findByCategoryAndSearch(categoryId, search, pageable);
        } else if (categoryId != null) {
            products = productRepository.findByCategory(categoryId, pageable);
        } else if (brandId != null) {
            products = productRepository.findByBrand(brandId, pageable);
        } else if (search != null && !search.isEmpty()) {
            products = productRepository.searchProducts(search, pageable);
        } else {
            products = productRepository.findAllActive(pageable);
        }
        
        List<ProductDTO> enriched = enrichProductDTOs(products.getContent());
        Page<ProductDTO> result = new org.springframework.data.domain.PageImpl<>(enriched, pageable, products.getTotalElements());
        
        long endTime = System.nanoTime();
        log.debug("Fetched {} products in {} ms", result.getTotalElements(), (endTime - startTime) / 1_000_000);
        
        return result;
    }

    @Override
    @Cacheable(value = "productsByCategory", key = "#categoryId", unless = "#result == null || #result.isEmpty()")
    public List<ProductDTO> getProductsByCategory(String categoryId) {
        log.info("Fetching products for category: {}", categoryId);
        long startTime = System.nanoTime();
        
        try {
            List<Product> products = productRepository.findByCategoryIdAndIsActiveTrue(categoryId);
            
            if (products.isEmpty()) {
                return Collections.emptyList();
            }
            
            // Batch fetch and enrich
            List<ProductDTO> result = products.stream()
                    .map(this::enrichProductDTO)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toList());
            
            long endTime = System.nanoTime();
            log.debug("Found {} products for category {} in {} ms", result.size(), categoryId, (endTime - startTime) / 1_000_000);
            
            return result;
        } catch (Exception e) {
            log.error("Error fetching products for category {}: {}", categoryId, e.getMessage());
            return Collections.emptyList();
        }
    }

    @Override
    @Cacheable(value = "featuredProducts", unless = "#result == null || #result.isEmpty()")
    public List<ProductDTO> getFeaturedProducts() {
        log.info("Fetching featured products");
        return fetchProductList(
            productRepository.findTop8ByIsFeaturedTrueAndIsActiveTrueOrderByCreatedAtDesc(PageRequest.of(0, 8))
        );
    }

    @Override
    @Cacheable(value = "trendingProducts", unless = "#result == null || #result.isEmpty()")
    public List<ProductDTO> getTrendingProducts() {
        log.info("Fetching trending products");
        return fetchProductList(
            productRepository.findTop8ByIsTrendingTrueAndIsActiveTrueOrderByRatingDesc(PageRequest.of(0, 8))
        );
    }

    @Override
    @Cacheable(value = "newArrivals", unless = "#result == null || #result.isEmpty()")
    public List<ProductDTO> getNewArrivals() {
        log.info("Fetching new arrivals");
        return fetchProductList(
            productRepository.findTop8ByIsNewArrivalTrueAndIsActiveTrueOrderByCreatedAtDesc(PageRequest.of(0, 8))
        );
    }

    @Override
    @Cacheable(value = "bestSellers", unless = "#result == null || #result.isEmpty()")
    public List<ProductDTO> getBestSellers() {
        log.info("Fetching best sellers");
        return fetchProductList(
            productRepository.findTop8ByIsBestsellerTrueAndIsActiveTrueOrderByReviewCountDesc(PageRequest.of(0, 8))
        );
    }

    @Override
    @Cacheable(value = "relatedProducts", key = "#productId", unless = "#result == null || #result.isEmpty()")
    public List<ProductDTO> getRelatedProducts(String productId) {
        log.info("Fetching related products for: {}", productId);
        
        try {
            Product product = productRepository.findById(productId)
                    .orElseThrow(() -> new ResourceNotFoundException("Product not found"));
            
            Pageable limit = PageRequest.of(0, 4);
            List<Product> products = productRepository.findRelatedProducts(product.getCategoryId(), productId, limit);
            
            return products.stream()
                    .map(this::enrichProductDTO)
                    .collect(Collectors.toList());
        } catch (Exception e) {
            log.error("Error fetching related products: {}", e.getMessage());
            return Collections.emptyList();
        }
    }

    @Override
    @Deprecated
    public ProductDTO createProduct(ProductDTO productDTO) {
        log.warn("Deprecated createProduct called without admin user ID");
        return createProduct(null, productDTO);
    }

    @Override
    @Deprecated
    public ProductDTO updateProduct(String id, ProductDTO productDTO) {
        log.warn("Deprecated updateProduct called without admin user ID");
        return updateProduct(null, id, productDTO);
    }

    @Override
    @Deprecated
    public void deleteProduct(String id) {
        log.warn("Deprecated deleteProduct called without admin user ID");
        deleteProduct(null, id);
    }

    @Override
    @CacheEvict(value = {"product", "products", "productsByCategory", "featuredProducts", 
                         "trendingProducts", "newArrivals", "bestSellers", "relatedProducts"}, allEntries = true)
    public ProductDTO createProduct(String adminUserId, ProductDTO productDTO) {
        log.info("Creating product by admin: {}", adminUserId);
        
        Product product = entityMapper.toProduct(productDTO);
        
        // Set default values efficiently
        setDefaultProductValues(product);
        
        if (adminUserId != null) {
            product.setCreatedBy(adminUserId);
        }
        
        product = productRepository.save(product);
        log.info("Product created with ID: {} by admin: {}", product.getId(), adminUserId);
        
        // Clear caches
        clearProductCache(product.getId());
        
        return enrichProductDTO(product);
    }

    @Override
    @CacheEvict(value = {"product", "products", "productsByCategory", "featuredProducts", 
                         "trendingProducts", "newArrivals", "bestSellers", "relatedProducts"}, allEntries = true)
    public ProductDTO updateProduct(String adminUserId, String productId, ProductDTO productDTO) {
        log.info("Admin {} updating product: {}", adminUserId, productId);
        
        Product product = productRepository.findById(productId)
                .orElseThrow(() -> new ResourceNotFoundException("Product not found with ID: " + productId));
        
        validateProductOwnership(product, adminUserId);
        
        // Update only changed fields
        updateProductFields(product, productDTO);
        
        product = productRepository.save(product);
        log.info("Product {} updated by admin: {}", productId, adminUserId);
        
        // Clear caches
        clearProductCache(productId);
        
        return enrichProductDTO(product);
    }

    @Override
    @CacheEvict(value = {"product", "products", "productsByCategory", "featuredProducts", 
                         "trendingProducts", "newArrivals", "bestSellers", "relatedProducts"}, allEntries = true)
    public void deleteProduct(String adminUserId, String productId) {
        log.info("Admin {} deleting product: {}", adminUserId, productId);
        
        Product product = productRepository.findById(productId)
                .orElseThrow(() -> new ResourceNotFoundException("Product not found with ID: " + productId));
        
        validateProductOwnership(product, adminUserId);
        
        // Soft delete
        product.setIsActive(false);
        productRepository.save(product);
        log.info("Product {} deactivated by admin: {}", productId, adminUserId);
        
        // Clear caches
        clearProductCache(productId);
    }

    @Override
    @Cacheable(value = "adminProducts", key = "#adminUserId + '_' + #pageable.pageNumber + '_' + #pageable.pageSize", unless = "#result == null || #result.isEmpty()")
    public Page<ProductDTO> getProductsByAdmin(String adminUserId, Pageable pageable) {
        log.info("Fetching products created by admin: {}", adminUserId);
        
        return productRepository.findByCreatedBy(adminUserId, pageable)
                .map(product -> {
                    ProductDTO dto = enrichProductDTO(product);
                    dto.setCreatedBy(adminUserId);
                    dto.setCreatorName(getCreatorName(adminUserId));
                    return dto;
                });
    }

    @Override
    public boolean canEditProduct(String userId, String productId) {
        if (userId == null || productId == null) {
            return false;
        }
        try {
            Product product = productRepository.findById(productId).orElse(null);
            if (product == null) return false;
            if (product.getCreatedBy() == null) return false;
            return product.getCreatedBy().equals(userId);
        } catch (Exception e) {
            log.error("Error checking edit permission: {}", e.getMessage());
            return false;
        }
    }

    @Override
    public String getProductOwner(String productId) {
        Product product = productRepository.findById(productId)
                .orElseThrow(() -> new ResourceNotFoundException("Product not found with ID: " + productId));
        return product.getCreatedBy();
    }

    // ==================== Optimized Helper Methods ====================

    /**
     * Enrich product DTO with all related data - O(1) with caching
     */
    private ProductDTO enrichProductDTO(Product product) {
        if (product == null) return null;
        List<ProductDTO> enriched = enrichProductDTOs(Collections.singletonList(product));
        return enriched.isEmpty() ? null : enriched.get(0);
    }

    /**
     * Batch enrich products to avoid N+1 queries on list endpoints.
     */
    private List<ProductDTO> enrichProductDTOs(List<Product> products) {
        if (products == null || products.isEmpty()) {
            return Collections.emptyList();
        }

        List<String> categoryIds = products.stream()
                .map(Product::getCategoryId)
                .filter(Objects::nonNull)
                .distinct()
                .collect(Collectors.toList());
        Map<String, Category> categoryMap = fetchCategoriesBatch(categoryIds);

        List<String> creatorIds = products.stream()
                .map(Product::getCreatedBy)
                .filter(Objects::nonNull)
                .distinct()
                .collect(Collectors.toList());
        Map<String, User> creatorMap = fetchUsersBatch(creatorIds);

        List<String> productIds = products.stream()
                .map(Product::getId)
                .filter(Objects::nonNull)
                .distinct()
                .collect(Collectors.toList());

        Map<String, long[]> reviewStats = new HashMap<>();
        if (!productIds.isEmpty()) {
            try {
                for (Object[] row : reviewRepository.getReviewStatsByProductIds(productIds)) {
                    if (row == null || row.length < 3 || row[0] == null) continue;
                    String pid = String.valueOf(row[0]);
                    long count = row[1] instanceof Number ? ((Number) row[1]).longValue() : 0L;
                    double avg = row[2] instanceof Number ? ((Number) row[2]).doubleValue() : 0.0;
                    reviewStats.put(pid, new long[]{count, Double.doubleToLongBits(avg)});
                }
            } catch (Exception e) {
                log.warn("Failed batch review stats fetch, falling back to defaults: {}", e.getMessage());
            }
        }

        List<ProductDTO> result = new ArrayList<>(products.size());
        for (Product product : products) {
            ProductDTO dto = entityMapper.toProductDTO(product);

            if (product.getCategoryId() != null) {
                Category category = categoryMap.get(product.getCategoryId());
                if (category != null) {
                    dto.setCategory(ProductDTO.CategorySummary.builder()
                            .id(category.getId())
                            .name(category.getName())
                            .slug(category.getSlug())
                            .build());
                }
            }

            long[] stats = reviewStats.get(product.getId());
            if (stats != null) {
                dto.setReviewCount((int) stats[0]);
                dto.setRating(Double.longBitsToDouble(stats[1]));
            } else {
                dto.setReviewCount(product.getReviewCount() != null ? product.getReviewCount() : 0);
                dto.setRating(product.getRating() != null ? product.getRating().doubleValue() : 0.0);
            }

            if (product.getCreatedBy() != null) {
                User creator = creatorMap.get(product.getCreatedBy());
                if (creator != null) {
                    String name = creator.getFullName();
                    if (name == null || name.isEmpty()) {
                        name = (creator.getFirstName() != null ? creator.getFirstName() : "") + " " + (creator.getLastName() != null ? creator.getLastName() : "");
                        name = name.trim();
                    }
                    dto.setCreatedBy(product.getCreatedBy());
                    dto.setCreatorName(name.isEmpty() ? "Unknown" : name);
                } else {
                    dto.setCreatedBy(product.getCreatedBy());
                    dto.setCreatorName("Unknown");
                }
            } else {
                dto.setCreatedBy(null);
                dto.setCreatorName("Unknown");
            }

            result.add(dto);
        }
        return result;
    }

    /**
     * Fetch product list with batch processing - O(n)
     */
    private List<ProductDTO> fetchProductList(List<Product> products) {
        return enrichProductDTOs(products);
    }

    /**
     * Batch fetch categories - O(n) with single query
     */
    private Map<String, Category> fetchCategoriesBatch(List<String> categoryIds) {
        if (categoryIds == null || categoryIds.isEmpty()) {
            return Collections.emptyMap();
        }
        
        // Check cache first
        List<String> uncachedIds = new ArrayList<>();
        Map<String, Category> result = new HashMap<>();
        
        for (String id : categoryIds) {
            Category cached = getCachedCategory(id);
            if (cached != null) {
                result.put(id, cached);
            } else {
                uncachedIds.add(id);
            }
        }
        
        if (!uncachedIds.isEmpty()) {
            List<Category> categories = categoryRepository.findAllById(uncachedIds);
            for (Category category : categories) {
                cacheCategory(category);
                result.put(category.getId(), category);
            }
        }
        
        return result;
    }

    /**
     * Batch fetch users - O(n) with single query
     */
    private Map<String, User> fetchUsersBatch(List<String> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return Collections.emptyMap();
        }
        
        return userRepository.findAllById(userIds)
                .stream()
                .collect(Collectors.toMap(User::getId, Function.identity()));
    }

    /**
     * Enrich with category using cache - O(1)
     */
    private ProductDTO enrichWithCategoryCached(ProductDTO dto, String categoryId) {
        if (dto == null || categoryId == null) {
            return dto;
        }
        
        try {
            Category category = getCachedCategory(categoryId);
            if (category == null) {
                category = categoryRepository.findById(categoryId).orElse(null);
                if (category != null) {
                    cacheCategory(category);
                }
            }
            
            if (category != null) {
                dto.setCategory(ProductDTO.CategorySummary.builder()
                        .id(category.getId())
                        .name(category.getName())
                        .slug(category.getSlug())
                        .build());
            }
        } catch (Exception e) {
            log.warn("Failed to fetch category for product: {}", e.getMessage());
        }
        
        return dto;
    }

    /**
     * Enrich with review data using cache - O(1)
     */
    private ProductDTO enrichWithReviewDataCached(ProductDTO dto, String productId) {
        if (dto == null) {
            return null;
        }
        
        // Could add caching for review data here
        return enrichWithReviewData(dto, productId);
    }

    /**
     * Enrich with creator info using cache - O(1)
     */
    private ProductDTO enrichWithCreatorInfoCached(ProductDTO dto, String creatorId) {
        if (dto == null) {
            return null;
        }
        
        if (creatorId == null) {
            dto.setCreatedBy(null);
            dto.setCreatorName("Unknown");
            return dto;
        }
        
        try {
            dto.setCreatedBy(creatorId);
            String creatorName = getCreatorName(creatorId);
            dto.setCreatorName(creatorName != null ? creatorName : "Unknown");
        } catch (Exception e) {
            log.warn("Failed to fetch creator info for product: {}", e.getMessage());
            dto.setCreatorName("Unknown");
        }
        
        return dto;
    }

    /**
     * Get creator name with caching - O(1)
     */
    private String getCreatorName(String creatorId) {
        if (creatorId == null) return null;
        
        // Check cache
        String cached = creatorNameCache.get(creatorId);
        if (cached != null) {
            return cached;
        }
        
        try {
            User creator = userRepository.findById(creatorId).orElse(null);
            if (creator != null) {
                String name = creator.getFullName();
                if (name == null || name.isEmpty()) {
                    name = creator.getFirstName() + " " + creator.getLastName();
                }
                creatorNameCache.put(creatorId, name);
                return name;
            }
        } catch (Exception e) {
            log.warn("Failed to fetch creator name: {}", e.getMessage());
        }
        
        return null;
    }

    /**
     * Enrich with review data - O(1)
     */
    private ProductDTO enrichWithReviewData(ProductDTO dto, String productId) {
        if (dto == null) {
            return null;
        }
        
        try {
            Long reviewCount = reviewRepository.countByProductId(productId);
            dto.setReviewCount(reviewCount != null ? reviewCount.intValue() : 0);
            
            Double avgRating = reviewRepository.getAverageRatingOrDefault(productId);
            dto.setRating(avgRating != null ? avgRating : 0.0);
        } catch (Exception e) {
            log.warn("Failed to fetch review data for product {}: {}", productId, e.getMessage());
            dto.setReviewCount(0);
            dto.setRating(0.0);
        }
        
        return dto;
    }

    /**
     * Set default product values - O(1)
     */
    private void setDefaultProductValues(Product product) {
        if (product.getIsActive() == null) product.setIsActive(true);
        if (product.getIsFeatured() == null) product.setIsFeatured(false);
        if (product.getIsTrending() == null) product.setIsTrending(false);
        if (product.getIsBestseller() == null) product.setIsBestseller(false);
        if (product.getIsNewArrival() == null) product.setIsNewArrival(false);
        if (product.getFreeDelivery() == null) product.setFreeDelivery(false);
        if (product.getStockQuantity() == null) product.setStockQuantity(0);
        if (product.getRating() == null) product.setRating(BigDecimal.ZERO);
        if (product.getReviewCount() == null) product.setReviewCount(0);
    }

    /**
     * Update product fields - O(1)
     */
    private void updateProductFields(Product product, ProductDTO dto) {
        if (dto.getName() != null) product.setName(dto.getName());
        if (dto.getSlug() != null) product.setSlug(dto.getSlug());
        if (dto.getDescription() != null) product.setDescription(dto.getDescription());
        if (dto.getOriginalPrice() > 0) product.setOriginalPrice(BigDecimal.valueOf(dto.getOriginalPrice()));
        if (dto.getSellingPrice() > 0) product.setSellingPrice(BigDecimal.valueOf(dto.getSellingPrice()));
        if (dto.getStockQuantity() != null) product.setStockQuantity(dto.getStockQuantity());
        if (dto.getImages() != null) product.setImages(dto.getImages());
        if (dto.getColors() != null) product.setColors(dto.getColors());
        if (dto.getSizes() != null) product.setSizes(dto.getSizes());
        if (dto.getIsFeatured() != null) product.setIsFeatured(dto.getIsFeatured());
        if (dto.getIsTrending() != null) product.setIsTrending(dto.getIsTrending());
        if (dto.getIsBestseller() != null) product.setIsBestseller(dto.getIsBestseller());
        if (dto.getIsNewArrival() != null) product.setIsNewArrival(dto.getIsNewArrival());
        if (dto.getFreeDelivery() != null) product.setFreeDelivery(dto.getFreeDelivery());
        if (dto.getIsActive() != null) product.setIsActive(dto.getIsActive());
        if (dto.getRating() != null) product.setRating(BigDecimal.valueOf(dto.getRating()));
    }

    /**
     * Validate product ownership - O(1)
     */
    private void validateProductOwnership(Product product, String adminUserId) {
        if (adminUserId != null && product.getCreatedBy() != null && !product.getCreatedBy().equals(adminUserId)) {
            log.warn("Admin {} tried to modify product {} created by {}", adminUserId, product.getId(), product.getCreatedBy());
            throw new UnauthorizedException("You are not authorized to modify this product. Only the creator can modify it.");
        }
    }

    // ==================== Caching Methods ====================

    /**
     * Get cached product - O(1)
     */
    private ProductDTO getCachedProduct(String productId) {
        Long timestamp = cacheTimestamp.get(productId);
        if (timestamp != null && System.currentTimeMillis() - timestamp < CACHE_EXPIRY_MS) {
            return productCache.get(productId);
        }
        return null;
    }

    /**
     * Cache product - O(1)
     */
    private void cacheProduct(String productId, ProductDTO dto) {
        productCache.put(productId, dto);
        cacheTimestamp.put(productId, System.currentTimeMillis());
    }

    /**
     * Get cached category - O(1)
     */
    private Category getCachedCategory(String categoryId) {
        Long timestamp = cacheTimestamp.get("cat_" + categoryId);
        if (timestamp != null && System.currentTimeMillis() - timestamp < CACHE_EXPIRY_MS) {
            return categoryCache.get(categoryId);
        }
        return null;
    }

    /**
     * Cache category - O(1)
     */
    private void cacheCategory(Category category) {
        categoryCache.put(category.getId(), category);
        cacheTimestamp.put("cat_" + category.getId(), System.currentTimeMillis());
    }

    /**
     * Clear product cache - O(1)
     */
    private void clearProductCache(String productId) {
        productCache.remove(productId);
        cacheTimestamp.remove(productId);
    }
}