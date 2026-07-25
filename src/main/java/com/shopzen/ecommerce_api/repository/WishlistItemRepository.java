package com.shopzen.ecommerce_api.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import com.shopzen.ecommerce_api.entity.WishlistItem;

import java.util.List;
import java.util.Optional;

@Repository
public interface WishlistItemRepository extends JpaRepository<WishlistItem, String> {
    
    /**
     * Find all wishlist items for a user, ordered by creation date (newest first)
     */
    List<WishlistItem> findByUserIdOrderByCreatedAtDesc(String userId);
    
    /**
     * 🔥 FIXED: Returns List instead of Optional to handle duplicates
     * This is safer as there might be duplicate entries
     */
    List<WishlistItem> findByUserIdAndProductId(String userId, String productId);
    
    /**
     * Find first match (useful when we expect only one, but handles duplicates)
     */
    Optional<WishlistItem> findFirstByUserIdAndProductId(String userId, String productId);
    
    /**
     * Check if a product exists in user's wishlist
     */
    boolean existsByUserIdAndProductId(String userId, String productId);
    
    /**
     * Delete all wishlist items for a user
     */
    @Modifying
    @Transactional
    @Query("DELETE FROM WishlistItem w WHERE w.userId = :userId")
    void deleteByUserId(@Param("userId") String userId);
    
    /**
     * 🔥 NEW: Delete all wishlist items for a user and product (handles duplicates)
     */
    @Modifying
    @Transactional
    @Query("DELETE FROM WishlistItem w WHERE w.userId = :userId AND w.productId = :productId")
    void deleteByUserIdAndProductId(@Param("userId") String userId, @Param("productId") String productId);
    
    /**
     * Count wishlist items for a user
     */
    long countByUserId(String userId);
    
    /**
     * Check if user has any wishlist items
     */
    boolean existsByUserId(String userId);
    
    /**
     * 🔥 NEW: Find all wishlist items for a user (without ordering)
     */
    List<WishlistItem> findByUserId(String userId);
    
    /**
     * 🔥 NEW: Find by product ID (useful for admin purposes)
     */
    List<WishlistItem> findByProductId(String productId);
}