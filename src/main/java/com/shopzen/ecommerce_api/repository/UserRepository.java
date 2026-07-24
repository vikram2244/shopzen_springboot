// src/main/java/com/shopzen/ecommerce_api/repository/UserRepository.java
package com.shopzen.ecommerce_api.repository;

import com.shopzen.ecommerce_api.entity.User;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Repository
public interface UserRepository extends JpaRepository<User, String> {
    
    // ==================== Basic Queries ====================
    
    Optional<User> findByEmail(String email);
    
    Optional<User> findByVerificationToken(String token);
    
    boolean existsByEmail(String email);
    
    Optional<User> findByEmailAndEmailVerifiedTrue(String email);
    
    // ==================== Active User Queries ====================
    
    /**
     * Get active user only (not pending) - O(1)
     */
    @Query("SELECT u FROM User u WHERE u.email = :email AND u.isPending = false AND u.isActive = true")
    Optional<User> findActiveUserByEmail(@Param("email") String email);
    
    /**
     * Get active user with minimal fields - O(1)
     */
    @Query("SELECT u.id, u.email, u.firstName, u.lastName, u.isAdmin, u.isActive, u.isPending FROM User u WHERE u.email = :email")
    Optional<Object[]> findUserSummaryByEmail(@Param("email") String email);
    
    /**
     * Check if user exists and is active - O(1)
     */
    @Query("SELECT COUNT(u) > 0 FROM User u WHERE u.email = :email AND u.isActive = true AND u.isPending = false")
    boolean existsActiveUserByEmail(@Param("email") String email);
    
    /**
     * Check if user is verified - O(1)
     */
    @Query("SELECT COUNT(u) > 0 FROM User u WHERE u.email = :email AND u.emailVerified = true")
    boolean isEmailVerified(@Param("email") String email);
    
    // ==================== Pending User Operations ====================
    
    /**
     * Delete pending users with expired tokens - O(n)
     */
    @Modifying
    @Transactional
    @Query("DELETE FROM User u WHERE u.isPending = true AND u.verificationTokenExpiry < :expiry")
    int deleteByIsPendingTrueAndVerificationTokenExpiryBefore(@Param("expiry") LocalDateTime expiry);
    
    /**
     * Activate user after verification - O(1)
     */
    @Modifying
    @Transactional
    @Query("UPDATE User u SET u.isPending = false, u.isActive = true, u.emailVerified = true WHERE u.id = :userId")
    void activateUser(@Param("userId") String userId);
    
    /**
     * Count pending users - O(1)
     */
    @Query("SELECT COUNT(u) FROM User u WHERE u.isPending = true")
    long countPendingUsers();
    
    /**
     * Find all pending users with expiry before date - O(n)
     */
    @Query("SELECT u FROM User u WHERE u.isPending = true AND u.verificationTokenExpiry < :expiry")
    List<User> findExpiredPendingUsers(@Param("expiry") LocalDateTime expiry);
    
    // ==================== Admin Related Queries ====================
    
    /**
     * Get all admins - O(n)
     */
    @Query("SELECT u FROM User u WHERE u.isAdmin = true AND u.isActive = true")
    List<User> findAllActiveAdmins();
    
    /**
     * Check if user is admin - O(1)
     */
    @Query("SELECT COUNT(u) > 0 FROM User u WHERE u.id = :userId AND u.isAdmin = true")
    boolean isAdmin(@Param("userId") String userId);
    
    /**
     * Make user admin - O(1)
     */
    @Modifying
    @Transactional
    @Query("UPDATE User u SET u.isAdmin = true WHERE u.id = :userId")
    void makeAdmin(@Param("userId") String userId);
    
    /**
     * Remove admin role - O(1)
     */
    @Modifying
    @Transactional
    @Query("UPDATE User u SET u.isAdmin = false WHERE u.id = :userId")
    void removeAdmin(@Param("userId") String userId);
    
    // ==================== Statistics Queries ====================
    
    /**
     * Count total active users - O(1)
     */
    @Query("SELECT COUNT(u) FROM User u WHERE u.isActive = true AND u.isPending = false")
    long countActiveUsers();
    
    /**
     * Count verified users - O(1)
     */
    @Query("SELECT COUNT(u) FROM User u WHERE u.emailVerified = true AND u.isActive = true")
    long countVerifiedUsers();
    
    /**
     * Count users by admin status - O(1)
     */
    @Query("SELECT COUNT(u) FROM User u WHERE u.isAdmin = true AND u.isActive = true")
    long countAdmins();
    
    // ==================== Search Queries ====================
    
