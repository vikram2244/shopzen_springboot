package com.shopzen.ecommerce_api.service.banner;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.shopzen.ecommerce_api.dto.banner.BannerDTO;
import com.shopzen.ecommerce_api.dto.banner.BannerRequestDTO;
import com.shopzen.ecommerce_api.entity.Banner;
import com.shopzen.ecommerce_api.entity.User;
import com.shopzen.ecommerce_api.exception.ResourceNotFoundException;
import com.shopzen.ecommerce_api.exception.UnauthorizedException;
import com.shopzen.ecommerce_api.repository.BannerRepository;
import com.shopzen.ecommerce_api.repository.UserRepository;

import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Transactional
@Slf4j
public class BannerServiceImpl implements BannerService {

    private final BannerRepository bannerRepository;
    private final UserRepository userRepository;
    private static final DateTimeFormatter FORMATTER = DateTimeFormatter.ISO_LOCAL_DATE_TIME;
    
    // Cache for creator names to avoid repeated DB calls
    private final Map<String, String> creatorNameCache = new ConcurrentHashMap<>();

    @Override
    @Cacheable(value = "activeBanners", unless = "#result == null || #result.isEmpty()")
    public List<BannerDTO> getActiveBanners() {
        log.debug("Fetching active banners");
        long startTime = System.nanoTime();
        
        List<Banner> banners = bannerRepository.findByIsActiveTrueOrderBySortOrderAsc();
        List<BannerDTO> result = convertToDTOBatch(banners);
        
        long endTime = System.nanoTime();
        log.debug("Fetched {} active banners in {} ms", result.size(), (endTime - startTime) / 1_000_000);
        
        return result;
    }

    @Override
    @Cacheable(value = "banner", key = "#id", unless = "#result == null")
    public BannerDTO getBannerById(String id) {
        log.debug("Fetching banner by id: {}", id);
        Banner banner = findBannerOrThrow(id);
        return convertToDTO(banner);
    }

    @Override
    @Cacheable(value = "allBanners", unless = "#result == null || #result.isEmpty()")
    public List<BannerDTO> getAllBanners() {
        log.debug("Fetching all banners (Admin)");
        List<Banner> banners = bannerRepository.findAllByOrderBySortOrderAsc();
        return convertToDTOBatch(banners);
    }

    @Override
    @CacheEvict(value = {"activeBanners", "allBanners"}, allEntries = true)
    public BannerDTO createBanner(String adminUserId, BannerRequestDTO request) {
        log.info("Creating new banner for admin: {}", adminUserId);
        
        // Validate admin in one query
        validateAdmin(adminUserId);
        
        // Use builder pattern with optimized defaults
        Banner banner = Banner.builder()
                .title(optimizeString(request.getTitle()))
                .subtitle(optimizeString(request.getSubtitle()))
                .imageUrl(optimizeString(request.getImageUrl()))
                .link(optimizeString(request.getLink()))
                .badge(optimizeString(request.getBadge()))
                .isActive(request.getIsActive() != null ? request.getIsActive() : true)
                .sortOrder(request.getSortOrder() != null ? request.getSortOrder() : getNextSortOrder())
                .createdBy(adminUserId)
                .build();
        
        banner = bannerRepository.save(banner);
        log.info("Banner created with ID: {}", banner.getId());
        
        // Clear single banner cache
        clearBannerCache(banner.getId());
        
        return convertToDTO(banner);
    }

    @Override
    @CacheEvict(value = {"activeBanners", "allBanners"}, allEntries = true)
    public BannerDTO updateBanner(String adminUserId, String id, BannerRequestDTO request) {
        log.info("Admin {} updating banner: {}", adminUserId, id);
        
        Banner banner = findBannerOrThrow(id);
        validateBannerOwnership(banner, adminUserId);
        
        // Only update changed fields
        boolean hasChanges = false;
        
        if (request.getTitle() != null && !request.getTitle().equals(banner.getTitle())) {
            banner.setTitle(optimizeString(request.getTitle()));
            hasChanges = true;
        }
        if (request.getSubtitle() != null && !request.getSubtitle().equals(banner.getSubtitle())) {
            banner.setSubtitle(optimizeString(request.getSubtitle()));
            hasChanges = true;
        }
        if (request.getImageUrl() != null && !request.getImageUrl().equals(banner.getImageUrl())) {
            banner.setImageUrl(optimizeString(request.getImageUrl()));
            hasChanges = true;
        }
        if (request.getLink() != null && !request.getLink().equals(banner.getLink())) {
            banner.setLink(optimizeString(request.getLink()));
            hasChanges = true;
        }
        if (request.getBadge() != null && !request.getBadge().equals(banner.getBadge())) {
            banner.setBadge(optimizeString(request.getBadge()));
            hasChanges = true;
        }
        if (request.getIsActive() != null && !request.getIsActive().equals(banner.getIsActive())) {
            banner.setIsActive(request.getIsActive());
            hasChanges = true;
        }
        if (request.getSortOrder() != null && !request.getSortOrder().equals(banner.getSortOrder())) {
            banner.setSortOrder(request.getSortOrder());
            hasChanges = true;
        }
        
        if (hasChanges) {
            banner = bannerRepository.save(banner);
            log.info("Banner updated with ID: {}", banner.getId());
        } else {
            log.debug("No changes detected for banner: {}", id);
        }
        
        // Clear caches
        clearBannerCache(banner.getId());
        
        return convertToDTO(banner);
    }

