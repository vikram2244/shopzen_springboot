package com.shopzen.ecommerce_api.service.coupon;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.shopzen.ecommerce_api.dto.coupon.ApplyCouponRequestDTO;
import com.shopzen.ecommerce_api.dto.coupon.CouponDTO;
import com.shopzen.ecommerce_api.dto.coupon.CouponRequestDTO;
import com.shopzen.ecommerce_api.dto.coupon.CouponValidationResultDTO;
import com.shopzen.ecommerce_api.entity.Coupon;
import com.shopzen.ecommerce_api.entity.Product;
import com.shopzen.ecommerce_api.entity.User;
import com.shopzen.ecommerce_api.exception.ResourceNotFoundException;
import com.shopzen.ecommerce_api.exception.UnauthorizedException;
import com.shopzen.ecommerce_api.repository.CouponRepository;
import com.shopzen.ecommerce_api.repository.ProductRepository;
import com.shopzen.ecommerce_api.repository.UserRepository;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Transactional
@Slf4j
public class CouponServiceImpl implements CouponService {

    private final CouponRepository couponRepository;
    private final ProductRepository productRepository;
    private final UserRepository userRepository;
    private static final DateTimeFormatter FORMATTER = DateTimeFormatter.ISO_LOCAL_DATE_TIME;
    
    // Cache for coupon lookups
    private final Map<String, CouponDTO> couponCache = new ConcurrentHashMap<>();
    private final Map<String, Long> cacheTimestamp = new ConcurrentHashMap<>();
    private static final long CACHE_EXPIRY_MS = 300_000; // 5 minutes
    
    // Pre-compiled date formatters
    private static final List<DateTimeFormatter> DATE_FORMATTERS = List.of(
        DateTimeFormatter.ISO_LOCAL_DATE_TIME,
        DateTimeFormatter.ISO_LOCAL_DATE,
        DateTimeFormatter.ofPattern("yyyy-MM-dd"),
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"),
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    );

    @Override
    @Cacheable(value = "publicCoupons", unless = "#result == null || #result.isEmpty()")
    public List<CouponDTO> getPublicActiveCoupons() {
        log.info("Fetching all public active coupons");
        long startTime = System.nanoTime();
        
        try {
            List<Coupon> coupons = couponRepository.findByIsActiveTrue()
                    .stream()
                    .filter(Coupon::isValid)
                    .collect(Collectors.toList());
            
            List<CouponDTO> result = convertToDTOBatch(coupons);
            
            long endTime = System.nanoTime();
            log.debug("Fetched {} public coupons in {} ms", result.size(), (endTime - startTime) / 1_000_000);
            
            return result;
        } catch (Exception e) {
            log.error("Error fetching public active coupons: {}", e.getMessage());
            return List.of();
        }
    }

    @Override
    public List<CouponDTO> getPublicActiveCouponsForProducts(List<String> productIds) {
        log.info("Fetching public active coupons for {} products", productIds != null ? productIds.size() : 0);
        
        if (productIds == null || productIds.isEmpty()) {
            return List.of();
        }
        
        try {
            // Use Set for O(1) lookups
            Set<String> productIdSet = new HashSet<>(productIds);
            
            List<Coupon> coupons = couponRepository.findActiveCouponsForProducts(
                new ArrayList<>(productIdSet), 
                LocalDateTime.now()
            );
            
            // Filter coupons that apply to any of the products
            return coupons.stream()
                    .filter(coupon -> {
                        if (coupon.getProducts() == null || coupon.getProducts().isEmpty()) {
                            return true; // Coupon applies to all products
                        }
                        return coupon.getProducts().stream()
                                .anyMatch(p -> productIdSet.contains(p.getId()));
                    })
                    .map(this::toDTO)
                    .collect(Collectors.toList());
        } catch (Exception e) {
            log.error("Error fetching public active coupons for products: {}", e.getMessage());
            return List.of();
        }
    }