    /**
     * Search users by email or name - O(n)
     */
    @Query("SELECT u FROM User u WHERE LOWER(u.email) LIKE LOWER(CONCAT('%', :search, '%')) " +
           "OR LOWER(u.firstName) LIKE LOWER(CONCAT('%', :search, '%')) " +
           "OR LOWER(u.lastName) LIKE LOWER(CONCAT('%', :search, '%'))")
    List<User> searchUsers(@Param("search") String search);
    
    /**
     * Search active users by email or name - O(n)
     */
    @Query("SELECT u FROM User u WHERE (LOWER(u.email) LIKE LOWER(CONCAT('%', :search, '%')) " +
           "OR LOWER(u.firstName) LIKE LOWER(CONCAT('%', :search, '%')) " +
           "OR LOWER(u.lastName) LIKE LOWER(CONCAT('%', :search, '%'))) " +
           "AND u.isActive = true AND u.isPending = false")
    List<User> searchActiveUsers(@Param("search") String search);
    
    // ==================== Batch Operations ====================
    
    /**
     * Batch find by emails - O(n)
     */
    @Query("SELECT u FROM User u WHERE u.email IN :emails")
    List<User> findByEmails(@Param("emails") List<String> emails);
    
    /**
     * Batch find by IDs - O(n)
     */
    @Query("SELECT u FROM User u WHERE u.id IN :ids")
    List<User> findByIds(@Param("ids") List<String> ids);
    
    /**
     * Batch update active status - O(n)
     */
    @Modifying
    @Transactional
    @Query("UPDATE User u SET u.isActive = :active WHERE u.id IN :userIds")
    int updateActiveStatus(@Param("userIds") List<String> userIds, @Param("active") Boolean active);
    
    /**
     * Batch delete users - O(n)
     */
    @Modifying
    @Transactional
    @Query("DELETE FROM User u WHERE u.id IN :userIds")
    int deleteUsers(@Param("userIds") List<String> userIds);
    
    // ==================== Recent Users ====================
    
    /**
     * Get recent users - O(1)
     */
    @Query("SELECT u FROM User u WHERE u.isActive = true AND u.isPending = false ORDER BY u.createdAt DESC")
    List<User> findRecentActiveUsers(org.springframework.data.domain.Pageable pageable);
    
    /**
     * Get recent registered users (including pending) - O(1)
     */
    @Query("SELECT u FROM User u ORDER BY u.createdAt DESC")
    List<User> findRecentUsers(org.springframework.data.domain.Pageable pageable);
    
    // ==================== Verification Token Queries ====================
    
    /**
     * Find user by verification token with expiry check - O(1)
     */
    @Query("SELECT u FROM User u WHERE u.verificationToken = :token AND u.verificationTokenExpiry > :now")
    Optional<User> findValidVerificationToken(@Param("token") String token, @Param("now") LocalDateTime now);
    
    /**
     * Find expired verification tokens - O(n)
     */
    @Query("SELECT u FROM User u WHERE u.verificationToken IS NOT NULL AND u.verificationTokenExpiry < :now")
    List<User> findUsersWithExpiredVerificationTokens(@Param("now") LocalDateTime now);
    
    // ==================== Password Reset ====================
    
    /**
     * Update password hash - O(1)
     */
    @Modifying
    @Transactional
    @Query("UPDATE User u SET u.passwordHash = :passwordHash WHERE u.id = :userId")
    void updatePassword(@Param("userId") String userId, @Param("passwordHash") String passwordHash);
    
    /**
     * Clear verification token - O(1)
     */
    @Modifying
    @Transactional
    @Query("UPDATE User u SET u.verificationToken = null, u.verificationTokenExpiry = null WHERE u.id = :userId")
    void clearVerificationToken(@Param("userId") String userId);
    
    // ==================== Optimized Queries with Projections ====================
    
    /**
     * Get user email and name only - O(1)
     */
    @Query("SELECT u.email, u.firstName, u.lastName FROM User u WHERE u.id = :userId")
    Optional<Object[]> findUserEmailAndName(@Param("userId") String userId);
    
    /**
     * Check if user is pending - O(1)
     */
    @Query("SELECT u.isPending FROM User u WHERE u.id = :userId")
    Optional<Boolean> findPendingStatus(@Param("userId") String userId);
    
    // ==================== Security Related ====================
    
    /**
     * Find user by email for authentication (includes all fields) - O(1)
     */
    @Query("SELECT u FROM User u WHERE u.email = :email")
    Optional<User> findUserForAuthentication(@Param("email") String email);
}