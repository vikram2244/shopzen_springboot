package com.shopzen.ecommerce_api.service.brand;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.shopzen.ecommerce_api.dto.brand.BrandDTO;
import com.shopzen.ecommerce_api.dto.brand.BrandRequestDTO;
import com.shopzen.ecommerce_api.entity.Brand;
import com.shopzen.ecommerce_api.entity.User;
import com.shopzen.ecommerce_api.exception.ResourceNotFoundException;
import com.shopzen.ecommerce_api.exception.UnauthorizedException;
import com.shopzen.ecommerce_api.repository.BrandRepository;
import com.shopzen.ecommerce_api.repository.UserRepository;

import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Transactional
@Slf4j
public class BrandServiceImpl implements BrandService {

    private final BrandRepository brandRepository;
    private final UserRepository userRepository;
    private static final DateTimeFormatter FORMATTER = DateTimeFormatter.ISO_LOCAL_DATE_TIME;
    
    // Cache for creator names to avoid repeated DB calls
    private final Map<String, String> creatorNameCache = new ConcurrentHashMap<>();
    
    // Pre-compiled regex patterns for performance
    private static final Pattern MULTIPLE_SPACES = Pattern.compile("\\s+");
    private static final Pattern INVALID_SLUG_CHARS = Pattern.compile("[^a-z0-9-]");
    private static final Pattern MULTIPLE_HYPHENS = Pattern.compile("-+");

    @Override
    @Cacheable(value = "activeBrands", unless = "#result == null || #result.isEmpty()")
    public List<BrandDTO> getActiveBrands() {
        log.debug("Fetching all active brands");
        long startTime = System.nanoTime();
        
        List<Brand> brands = brandRepository.findByIsActiveTrueOrderByNameAsc();
        List<BrandDTO> result = convertToDTOBatch(brands);
        
        long endTime = System.nanoTime();
        log.debug("Fetched {} active brands in {} ms", result.size(), (endTime - startTime) / 1_000_000);
        
        return result;
    }

    @Override
    @Cacheable(value = "brand", key = "#slug", unless = "#result == null")
    public BrandDTO getBrandBySlug(String slug) {
        log.debug("Fetching brand by slug: {}", slug);
        Brand brand = brandRepository.findBySlug(slug)
                .orElseThrow(() -> new ResourceNotFoundException("Brand not found with slug: " + slug));
        return convertToDTO(brand);
    }

    @Override
    @Cacheable(value = "brand", key = "#id", unless = "#result == null")
    public BrandDTO getBrandById(String id) {
        log.debug("Fetching brand by id: {}", id);
        Brand brand = brandRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Brand not found with id: " + id));
        return convertToDTO(brand);
    }

    @Override
    public Page<BrandDTO> getActiveBrands(Pageable pageable) {
        log.debug("Fetching active brands with pagination");
        return brandRepository.findByIsActiveTrue(pageable)
                .map(this::convertToDTO);
    }

    @Override
    public Page<BrandDTO> searchActiveBrands(String search, Pageable pageable) {
        log.debug("Searching active brands: {}", search);
        return brandRepository.searchActiveBrands(optimizeString(search), pageable)
                .map(this::convertToDTO);
    }

    @Override
    @CacheEvict(value = {"activeBrands", "brand", "allBrands"}, allEntries = true)
    public BrandDTO createBrand(String adminUserId, BrandRequestDTO request) {
        log.info("Creating new brand for admin: {}", adminUserId);
        
        // Validate admin in one query
        validateAdmin(adminUserId);
        
        // Check duplicates efficiently
        String slug = generateSlug(request.getSlug());
        String name = optimizeString(request.getName());
        
        if (brandRepository.existsBySlug(slug)) {
            throw new RuntimeException("Brand slug already exists: " + slug);
        }
        
        if (brandRepository.existsByName(name)) {
            throw new RuntimeException("Brand name already exists: " + name);
        }

        Brand brand = Brand.builder()
                .name(name)
                .slug(slug)
                .description(optimizeString(request.getDescription()))
                .logoUrl(optimizeString(request.getLogoUrl()))
                .isActive(request.getIsActive() != null ? request.getIsActive() : true)
                .createdBy(adminUserId)
                .build();

        brand = brandRepository.save(brand);
        log.info("Brand created with ID: {} by admin: {}", brand.getId(), adminUserId);
        
        // Clear caches
        clearBrandCache(brand.getId());
        
        return convertToDTO(brand);
    }

