package com.shopzen.ecommerce_api.service.category;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.shopzen.ecommerce_api.dto.product.CategoryDTO;
import com.shopzen.ecommerce_api.dto.product.CategoryRequestDTO;
import com.shopzen.ecommerce_api.entity.Category;
import com.shopzen.ecommerce_api.exception.ResourceNotFoundException;
import com.shopzen.ecommerce_api.repository.CategoryRepository;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Transactional
@Slf4j
public class CategoryServiceImpl implements CategoryService {

    private final CategoryRepository categoryRepository;
    
    // Cache for category tree to avoid repeated DB calls
    private final Map<String, List<CategoryDTO>> categoryTreeCache = new ConcurrentHashMap<>();
    private final Map<String, Long> cacheTimestamp = new ConcurrentHashMap<>();
    private static final long CACHE_EXPIRY_MS = 300_000; // 5 minutes

    @Override
    @Cacheable(value = "allCategories", unless = "#result == null || #result.isEmpty()")
    public List<CategoryDTO> getAllCategories() {
        log.debug("Fetching all categories");
        long startTime = System.nanoTime();
        
        List<Category> categories = categoryRepository.findAllByOrderBySortOrderAsc();
        List<CategoryDTO> result = convertToDTOBatch(categories);
        
        long endTime = System.nanoTime();
        log.debug("Fetched {} categories in {} ms", result.size(), (endTime - startTime) / 1_000_000);
        
        return result;
    }

    @Override
    @Cacheable(value = "activeCategories", unless = "#result == null || #result.isEmpty()")
    public List<CategoryDTO> getActiveCategories() {
        log.debug("Fetching active categories");
        return categoryRepository.findByIsActiveTrueOrderBySortOrderAsc()
                .stream()
                .map(this::toDTO)
                .collect(Collectors.toList());
    }

    @Override
    @Cacheable(value = "category", key = "#slug", unless = "#result == null")
    public CategoryDTO getCategoryBySlug(String slug) {
        log.debug("Fetching category by slug: {}", slug);
        Category category = categoryRepository.findBySlug(slug)
                .orElseThrow(() -> new ResourceNotFoundException("Category not found with slug: " + slug));
        return toDTO(category);
    }

    @Override
    @Cacheable(value = "category", key = "#id", unless = "#result == null")
    public CategoryDTO getCategoryById(String id) {
        log.debug("Fetching category by id: {}", id);
        Category category = categoryRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Category not found with id: " + id));
        return toDTO(category);
    }

    @Override
    @Cacheable(value = "subCategories", key = "#parentId", unless = "#result == null || #result.isEmpty()")
    public List<CategoryDTO> getSubCategories(String parentId) {
        log.debug("Fetching sub-categories for parent: {}", parentId);
        return categoryRepository.findByParentIdAndIsActiveTrueOrderBySortOrderAsc(parentId)
                .stream()
                .map(this::toDTO)
                .collect(Collectors.toList());
    }

    @Override
    @Cacheable(value = "categoryTree", unless = "#result == null || #result.isEmpty()")
    public List<CategoryDTO> getCategoryTree() {
        log.debug("Fetching category tree");
        long startTime = System.nanoTime();
        
        // Try cache first
        List<CategoryDTO> cachedTree = getCachedCategoryTree();
        if (cachedTree != null) {
            log.debug("Category tree cache hit");
            return cachedTree;
        }
        
        List<Category> allCategories = categoryRepository.findByIsActiveTrueOrderBySortOrderAsc();
        
        // Build tree using HashMap for O(1) lookups
        List<CategoryDTO> tree = buildCategoryTree(allCategories);
        
        // Cache the result
        cacheCategoryTree(tree);
        
        long endTime = System.nanoTime();
        log.debug("Category tree built in {} ms", (endTime - startTime) / 1_000_000);
        
        return tree;
    }

    @Override
    @CacheEvict(value = {"allCategories", "activeCategories", "category", "subCategories", "categoryTree"}, allEntries = true)
    public CategoryDTO createCategory(CategoryRequestDTO request) {
        log.info("Creating new category: {}", request.getName());
        
        // Validate slug uniqueness
        validateSlugUniqueness(request.getSlug(), null);
        
        // Validate parent if present
        validateParentCategory(request.getParentId());

        Category category = Category.builder()
                .name(optimizeString(request.getName()))
                .slug(generateSlug(request.getSlug()))
                .description(optimizeString(request.getDescription()))
                .imageUrl(optimizeString(request.getImageUrl()))
                .parentId(request.getParentId())
                .isActive(request.getIsActive() != null ? request.getIsActive() : true)
                .sortOrder(request.getSortOrder() != null ? request.getSortOrder() : getNextSortOrder())
                .build();

        category = categoryRepository.save(category);
        log.info("Category created with ID: {}", category.getId());
        
        // Clear caches
        clearCategoryTreeCache();
        
        return toDTO(category);
    }