    @Override
    @Cacheable(value = "coupon", key = "#code", unless = "#result == null")
    public CouponDTO getPublicCouponByCode(String code) {
        log.info("Fetching public coupon by code: {}", code);
        return getCouponByCodeInternal(code.toUpperCase());
    }

    @Override
    public CouponValidationResultDTO validatePublicCoupon(ApplyCouponRequestDTO request) {
        log.info("Validating public coupon: {} with subtotal: {}", request.getCode(), request.getSubtotal());
        return validateCouponInternal(request.getCode().toUpperCase(), BigDecimal.valueOf(request.getSubtotal()), null);
    }

    @Override
    public List<CouponDTO> getActiveCoupons(String adminUserId) {
        log.info("Fetching all active coupons for admin: {}", adminUserId);
        
        try {
            return couponRepository.findByIsActiveTrueAndCreatedBy(adminUserId)
                    .stream()
                    .filter(Coupon::isValid)
                    .map(this::toDTO)
                    .collect(Collectors.toList());
        } catch (Exception e) {
            log.error("Error fetching active coupons: {}", e.getMessage());
            return List.of();
        }
    }

    @Override
    public CouponDTO getCouponByCode(String adminUserId, String code) {
        log.info("Fetching coupon by code: {} for admin: {}", code, adminUserId);
        
        Coupon coupon = couponRepository.findByCodeAndIsActiveTrueAndCreatedBy(
            code.toUpperCase(), 
            adminUserId
        ).orElseThrow(() -> new ResourceNotFoundException("Coupon not found: " + code));
        
        return toDTO(coupon);
    }

    @Override
    public CouponValidationResultDTO validateCoupon(String adminUserId, ApplyCouponRequestDTO request) {
        log.info("Validating coupon: {} for admin: {} with subtotal: {}", 
            request.getCode(), adminUserId, request.getSubtotal());
        
        String code = request.getCode().toUpperCase();
        BigDecimal subtotal = BigDecimal.valueOf(request.getSubtotal());

        try {
            Coupon coupon = couponRepository.findByCodeAndIsActiveTrueAndCreatedBy(code, adminUserId)
                    .orElseThrow(() -> new RuntimeException("Coupon not found"));

            return validateCouponInternal(code, subtotal, coupon);
        } catch (Exception e) {
            log.error("Error validating coupon: {}", e.getMessage());
            return CouponValidationResultDTO.builder()
                    .valid(false)
                    .message("Invalid coupon code")
                    .discountAmount(0.0)
                    .build();
        }
    }

    // ==================== validateCouponInternal Method ====================
    
    /**
     * Internal validation method - O(1)
     */
    private CouponValidationResultDTO validateCouponInternal(String code, BigDecimal subtotal, Coupon existingCoupon) {
        try {
            // Try to get coupon from cache first
            Coupon coupon = existingCoupon;
            if (coupon == null) {
                // Check cache
                CouponDTO cached = getCachedCoupon(code);
                if (cached != null) {
                    // Convert DTO back to entity for validation
                    // Note: This is simplified - in production you'd want a proper way to recreate the entity
                    coupon = couponRepository.findByCodeAndIsActiveTrue(code)
                            .orElseThrow(() -> new RuntimeException("Coupon not found"));
                } else {
                    coupon = couponRepository.findByCodeAndIsActiveTrue(code)
                            .orElseThrow(() -> new RuntimeException("Coupon not found"));
                }
            }

            if (!coupon.isValid()) {
                return CouponValidationResultDTO.builder()
                        .valid(false)
                        .message("Coupon is expired or no longer valid")
                        .discountAmount(0.0)
                        .build();
            }

            if (subtotal.compareTo(coupon.getMinOrderAmount()) < 0) {
                return CouponValidationResultDTO.builder()
                        .valid(false)
                        .message("Minimum order amount of " + coupon.getMinOrderAmount() + " required")
                        .discountAmount(0.0)
                        .build();
            }

            BigDecimal discount = coupon.calculateDiscount(subtotal);

            return CouponValidationResultDTO.builder()
                    .valid(true)
                    .message("Coupon applied successfully")
                    .discountAmount(discount.doubleValue())
                    .coupon(toDTO(coupon))
                    .build();

        } catch (Exception e) {
            log.error("Error validating coupon {}: {}", code, e.getMessage());
            return CouponValidationResultDTO.builder()
                    .valid(false)
                    .message("Invalid coupon code: " + e.getMessage())
                    .discountAmount(0.0)
                    .build();
        }
    }