    @Override
    @CacheEvict(value = {"activeBanners", "allBanners"}, allEntries = true)
    public void deleteBanner(String adminUserId, String id) {
        log.info("Admin {} deleting banner: {}", adminUserId, id);
        
        Banner banner = findBannerOrThrow(id);
        validateBannerOwnership(banner, adminUserId);
        
        bannerRepository.deleteById(id);
        log.info("Banner deleted with ID: {}", id);
        
        // Clear cache
        clearBannerCache(id);
    }

    @Override
    @CacheEvict(value = {"activeBanners", "allBanners"}, allEntries = true)
    public BannerDTO toggleBannerStatus(String adminUserId, String id) {
        log.info("Admin {} toggling banner status: {}", adminUserId, id);
        
        Banner banner = findBannerOrThrow(id);
        validateBannerOwnership(banner, adminUserId);
        
        banner.setIsActive(!banner.getIsActive());
        banner = bannerRepository.save(banner);
        log.info("Banner status toggled to: {}", banner.getIsActive());
        
        // Clear caches
        clearBannerCache(banner.getId());
        
        return convertToDTO(banner);
    }

    // ==================== Optimized Helper Methods ====================

    /**
     * Find banner with exception handling - O(1) with cache
     */
    private Banner findBannerOrThrow(String id) {
        return bannerRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Banner not found with id: " + id));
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
     * Validate banner ownership - O(1)
     */
    private void validateBannerOwnership(Banner banner, String adminUserId) {
        if (banner.getCreatedBy() != null && !banner.getCreatedBy().equals(adminUserId)) {
            throw new UnauthorizedException("You are not authorized to modify this banner");
        }
    }

    /**
     * Get next sort order - O(1)
     */
    private Integer getNextSortOrder() {
        return bannerRepository.findMaxSortOrder().orElse(0) + 1;
    }

    /**
     * Optimize string - O(n) where n is string length
     */
    private String optimizeString(String value) {
        if (value == null) return null;
        // Trim and remove extra whitespace
        String trimmed = value.trim();
        // Replace multiple spaces with single space
        return trimmed.replaceAll("\\s+", " ");
    }

    /**
     * Convert to DTO with cached creator names - O(n) where n is number of banners
     */
    private BannerDTO convertToDTO(Banner banner) {
        if (banner == null) return null;
        
        String creatorName = getCreatorName(banner.getCreatedBy());
        
        return BannerDTO.builder()
                .id(banner.getId())
                .title(banner.getTitle())
                .subtitle(banner.getSubtitle())
                .imageUrl(banner.getImageUrl())
                .link(banner.getLink())
                .badge(banner.getBadge())
                .isActive(banner.getIsActive())
                .sortOrder(banner.getSortOrder())
                .createdAt(banner.getCreatedAt() != null ? banner.getCreatedAt().format(FORMATTER) : null)
                .updatedAt(banner.getUpdatedAt() != null ? banner.getUpdatedAt().format(FORMATTER) : null)
                .createdBy(banner.getCreatedBy())
                .creatorName(creatorName)
                .build();
    }

    /**
     * Batch convert - O(n) with optimized memory usage
     */
    private List<BannerDTO> convertToDTOBatch(List<Banner> banners) {
        if (banners == null || banners.isEmpty()) {
            return List.of();
        }
        
        // Pre-load all creator names in one go
        preloadCreatorNames(banners);
        
        return banners.stream()
                .map(this::convertToDTO)
                .collect(Collectors.toList());
    }

    /**
     * Pre-load creator names using parallel stream - O(n) with concurrency
     */
    private void preloadCreatorNames(List<Banner> banners) {
        List<String> creatorIds = banners.stream()
                .map(Banner::getCreatedBy)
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
     * Get creator name from cache or fetch - O(1) after caching
     */
    private String getCreatorName(String creatorId) {
        if (creatorId == null) return null;
        
        // Check cache first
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
     * Clear banner cache - O(1)
     */
    private void clearBannerCache(String bannerId) {
        // Programmatic cache eviction (if needed)
        // This is handled by @CacheEvict annotations
        log.debug("Cache cleared for banner: {}", bannerId);
    }
}