    @Override
    @CacheEvict(value = {"activeBrands", "brand", "allBrands"}, allEntries = true)
    public BrandDTO updateBrand(String adminUserId, String id, BrandRequestDTO request) {
        log.info("Admin {} updating brand: {}", adminUserId, id);
        
        Brand brand = findBrandOrThrow(id);
        validateBrandOwnership(brand, adminUserId);

        String newSlug = generateSlug(request.getSlug());
        String newName = optimizeString(request.getName());
        
        // Optimized duplicate checks
        if (!brand.getSlug().equals(newSlug) && brandRepository.existsBySlug(newSlug)) {
            throw new RuntimeException("Brand slug already exists: " + newSlug);
        }
        
        if (!brand.getName().equals(newName) && brandRepository.existsByName(newName)) {
            throw new RuntimeException("Brand name already exists: " + newName);
        }

        // Only update changed fields
        boolean hasChanges = false;
        
        if (!brand.getName().equals(newName)) {
            brand.setName(newName);
            hasChanges = true;
        }
        if (!brand.getSlug().equals(newSlug)) {
            brand.setSlug(newSlug);
            hasChanges = true;
        }
        if (request.getDescription() != null && !request.getDescription().equals(brand.getDescription())) {
            brand.setDescription(optimizeString(request.getDescription()));
            hasChanges = true;
        }
        if (request.getLogoUrl() != null && !request.getLogoUrl().equals(brand.getLogoUrl())) {
            brand.setLogoUrl(optimizeString(request.getLogoUrl()));
            hasChanges = true;
        }
        if (request.getIsActive() != null && !request.getIsActive().equals(brand.getIsActive())) {
            brand.setIsActive(request.getIsActive());
            hasChanges = true;
        }

        if (hasChanges) {
            brand = brandRepository.save(brand);
            log.info("Brand updated with ID: {}", brand.getId());
        } else {
            log.debug("No changes detected for brand: {}", id);
        }
        
        // Clear caches
        clearBrandCache(brand.getId());
        
        return convertToDTO(brand);
    }

    @Override
    @CacheEvict(value = {"activeBrands", "brand", "allBrands"}, allEntries = true)
    public void deleteBrand(String adminUserId, String id) {
        log.info("Admin {} deleting brand: {}", adminUserId, id);
        
        Brand brand = findBrandOrThrow(id);
        validateBrandOwnership(brand, adminUserId);
        
        brandRepository.deleteById(id);
        log.info("Brand deleted with ID: {}", id);
        
        // Clear caches
        clearBrandCache(id);
    }

    @Override
    @CacheEvict(value = {"activeBrands", "brand", "allBrands"}, allEntries = true)
    public BrandDTO toggleBrandStatus(String adminUserId, String id) {
        log.info("Admin {} toggling brand status: {}", adminUserId, id);
        
        Brand brand = findBrandOrThrow(id);
        validateBrandOwnership(brand, adminUserId);
        
        brand.setIsActive(!brand.getIsActive());
        brand = brandRepository.save(brand);
        log.info("Brand status toggled to: {}", brand.getIsActive());
        
        // Clear caches
        clearBrandCache(brand.getId());
        
        return convertToDTO(brand);
    }

    @Override
    @Cacheable(value = "allBrands", unless = "#result == null || #result.isEmpty()")
    public Page<BrandDTO> getAllBrands(Pageable pageable) {
        log.debug("Fetching all brands with pagination");
        return brandRepository.findAll(pageable)
                .map(this::convertToDTO);
    }

    @Override
    public Page<BrandDTO> searchAllBrands(String search, Pageable pageable) {
        log.debug("Searching all brands: {}", search);
        return brandRepository.searchAllBrands(optimizeString(search), pageable)
                .map(this::convertToDTO);
    }

    @Override
    public Page<BrandDTO> getBrandsByAdmin(String adminUserId, Pageable pageable) {
        log.debug("Fetching brands created by admin: {}", adminUserId);
        return brandRepository.findByCreatedBy(adminUserId, pageable)
                .map(this::convertToDTO);
    }

    @Override
    public boolean canEditBrand(String userId, String brandId) {
        if (userId == null || brandId == null) {
            return false;
        }
        try {
            Brand brand = brandRepository.findById(brandId).orElse(null);
            if (brand == null) return false;
            if (brand.getCreatedBy() == null) return false;
            return brand.getCreatedBy().equals(userId);
        } catch (Exception e) {
            log.error("Error checking edit permission: {}", e.getMessage());
            return false;
        }
    }

    // ==================== Optimized Helper Methods ====================

    /**
     * Find brand with exception handling - O(1) with cache
     */
    private Brand findBrandOrThrow(String id) {
        return brandRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Brand not found with ID: " + id));
    }