    @Override
    @CacheEvict(value = {"publicCoupons", "coupon"}, allEntries = true)
    public CouponDTO createCoupon(String adminUserId, CouponRequestDTO request) {
        log.info("Creating new coupon for admin: {}", adminUserId);
        
        validateCouponRequest(request);
        validateAdmin(adminUserId);
        
        // Check duplicate code
        if (couponRepository.findByCodeAndCreatedBy(request.getCode().toUpperCase(), adminUserId).isPresent()) {
            throw new RuntimeException("Coupon code already exists: " + request.getCode());
        }

        LocalDateTime expiresAt = parseExpiresAt(request.getExpiresAt());
        List<Product> products = validateAndFetchProducts(adminUserId, request.getProductIds());

        Coupon coupon = Coupon.builder()
                .code(request.getCode().toUpperCase())
                .description(optimizeString(request.getDescription()))
                .discountType(request.getDiscountType() != null ? request.getDiscountType() : "percentage")
                .discountValue(BigDecimal.valueOf(request.getDiscountValue()))
                .minOrderAmount(request.getMinOrderAmount() != null ? BigDecimal.valueOf(request.getMinOrderAmount()) : BigDecimal.ZERO)
                .maxDiscount(request.getMaxDiscount() != null ? BigDecimal.valueOf(request.getMaxDiscount()) : null)
                .usageLimit(request.getUsageLimit())
                .usedCount(0)
                .isActive(request.getIsActive() != null ? request.getIsActive() : true)
                .expiresAt(expiresAt)
                .createdBy(adminUserId)
                .products(products)
                .build();

        coupon = couponRepository.save(coupon);
        log.info("Coupon created with ID: {} by admin: {} for {} products", 
            coupon.getId(), adminUserId, products.size());
        
        clearCouponCache();
        
        return toDTO(coupon);
    }

    @Override
    @CacheEvict(value = {"publicCoupons", "coupon"}, allEntries = true)
    public CouponDTO updateCoupon(String adminUserId, String id, CouponRequestDTO request) {
        log.info("Admin {} updating coupon with ID: {}", adminUserId, id);
        
        validateCouponRequest(request);
        
        Coupon coupon = findCouponOrThrow(id);
        validateCouponOwnership(coupon, adminUserId);

        // Check duplicate code
        if (!coupon.getCode().equals(request.getCode().toUpperCase())) {
            if (couponRepository.findByCodeAndCreatedBy(request.getCode().toUpperCase(), adminUserId).isPresent()) {
                throw new RuntimeException("Coupon code already exists: " + request.getCode());
            }
        }

        LocalDateTime expiresAt = parseExpiresAt(request.getExpiresAt());
        List<Product> products = validateAndFetchProducts(adminUserId, request.getProductIds());

        // Only update changed fields
        boolean hasChanges = false;
        
        if (!coupon.getCode().equals(request.getCode().toUpperCase())) {
            coupon.setCode(request.getCode().toUpperCase());
            hasChanges = true;
        }
        if (request.getDescription() != null && !request.getDescription().equals(coupon.getDescription())) {
            coupon.setDescription(optimizeString(request.getDescription()));
            hasChanges = true;
        }
        if (request.getDiscountType() != null && !request.getDiscountType().equals(coupon.getDiscountType())) {
            coupon.setDiscountType(request.getDiscountType());
            hasChanges = true;
        }
        if (request.getDiscountValue() != null && 
            !BigDecimal.valueOf(request.getDiscountValue()).equals(coupon.getDiscountValue())) {
            coupon.setDiscountValue(BigDecimal.valueOf(request.getDiscountValue()));
            hasChanges = true;
        }
        if (request.getMinOrderAmount() != null && 
            !BigDecimal.valueOf(request.getMinOrderAmount()).equals(coupon.getMinOrderAmount())) {
            coupon.setMinOrderAmount(BigDecimal.valueOf(request.getMinOrderAmount()));
            hasChanges = true;
        }
        if (request.getMaxDiscount() != null && 
            (coupon.getMaxDiscount() == null || 
             !BigDecimal.valueOf(request.getMaxDiscount()).equals(coupon.getMaxDiscount()))) {
            coupon.setMaxDiscount(BigDecimal.valueOf(request.getMaxDiscount()));
            hasChanges = true;
        }
        if (request.getUsageLimit() != null && !request.getUsageLimit().equals(coupon.getUsageLimit())) {
            coupon.setUsageLimit(request.getUsageLimit());
            hasChanges = true;
        }
        if (request.getIsActive() != null && !request.getIsActive().equals(coupon.getIsActive())) {
            coupon.setIsActive(request.getIsActive());
            hasChanges = true;
        }
        if (!Objects.equals(expiresAt, coupon.getExpiresAt())) {
            coupon.setExpiresAt(expiresAt);
            hasChanges = true;
        }
        if (!areProductListsEqual(coupon.getProducts(), products)) {
            coupon.setProducts(products);
            hasChanges = true;
        }

        if (hasChanges) {
            coupon = couponRepository.save(coupon);
            log.info("Coupon updated with ID: {}", coupon.getId());
        } else {
            log.debug("No changes detected for coupon: {}", id);
        }
        
        clearCouponCache();
        
        return toDTO(coupon);
    }

