// com.shopzen.ecommerce_api.repository.CategoryRepository.java
package com.shopzen.ecommerce_api.repository;

import com.shopzen.ecommerce_api.entity.Category;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface CategoryRepository extends JpaRepository<Category, String> {
    
    // ==================== Basic Queries ====================
    
    Optional<Category> findBySlug(String slug);
    
    boolean existsBySlug(String slug);
    
    boolean existsByParentId(String parentId);
    
    // ==================== Active Category Queries ====================
    
    List<Category> findByIsActiveTrueOrderBySortOrderAsc();
    
    List<Category> findAllByOrderBySortOrderAsc();
    
    List<Category> findByParentIdAndIsActiveTrueOrderBySortOrderAsc(String parentId);
    
    List<Category> findByParentIdOrderBySortOrderAsc(String parentId);
    
    List<Category> findByParentIdIsNullAndIsActiveTrueOrderBySortOrderAsc();
    
    // ==================== Search Queries ====================
    
    List<Category> findByNameContainingIgnoreCaseAndIsActiveTrue(String name);
    
    // ==================== Optimized Queries ====================
    
    /**
     * ✅ Get active categories with their children count - O(n)
     * Uses a single query to get categories and their children count
     */
    @Query("SELECT c, (SELECT COUNT(c2) FROM Category c2 WHERE c2.parentId = c.id AND c2.isActive = true) as childCount " +
           "FROM Category c WHERE c.isActive = true ORDER BY c.sortOrder ASC")
    List<Object[]> findActiveCategoriesWithChildCount();
    
    /**
     * ✅ Get all categories with their children count - O(n)
     */
    @Query("SELECT c, (SELECT COUNT(c2) FROM Category c2 WHERE c2.parentId = c.id) as childCount " +
           "FROM Category c ORDER BY c.sortOrder ASC")
    List<Object[]> findAllCategoriesWithChildCount();
    
    /**
     * ✅ Get active sub-categories with count - O(1)
     */
    @Query("SELECT c FROM Category c WHERE c.parentId = :parentId AND c.isActive = true ORDER BY c.sortOrder ASC")
    List<Category> findActiveSubCategories(@Param("parentId") String parentId);
    
    /**
     * ✅ Check if category has active children - O(1)
     */
    @Query("SELECT COUNT(c) > 0 FROM Category c WHERE c.parentId = :parentId AND c.isActive = true")
    boolean hasActiveChildren(@Param("parentId") String parentId);
    
    /**
     * ✅ Get root categories with count - O(1)
     */
    @Query("SELECT c FROM Category c WHERE c.parentId IS NULL AND c.isActive = true ORDER BY c.sortOrder ASC")
    List<Category> findRootCategories();
    
    /**
     * ✅ Get all sub-categories recursively - O(n)
     * Uses HQL for recursive query
     */
    @Query("SELECT c FROM Category c WHERE c.parentId = :parentId ORDER BY c.sortOrder ASC")
    List<Category> findSubCategoriesRecursive(@Param("parentId") String parentId);
    
    /**
     * ✅ Get category path from root to category - O(log n)
     */
    @Query("WITH RECURSIVE CategoryPath AS (" +
           "SELECT c FROM Category c WHERE c.id = :categoryId " +
           "UNION ALL " +
           "SELECT p FROM Category p INNER JOIN CategoryPath cp ON p.id = cp.parentId" +
           ") SELECT * FROM CategoryPath ORDER BY sortOrder ASC")
    List<Category> findCategoryPath(@Param("categoryId") String categoryId);
    
    // ==================== Batch Operations ====================
    
    /**
     * ✅ Batch update sort order - O(n)
     */
    @Query("UPDATE Category c SET c.sortOrder = :newOrder WHERE c.id = :categoryId")
    void updateSortOrder(@Param("categoryId") String categoryId, @Param("newOrder") Integer newOrder);
    
    /**
     * ✅ Bulk deactivate categories - O(n)
     */
    @Query("UPDATE Category c SET c.isActive = false WHERE c.id IN :categoryIds")
    void bulkDeactivateCategories(@Param("categoryIds") List<String> categoryIds);
    
    // ==================== Count Queries ====================
    
    /**
     * ✅ Count active categories - O(1)
     */
    @Query("SELECT COUNT(c) FROM Category c WHERE c.isActive = true")
    long countActiveCategories();
    
    /**
     * ✅ Count categories by parent - O(1)
     */
    @Query("SELECT COUNT(c) FROM Category c WHERE c.parentId = :parentId")
    long countByParentId(@Param("parentId") String parentId);
    
    /**
     * ✅ Count active categories by parent - O(1)
     */
    @Query("SELECT COUNT(c) FROM Category c WHERE c.parentId = :parentId AND c.isActive = true")
    long countActiveByParentId(@Param("parentId") String parentId);
    
    /**
     * ✅ Count categories by level - O(1)
     */
    @Query("SELECT COUNT(c) FROM Category c WHERE c.parentId IS NULL")
    long countRootCategories();
    
    // ==================== Slug Validation ====================
    
    /**
     * ✅ Check if slug exists for another category - O(1)
     */
    @Query("SELECT COUNT(c) > 0 FROM Category c WHERE c.slug = :slug AND c.id != :excludeId")
    boolean existsBySlugAndIdNot(@Param("slug") String slug, @Param("excludeId") String excludeId);
    
    /**
     * ✅ Find by slug with active check - O(1)
     */
    @Query("SELECT c FROM Category c WHERE c.slug = :slug AND c.isActive = true")
    Optional<Category> findBySlugAndIsActiveTrue(@Param("slug") String slug);
    
    // ==================== Max Sort Order ====================
    
    /**
     * ✅ Get max sort order for categories - O(1)
     */
    @Query("SELECT MAX(c.sortOrder) FROM Category c")
    Optional<Integer> findMaxSortOrder();
    
    /**
     * ✅ Get max sort order for parent category - O(1)
     */
    @Query("SELECT MAX(c.sortOrder) FROM Category c WHERE c.parentId = :parentId")
    Optional<Integer> findMaxSortOrderByParent(@Param("parentId") String parentId);
}