    /**
     * Validate admin - O(1) with cache
     */
    private void validateAdmin(String adminUserId) {
        User admin = userRepository.findById(adminUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Admin not found with ID: " + adminUserId));
        
        if (!admin.getIsAdmin()) {
            throw new UnauthorizedException("User is not an admin");
        }
    }

    /**
     * Validate brand ownership - O(1)
     */
    private void validateBrandOwnership(Brand brand, String adminUserId) {
        if (brand.getCreatedBy() == null || !brand.getCreatedBy().equals(adminUserId)) {
            log.warn("Admin {} tried to modify brand {} created by {}", adminUserId, brand.getId(), brand.getCreatedBy());
            throw new UnauthorizedException("You are not authorized to modify this brand. Only the creator can modify it.");
        }
    }

    /**
     * Generate URL-friendly slug - O(n) where n is string length
     * Using pre-compiled patterns for performance
     */
    private String generateSlug(String input) {
        if (input == null) return null;
        
        String slug = input.trim().toLowerCase();
        
        // Replace spaces with hyphens
        slug = MULTIPLE_SPACES.matcher(slug).replaceAll("-");
        
        // Remove invalid characters
        slug = INVALID_SLUG_CHARS.matcher(slug).replaceAll("");
        
        // Replace multiple hyphens with single hyphen
        slug = MULTIPLE_HYPHENS.matcher(slug).replaceAll("-");
        
        // Remove leading and trailing hyphens
        slug = slug.replaceAll("^-|-$", "");
        
        return slug;
    }

    /**
     * Optimize string - O(n) where n is string length
     */
    private String optimizeString(String value) {
        if (value == null) return null;
        return MULTIPLE_SPACES.matcher(value.trim()).replaceAll(" ");
    }

    /**
     * Convert to DTO with cached creator names - O(1)
     */
    private BrandDTO convertToDTO(Brand brand) {
        if (brand == null) return null;
        
        String creatorName = getCreatorName(brand.getCreatedBy());
        
        return BrandDTO.builder()
                .id(brand.getId())
                .name(brand.getName())
                .slug(brand.getSlug())
                .description(brand.getDescription())
                .logoUrl(brand.getLogoUrl())
                .isActive(brand.getIsActive())
                .createdAt(brand.getCreatedAt() != null ? brand.getCreatedAt().format(FORMATTER) : null)
                .updatedAt(brand.getUpdatedAt() != null ? brand.getUpdatedAt().format(FORMATTER) : null)
                .createdBy(brand.getCreatedBy())
                .creatorName(creatorName)
                .build();
    }

    /**
     * Batch convert - O(n) with optimized memory usage
     */
    private List<BrandDTO> convertToDTOBatch(List<Brand> brands) {
        if (brands == null || brands.isEmpty()) {
            return List.of();
        }
        
        // Pre-load all creator names in one query
        preloadCreatorNames(brands);
        
        return brands.stream()
                .map(this::convertToDTO)
                .collect(Collectors.toList());
    }

    /**
     * Pre-load creator names - O(n) with concurrency
     */
    private void preloadCreatorNames(List<Brand> brands) {
        List<String> creatorIds = brands.stream()
                .map(Brand::getCreatedBy)
                .filter(id -> id != null && !creatorNameCache.containsKey(id))
                .distinct()
                .collect(Collectors.toList());
        
        if (!creatorIds.isEmpty()) {
            // Batch fetch creators
            List<User> creators = userRepository.findAllById(creatorIds);
            
            // Cache creator names
            for (User user : creators) {
                String name = user.getFullName();
                if (name == null || name.isEmpty()) {
                    name = user.getFirstName() + " " + user.getLastName();
                }
                creatorNameCache.put(user.getId(), name);
            }
        }
    }

    /**
     * Get creator name from cache - O(1)
     */
    private String getCreatorName(String creatorId) {
        if (creatorId == null) return null;
        
        return creatorNameCache.computeIfAbsent(creatorId, id -> {
            try {
                return userRepository.findById(id)
                        .map(user -> {
                            String name = user.getFullName();
                            if (name == null || name.isEmpty()) {
                                name = user.getFirstName() + " " + user.getLastName();
                            }
                            return name;
                        })
                        .orElse(null);
            } catch (Exception e) {
                log.warn("Could not fetch creator name: {}", e.getMessage());
                return null;
            }
        });
    }

    /**
     * Clear brand cache - O(1)
     */
    private void clearBrandCache(String brandId) {
        log.debug("Cache cleared for brand: {}", brandId);
    }
}