    @Override
    @CacheEvict(value = {"publicCoupons", "coupon"}, allEntries = true)
    public void deleteCoupon(String adminUserId, String id) {
        log.info("Admin {} deleting coupon with ID: {}", adminUserId, id);
        
        Coupon coupon = findCouponOrThrow(id);
        validateCouponOwnership(coupon, adminUserId);
        
        couponRepository.deleteById(id);
        log.info("Coupon deleted with ID: {}", id);
        
        clearCouponCache();
    }

    @Override
    @CacheEvict(value = {"publicCoupons", "coupon"}, allEntries = true)
    public CouponDTO toggleCouponStatus(String adminUserId, String id) {
        log.info("Admin {} toggling coupon status for ID: {}", adminUserId, id);
        
        Coupon coupon = findCouponOrThrow(id);
        validateCouponOwnership(coupon, adminUserId);
        
        coupon.setIsActive(!coupon.getIsActive());
        coupon = couponRepository.save(coupon);
        log.info("Coupon status toggled to: {}", coupon.getIsActive());
        
        clearCouponCache();
        
        return toDTO(coupon);
    }

    @Override
    public Page<CouponDTO> getCouponsByAdmin(String adminUserId, Pageable pageable) {
        log.info("Fetching coupons created by admin: {}", adminUserId);
        return couponRepository.findByCreatedBy(adminUserId, pageable)
                .map(this::toDTO);
    }

    @Override
    public Page<CouponDTO> getCouponsByAdminAndStatus(String adminUserId, Boolean isActive, Pageable pageable) {
        log.info("Fetching coupons for admin: {} with status: {}", adminUserId, isActive);
        return couponRepository.findByCreatedByAndIsActive(adminUserId, isActive, pageable)
                .map(this::toDTO);
    }

    @Override
    public Page<CouponDTO> searchCouponsByAdmin(String adminUserId, String search, Pageable pageable) {
        log.info("Searching coupons for admin: {} with search: {}", adminUserId, search);
        return couponRepository.searchByCreatedBy(adminUserId, optimizeString(search), pageable)
                .map(this::toDTO);
    }

    @Override
    public boolean canEditCoupon(String userId, String couponId) {
        if (userId == null || couponId == null) {
            return false;
        }
        try {
            Coupon coupon = couponRepository.findById(couponId).orElse(null);
            if (coupon == null) return false;
            if (coupon.getCreatedBy() == null) return false;
            return coupon.getCreatedBy().equals(userId);
        } catch (Exception e) {
            log.error("Error checking edit permission: {}", e.getMessage());
            return false;
        }
    }

