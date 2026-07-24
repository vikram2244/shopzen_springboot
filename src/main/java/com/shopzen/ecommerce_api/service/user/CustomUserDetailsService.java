// src/main/java/com/shopzen/ecommerce_api/service/user/CustomUserDetailsService.java
package com.shopzen.ecommerce_api.service.user;

import com.shopzen.ecommerce_api.entity.User;
import com.shopzen.ecommerce_api.repository.UserRepository;
import com.shopzen.ecommerce_api.security.CustomUserDetails;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Service
@RequiredArgsConstructor
@Slf4j
public class CustomUserDetailsService implements UserDetailsService {

    private final UserRepository userRepository;
    
    // Cache for user details to avoid repeated DB calls
    private final Map<String, UserDetails> userDetailsCache = new ConcurrentHashMap<>();
    private final Map<String, Long> cacheTimestamp = new ConcurrentHashMap<>();
    private static final long CACHE_EXPIRY_MS = 300_000; // 5 minutes

    @Override
    @Cacheable(value = "userDetails", key = "#email", unless = "#result == null")
    public UserDetails loadUserByUsername(String email) throws UsernameNotFoundException {
        log.debug("Loading user by email: {}", email);
        long startTime = System.nanoTime();
        
        // Check cache first
        UserDetails cached = getCachedUserDetails(email);
        if (cached != null) {
            log.debug("User details cache hit for: {}", email);
            return cached;
        }
        
        // Fetch from database
        User user = userRepository.findByEmail(email)
                .orElseThrow(() -> {
                    log.warn("User not found with email: {}", email);
                    return new UsernameNotFoundException("User not found with email: " + email);
                });
        
        // Create UserDetails
        UserDetails userDetails = new CustomUserDetails(user);
        
        // Cache the result
        cacheUserDetails(email, userDetails);
        
        long endTime = System.nanoTime();
        log.debug("User loaded in {} ms", (endTime - startTime) / 1_000_000);
        
        return userDetails;
    }
    
    /**
     * Load user by email with early validation - O(1)
     */
    public UserDetails loadUserByUsernameWithValidation(String email) throws UsernameNotFoundException {
        if (email == null || email.trim().isEmpty()) {
            log.warn("Empty email provided for authentication");
            throw new UsernameNotFoundException("Email cannot be empty");
        }
        
        // Normalize email to lowercase for consistent caching
        String normalizedEmail = email.trim().toLowerCase();
        return loadUserByUsername(normalizedEmail);
    }
    
    /**
     * Load user entity by email (without caching) - O(1)
     */
    public User loadUserEntityByEmail(String email) {
        if (email == null || email.trim().isEmpty()) {
            return null;
        }
        
        String normalizedEmail = email.trim().toLowerCase();
        return userRepository.findByEmail(normalizedEmail).orElse(null);
    }
    
    /**
     * Check if user exists by email - O(1)
     */
    public boolean userExists(String email) {
        if (email == null || email.trim().isEmpty()) {
            return false;
        }
        
        String normalizedEmail = email.trim().toLowerCase();
        
        // Check cache first
        if (getCachedUserDetails(normalizedEmail) != null) {
            return true;
        }
        
        return userRepository.findByEmail(normalizedEmail).isPresent();
    }
    
    /**
     * Clear user cache - O(1)
     */
    public void clearUserCache(String email) {
        if (email == null) {
            return;
        }
        String normalizedEmail = email.trim().toLowerCase();
        userDetailsCache.remove(normalizedEmail);
        cacheTimestamp.remove(normalizedEmail);
        log.debug("User cache cleared for: {}", normalizedEmail);
    }
    
    /**
     * Clear all user caches - O(n)
     */
    public void clearAllCaches() {
        int size = userDetailsCache.size();
        userDetailsCache.clear();
        cacheTimestamp.clear();
        log.info("All user caches cleared ({} entries)", size);
    }
    
    // ==================== Caching Methods ====================

    /**
     * Get cached user details - O(1)
     */
    private UserDetails getCachedUserDetails(String email) {
        if (email == null) {
            return null;
        }
        
        String normalizedEmail = email.trim().toLowerCase();
        Long timestamp = cacheTimestamp.get(normalizedEmail);
        
        if (timestamp != null && System.currentTimeMillis() - timestamp < CACHE_EXPIRY_MS) {
            return userDetailsCache.get(normalizedEmail);
        }
        
        // Remove expired cache entry
        if (timestamp != null) {
            userDetailsCache.remove(normalizedEmail);
            cacheTimestamp.remove(normalizedEmail);
        }
        
        return null;
    }
    
    /**
     * Cache user details - O(1)
     */
    private void cacheUserDetails(String email, UserDetails userDetails) {
        if (email == null || userDetails == null) {
            return;
        }
        
        String normalizedEmail = email.trim().toLowerCase();
        userDetailsCache.put(normalizedEmail, userDetails);
        cacheTimestamp.put(normalizedEmail, System.currentTimeMillis());
    }
}