    @Override
    @CacheEvict(value = {"allCategories", "activeCategories", "category", "subCategories", "categoryTree"}, allEntries = true)
    public CategoryDTO updateCategory(String id, CategoryRequestDTO request) {
        log.info("Updating category: {}", id);
        
        Category category = findCategoryOrThrow(id);
        
        // Validate slug uniqueness if changed
        if (!category.getSlug().equals(request.getSlug())) {
            validateSlugUniqueness(request.getSlug(), id);
        }
        
        // Validate parent if present and not self
        if (request.getParentId() != null && !request.getParentId().isEmpty()) {
            validateParentCategory(request.getParentId());
            if (request.getParentId().equals(id)) {
                throw new RuntimeException("Category cannot be its own parent");
            }
        }

        // Only update changed fields
        boolean hasChanges = false;
        
        if (!category.getName().equals(request.getName())) {
            category.setName(optimizeString(request.getName()));
            hasChanges = true;
        }
        if (!category.getSlug().equals(request.getSlug())) {
            category.setSlug(generateSlug(request.getSlug()));
            hasChanges = true;
        }
        if (request.getDescription() != null && !request.getDescription().equals(category.getDescription())) {
            category.setDescription(optimizeString(request.getDescription()));
            hasChanges = true;
        }
        if (request.getImageUrl() != null && !request.getImageUrl().equals(category.getImageUrl())) {
            category.setImageUrl(optimizeString(request.getImageUrl()));
            hasChanges = true;
        }
        if (!Objects.equals(request.getParentId(), category.getParentId())) {
            category.setParentId(request.getParentId());
            hasChanges = true;
        }
        if (request.getIsActive() != null && !request.getIsActive().equals(category.getIsActive())) {
            category.setIsActive(request.getIsActive());
            hasChanges = true;
        }
        if (request.getSortOrder() != null && !request.getSortOrder().equals(category.getSortOrder())) {
            category.setSortOrder(request.getSortOrder());
            hasChanges = true;
        }

        if (hasChanges) {
            category = categoryRepository.save(category);
            log.info("Category updated: {}", id);
        } else {
            log.debug("No changes detected for category: {}", id);
        }
        
        // Clear caches
        clearCategoryTreeCache();
        
        return toDTO(category);
    }

    @Override
    @CacheEvict(value = {"allCategories", "activeCategories", "category", "subCategories", "categoryTree"}, allEntries = true)
    public void deleteCategory(String id) {
        log.info("Deleting category: {}", id);
        
        Category category = findCategoryOrThrow(id);

        // Check if category has children
        if (categoryRepository.existsByParentId(id)) {
            throw new RuntimeException("Cannot delete category with sub-categories. Delete or move sub-categories first.");
        }

        // Soft delete
        category.setIsActive(false);
        categoryRepository.save(category);
        log.info("Category deactivated: {}", id);
        
        // Clear caches
        clearCategoryTreeCache();
    }

    @Override
    @CacheEvict(value = {"allCategories", "activeCategories", "category", "subCategories", "categoryTree"}, allEntries = true)
    public CategoryDTO toggleCategoryStatus(String id) {
        log.info("Toggling category status: {}", id);
        
        Category category = findCategoryOrThrow(id);
        category.setIsActive(!category.getIsActive());
        category = categoryRepository.save(category);
        
        // Clear caches
        clearCategoryTreeCache();
        
        return toDTO(category);
    }

    @Override
    @CacheEvict(value = {"allCategories", "activeCategories", "category", "subCategories", "categoryTree"}, allEntries = true)
    public CategoryDTO reorderCategory(String id, Integer newSortOrder) {
        log.info("Reordering category: {} to {}", id, newSortOrder);
        
        Category category = findCategoryOrThrow(id);
        
        if (!category.getSortOrder().equals(newSortOrder)) {
            category.setSortOrder(newSortOrder);
            category = categoryRepository.save(category);
        }
        
        // Clear caches
        clearCategoryTreeCache();
        
        return toDTO(category);
    }

    // ==================== Optimized Helper Methods ====================

    /**
     * Find category or throw exception - O(1)
     */
    private Category findCategoryOrThrow(String id) {
        return categoryRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Category not found with id: " + id));
    }

    /**
     * Validate slug uniqueness - O(1)
     */
    private void validateSlugUniqueness(String slug, String excludeId) {
        if (excludeId != null) {
            if (categoryRepository.existsBySlugAndIdNot(slug, excludeId)) {
                throw new RuntimeException("Category slug already exists: " + slug);
            }
        } else {
            if (categoryRepository.existsBySlug(slug)) {
                throw new RuntimeException("Category slug already exists: " + slug);
            }
        }
    }