    @Override
    public CouponDTO getCouponById(String adminUserId, String couponId) {
        log.info("Admin {} fetching coupon by ID: {}", adminUserId, couponId);
        
        Coupon coupon = findCouponOrThrow(couponId);
        validateCouponOwnership(coupon, adminUserId);
        
        return toDTO(coupon);
    }

    // ==================== Helper Methods ====================

    /**
     * Get coupon by code with caching - O(1)
     */
    private CouponDTO getCouponByCodeInternal(String code) {
        // Check cache first
        CouponDTO cached = getCachedCoupon(code);
        if (cached != null) {
            return cached;
        }
        
        Coupon coupon = couponRepository.findByCodeAndIsActiveTrue(code)
                .orElseThrow(() -> new ResourceNotFoundException("Coupon not found: " + code));
        
        CouponDTO dto = toDTO(coupon);
        cacheCoupon(code, dto);
        return dto;
    }

    /**
     * Validate coupon request - O(1)
     */
    private void validateCouponRequest(CouponRequestDTO request) {
        if (request == null) {
            throw new IllegalArgumentException("Coupon request cannot be null");
        }
        if (request.getCode() == null || request.getCode().trim().isEmpty()) {
            throw new IllegalArgumentException("Coupon code is required");
        }
        if (request.getDiscountValue() == null || request.getDiscountValue() <= 0) {
            throw new IllegalArgumentException("Discount value must be greater than 0");
        }
    }