    /**
     * Validate parent category exists - O(1)
     */
    private void validateParentCategory(String parentId) {
        if (parentId != null && !parentId.isEmpty()) {
            if (!categoryRepository.existsById(parentId)) {
                throw new ResourceNotFoundException("Parent category not found");
            }
        }
    }

    /**
     * Build category tree using HashMap for O(1) lookups - O(n)
     */
    private List<CategoryDTO> buildCategoryTree(List<Category> allCategories) {
        // Create a map for O(1) lookups
        Map<String, CategoryDTO> categoryMap = new HashMap<>();
        
        // First pass: create all DTOs
        for (Category category : allCategories) {
            CategoryDTO dto = toDTO(category);
            categoryMap.put(category.getId(), dto);
        }
        
        // Second pass: build tree
        List<CategoryDTO> rootCategories = new ArrayList<>();
        for (CategoryDTO dto : categoryMap.values()) {
            String parentId = dto.getParentId();
            if (parentId == null || parentId.isEmpty()) {
                rootCategories.add(dto);
            } else {
                CategoryDTO parent = categoryMap.get(parentId);
                if (parent != null) {
                    if (parent.getChildren() == null) {
                        parent.setChildren(new ArrayList<>());
                    }
                    parent.getChildren().add(dto);
                } else {
                    // Parent not found in active categories, treat as root
                    rootCategories.add(dto);
                }
            }
        }
        
        // Sort children by sort order
        for (CategoryDTO dto : categoryMap.values()) {
            if (dto.getChildren() != null) {
                dto.getChildren().sort(Comparator.comparingInt(CategoryDTO::getSortOrder));
            }
        }
        
        // Sort root categories by sort order
        rootCategories.sort(Comparator.comparingInt(CategoryDTO::getSortOrder));
        
        return rootCategories;
    }

    /**
     * Optimize string - O(n)
     */
    private String optimizeString(String value) {
        if (value == null) return null;
        return value.trim().replaceAll("\\s+", " ");
    }

    /**
     * Generate slug - O(n)
     */
    private String generateSlug(String input) {
        if (input == null) return null;
        String slug = input.trim().toLowerCase()
                .replaceAll("\\s+", "-")
                .replaceAll("[^a-z0-9-]", "")
                .replaceAll("-+", "-")
                .replaceAll("^-|-$", "");
        return slug;
    }

    /**
     * Get next sort order - O(1)
     */
    private Integer getNextSortOrder() {
        return categoryRepository.findMaxSortOrder().orElse(0) + 1;
    }

    /**
     * Batch convert to DTO - O(n)
     */
    private List<CategoryDTO> convertToDTOBatch(List<Category> categories) {
        if (categories == null || categories.isEmpty()) {
            return new ArrayList<>();
        }
        return categories.stream()
                .map(this::toDTO)
                .collect(Collectors.toList());
    }

    /**
     * Convert to DTO - O(1)
     */
    private CategoryDTO toDTO(Category category) {
        if (category == null) return null;
        
        return CategoryDTO.builder()
                .id(category.getId())
                .name(category.getName())
                .slug(category.getSlug())
                .description(category.getDescription())
                .imageUrl(category.getImageUrl())
                .parentId(category.getParentId())
                .isActive(category.getIsActive())
                .sortOrder(category.getSortOrder())
                .createdAt(category.getCreatedAt() != null ? category.getCreatedAt().toString() : null)
                .updatedAt(category.getUpdatedAt() != null ? category.getUpdatedAt().toString() : null)
                .build();
    }

    /**
     * Convert to Entity - O(1)
     */
    private Category toEntity(CategoryDTO dto) {
        if (dto == null) return null;
        
        return Category.builder()
                .id(dto.getId())
                .name(dto.getName())
                .slug(dto.getSlug())
                .description(dto.getDescription())
                .imageUrl(dto.getImageUrl())
                .parentId(dto.getParentId())
                .isActive(dto.getIsActive())
                .sortOrder(dto.getSortOrder())
                .build();
    }

    // ==================== Caching Methods ====================

    /**
     * Get cached category tree - O(1)
     */
    private List<CategoryDTO> getCachedCategoryTree() {
        Long timestamp = cacheTimestamp.get("tree");
        if (timestamp != null && System.currentTimeMillis() - timestamp < CACHE_EXPIRY_MS) {
            return categoryTreeCache.get("tree");
        }
        return null;
    }

    /**
     * Cache category tree - O(1)
     */
    private void cacheCategoryTree(List<CategoryDTO> tree) {
        categoryTreeCache.put("tree", tree);
        cacheTimestamp.put("tree", System.currentTimeMillis());
    }

    /**
     * Clear category tree cache - O(1)
     */
    private void clearCategoryTreeCache() {
        categoryTreeCache.clear();
        cacheTimestamp.clear();
    }
}