    /**
     * Validate admin - O(1)
     */
    private void validateAdmin(String adminUserId) {
        User admin = userRepository.findById(adminUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Admin not found with ID: " + adminUserId));
        
        if (!admin.getIsAdmin()) {
            throw new UnauthorizedException("User is not an admin");
        }
    }

    /**
     * Find coupon or throw - O(1)
     */
    private Coupon findCouponOrThrow(String id) {
        return couponRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Coupon not found with ID: " + id));
    }

    /**
     * Validate coupon ownership - O(1)
     */
    private void validateCouponOwnership(Coupon coupon, String adminUserId) {
        if (coupon.getCreatedBy() == null || !coupon.getCreatedBy().equals(adminUserId)) {
            log.warn("Admin {} tried to modify coupon {} created by {}", 
                adminUserId, coupon.getId(), coupon.getCreatedBy());
            throw new UnauthorizedException("You are not authorized to modify this coupon. Only the creator can modify it.");
        }
    }

    /**
     * Validate and fetch products in batch - O(n)
     */
    private List<Product> validateAndFetchProducts(String adminUserId, List<String> productIds) {
        if (productIds == null || productIds.isEmpty()) {
            return new ArrayList<>();
        }
        
        // Use Set for O(1) lookups
        Set<String> productIdSet = new HashSet<>(productIds);
        
        // Batch fetch products
        List<Product> products = productRepository.findAllById(new ArrayList<>(productIdSet));
        
        // Validate ownership
        for (Product product : products) {
            if (product.getCreatedBy() == null || !product.getCreatedBy().equals(adminUserId)) {
                log.warn("Product {} does not belong to admin {}", product.getId(), adminUserId);
                throw new UnauthorizedException("Product " + product.getName() + " does not belong to you");
            }
        }
        
        return products;
    }

    /**
     * Parse expiresAt with multiple formatters - O(1)
     */
    private LocalDateTime parseExpiresAt(String expiresAtStr) {
        if (expiresAtStr == null || expiresAtStr.isEmpty()) {
            return null;
        }
        
        for (DateTimeFormatter formatter : DATE_FORMATTERS) {
            try {
                return LocalDateTime.parse(expiresAtStr, formatter);
            } catch (DateTimeParseException ignored) {
                // Try next formatter
            }
        }
        
        // Try parsing as date only
        try {
            LocalDate date = LocalDate.parse(expiresAtStr);
            return date.atTime(LocalTime.MAX);
        } catch (DateTimeParseException e) {
            log.warn("Could not parse expiresAt: {}, using null", expiresAtStr);
            return null;
        }
    }

    /**
     * Check if product lists are equal - O(n)
     */
    private boolean areProductListsEqual(List<Product> list1, List<Product> list2) {
        if (list1 == null && list2 == null) return true;
        if (list1 == null || list2 == null) return false;
        if (list1.size() != list2.size()) return false;
        
        Set<String> ids1 = list1.stream().map(Product::getId).collect(Collectors.toSet());
        Set<String> ids2 = list2.stream().map(Product::getId).collect(Collectors.toSet());
        return ids1.equals(ids2);
    }

    /**
     * Optimize string - O(n)
     */
    private String optimizeString(String value) {
        if (value == null) return null;
        return value.trim().replaceAll("\\s+", " ");
    }

    /**
     * Batch convert to DTO - O(n)
     */
    private List<CouponDTO> convertToDTOBatch(List<Coupon> coupons) {
        if (coupons == null || coupons.isEmpty()) {
            return new ArrayList<>();
        }
        return coupons.stream()
                .map(this::toDTO)
                .collect(Collectors.toList());
    }

    /**
     * Convert to DTO - O(n) where n = number of products
     */
    private CouponDTO toDTO(Coupon coupon) {
        if (coupon == null) return null;
        
        List<String> productIds = coupon.getProducts() != null 
            ? coupon.getProducts().stream()
                .map(Product::getId)
                .collect(Collectors.toList())
            : List.of();
        
        List<CouponDTO.ProductSummary> productSummaries = coupon.getProducts() != null
            ? coupon.getProducts().stream()
                .map(p -> CouponDTO.ProductSummary.builder()
                    .id(p.getId())
                    .name(p.getName())
                    .slug(p.getSlug())
                    .sellingPrice(p.getSellingPrice() != null ? p.getSellingPrice().doubleValue() : 0.0)
                    .build())
                .collect(Collectors.toList())
            : List.of();
        
        return CouponDTO.builder()
                .id(coupon.getId())
                .code(coupon.getCode())
                .description(coupon.getDescription())
                .discountType(coupon.getDiscountType())
                .discountValue(coupon.getDiscountValue() != null ? coupon.getDiscountValue().doubleValue() : 0.0)
                .minOrderAmount(coupon.getMinOrderAmount() != null ? coupon.getMinOrderAmount().doubleValue() : 0.0)
                .maxDiscount(coupon.getMaxDiscount() != null ? coupon.getMaxDiscount().doubleValue() : null)
                .usageLimit(coupon.getUsageLimit())
                .usedCount(coupon.getUsedCount() != null ? coupon.getUsedCount() : 0)
                .isActive(coupon.getIsActive() != null ? coupon.getIsActive() : true)
                .expiresAt(coupon.getExpiresAt())
                .createdAt(coupon.getCreatedAt() != null ? coupon.getCreatedAt().format(FORMATTER) : null)
                .updatedAt(coupon.getUpdatedAt() != null ? coupon.getUpdatedAt().format(FORMATTER) : null)
                .createdBy(coupon.getCreatedBy())
                .productIds(productIds)
                .products(productSummaries)
                .build();
    }

    // ==================== Caching Methods ====================

    /**
     * Get cached coupon - O(1)
     */
    private CouponDTO getCachedCoupon(String code) {
        Long timestamp = cacheTimestamp.get(code);
        if (timestamp != null && System.currentTimeMillis() - timestamp < CACHE_EXPIRY_MS) {
            return couponCache.get(code);
        }
        return null;
    }

    /**
     * Cache coupon - O(1)
     */
    private void cacheCoupon(String code, CouponDTO coupon) {
        couponCache.put(code, coupon);
        cacheTimestamp.put(code, System.currentTimeMillis());
    }

    /**
     * Clear coupon cache - O(1)
     */
    private void clearCouponCache() {
        couponCache.clear();
        cacheTimestamp.clear();
    }
}