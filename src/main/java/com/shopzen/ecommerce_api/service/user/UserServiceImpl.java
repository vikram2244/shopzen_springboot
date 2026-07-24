// src/main/java/com/shopzen/ecommerce_api/service/user/UserServiceImpl.java
package com.shopzen.ecommerce_api.service.user;

import com.shopzen.ecommerce_api.dto.auth.RegisterRequest;
import com.shopzen.ecommerce_api.dto.user.ProfileUpdateDTO;
import com.shopzen.ecommerce_api.dto.user.UserProfileDTO;
import com.shopzen.ecommerce_api.entity.User;
import com.shopzen.ecommerce_api.exception.ResourceNotFoundException;
import com.shopzen.ecommerce_api.repository.UserRepository;
import com.shopzen.ecommerce_api.service.email.EmailService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Transactional
@Slf4j
public class UserServiceImpl implements UserService {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final EmailService emailService;

    private static final String ADMIN_SECRET_CODE = "SHOPZEN-ADMIN-2024";
    
    // Cache for user data
    private final Map<String, User> userCache = new ConcurrentHashMap<>();
    private final Map<String, UserProfileDTO> profileCache = new ConcurrentHashMap<>();
    private final Map<String, Long> cacheTimestamp = new ConcurrentHashMap<>();
    private static final long CACHE_EXPIRY_MS = 300_000; // 5 minutes

    @Override
    @Cacheable(value = "user", key = "#email", unless = "#result == null")
    public User findByEmail(String email) {
        log.debug("Finding user by email: {}", email);
        long startTime = System.nanoTime();
        
        // Check cache first
        User cachedUser = getCachedUser(email);
        if (cachedUser != null) {
            log.debug("User cache hit for: {}", email);
            return cachedUser;
        }
        
        User user = userRepository.findByEmail(email)
                .orElseThrow(() -> new ResourceNotFoundException("User not found with email: " + email));
        
        cacheUser(email, user);
        
        long endTime = System.nanoTime();
        log.debug("User found in {} ms", (endTime - startTime) / 1_000_000);
        
        return user;
    }

    @Override
    @Cacheable(value = "user", key = "#id", unless = "#result == null")
    public User findById(String id) {
        log.debug("Finding user by id: {}", id);
        long startTime = System.nanoTime();
        
        // Check cache first
        User cachedUser = getCachedUserById(id);
        if (cachedUser != null) {
            log.debug("User cache hit for id: {}", id);
            return cachedUser;
        }
        
        User user = userRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("User not found with id: " + id));
        
        cacheUser(user);
        
        long endTime = System.nanoTime();
        log.debug("User found in {} ms", (endTime - startTime) / 1_000_000);
        
        return user;
    }

    @Override
    public List<User> findAllUsers() {
        log.debug("Finding all users");
        return userRepository.findAll();
    }

    @Override
    @CacheEvict(value = {"user", "userProfile"}, allEntries = true)
    public User registerUser(RegisterRequest request) {
        log.info("📝 Registering user: {}", request.getEmail());
        long startTime = System.nanoTime();
        
        // Validate user existence
        validateUserNotExists(request.getEmail());
        
        // Check admin registration
        boolean isAdmin = validateAdminRegistration(request);
        
        // Generate verification token
        String verificationToken = generateVerificationToken();
        LocalDateTime expiryDate = LocalDateTime.now().plusMinutes(2);
        
        log.info("🔑 Generated token: {}", verificationToken);
        log.info("⏰ Token expiry: {} (2 minutes from now)", expiryDate);

        // Build user
        User user = buildUser(request, isAdmin, verificationToken, expiryDate);

        // Save user
        user = userRepository.save(user);
        log.info("✅ Pending user saved with ID: {}, isAdmin: {}", user.getId(), user.getIsAdmin());

        // Send verification email (async)
        sendVerificationEmailAsync(user);

        // Clear cache
        clearUserCache(user.getEmail());
        
        long endTime = System.nanoTime();
        log.info("User registration completed in {} ms", (endTime - startTime) / 1_000_000);
        
        return user;
    }

    @Override
    @CacheEvict(value = {"user", "userProfile"}, allEntries = true)
    public User verifyUser(String token) {
        log.info("🔍 Verifying token: {}", token);
        long startTime = System.nanoTime();
        
        validateToken(token);
        
        User user = userRepository.findByVerificationToken(token)
                .orElseThrow(() -> {
                    log.error("❌ Invalid verification token: {}", token);
                    return new RuntimeException("Invalid verification token");
                });

        log.info("✅ Found user with token: {}", user.getEmail());

        validateUserVerification(user);
        
        // Activate user
        user.setEmailVerified(true);
        user.setIsActive(true);
        user.setIsPending(false);
        user.setVerificationToken(null);
        user.setVerificationTokenExpiry(null);
        user = userRepository.save(user);

        log.info("✅ Email verified and user activated: {} (isAdmin: {})", user.getEmail(), user.getIsAdmin());
        
        // Clear cache
        clearUserCache(user.getEmail());
        
        long endTime = System.nanoTime();
        log.info("Verification completed in {} ms", (endTime - startTime) / 1_000_000);
        
        return user;
    }

    @Override
    @CacheEvict(value = {"user", "userProfile"}, allEntries = true)
    public void resendVerificationEmail(String email) {
        log.info("📧 Resending verification email for: {}", email);
        
        User user = findByEmail(email);
        
        if (user.getEmailVerified()) {
            log.warn("⚠️ Email already verified for: {}", email);
            throw new RuntimeException("Email already verified");
        }

        String newToken = UUID.randomUUID().toString();
        LocalDateTime newExpiry = LocalDateTime.now().plusMinutes(2);
        
        user.setVerificationToken(newToken);
        user.setVerificationTokenExpiry(newExpiry);
        user = userRepository.save(user);
        
        log.info("🔄 New token generated for: {}", email);

        try {
            emailService.sendVerificationEmail(user.getEmail(), newToken);
            log.info("📧 Resent verification email to: {}", user.getEmail());
        } catch (Exception e) {
            log.error("❌ Failed to send verification email: {}", e.getMessage());
            throw new RuntimeException("Failed to send verification email.");
        }
        
        // Clear cache
        clearUserCache(email);
    }

    @Override
    @CacheEvict(value = {"user", "userProfile"}, allEntries = true)
    public User updateProfile(String userId, ProfileUpdateDTO profileUpdate) {
        log.info("Updating profile for user: {}", userId);
        
        User user = findById(userId);
        
        // Only update changed fields
        boolean hasChanges = false;
        
        if (profileUpdate.getFirstName() != null && !profileUpdate.getFirstName().equals(user.getFirstName())) {
            user.setFirstName(profileUpdate.getFirstName());
            hasChanges = true;
        }
        if (profileUpdate.getLastName() != null && !profileUpdate.getLastName().equals(user.getLastName())) {
            user.setLastName(profileUpdate.getLastName());
            hasChanges = true;
        }
        if (profileUpdate.getPhone() != null && !profileUpdate.getPhone().equals(user.getPhone())) {
            user.setPhone(profileUpdate.getPhone());
            hasChanges = true;
        }
        if (profileUpdate.getDateOfBirth() != null && !profileUpdate.getDateOfBirth().equals(user.getDateOfBirth())) {
            user.setDateOfBirth(profileUpdate.getDateOfBirth());
            hasChanges = true;
        }
        if (profileUpdate.getGender() != null && !profileUpdate.getGender().equals(user.getGender())) {
            user.setGender(profileUpdate.getGender());
            hasChanges = true;
        }
        if (profileUpdate.getProfileImage() != null && !profileUpdate.getProfileImage().equals(user.getProfileImage())) {
            user.setProfileImage(profileUpdate.getProfileImage());
            hasChanges = true;
        }

        if (hasChanges) {
            user = userRepository.save(user);
            log.info("Profile updated for user: {}", userId);
            // Clear cache
            clearUserCache(user.getEmail());
        } else {
            log.debug("No changes detected for user: {}", userId);
        }
        
        return user;
    }

    @Override
    @Cacheable(value = "userProfile", key = "#userId", unless = "#result == null")
    public UserProfileDTO getUserProfile(String userId) {
        log.debug("Getting profile for user: {}", userId);
        long startTime = System.nanoTime();
        
        // Check cache first
        UserProfileDTO cachedProfile = getCachedProfile(userId);
        if (cachedProfile != null) {
            log.debug("Profile cache hit for: {}", userId);
            return cachedProfile;
        }
        
        User user = findById(userId);
        UserProfileDTO dto = toUserProfileDTO(user);
        
        // Cache profile
        cacheProfile(userId, dto);
        
        long endTime = System.nanoTime();
        log.debug("Profile fetched in {} ms", (endTime - startTime) / 1_000_000);
        
        return dto;
    }

    @Override
    @CacheEvict(value = {"user", "userProfile"}, allEntries = true)
    public UserProfileDTO updateUserProfile(String userId, UserProfileDTO profileDTO) {
        log.info("Updating user profile for: {}", userId);
        
        User user = findById(userId);
        
        // Only update changed fields
        boolean hasChanges = false;
        
        if (profileDTO.getFirstName() != null && !profileDTO.getFirstName().equals(user.getFirstName())) {
            user.setFirstName(profileDTO.getFirstName());
            hasChanges = true;
        }
        if (profileDTO.getLastName() != null && !profileDTO.getLastName().equals(user.getLastName())) {
            user.setLastName(profileDTO.getLastName());
            hasChanges = true;
        }
        if (profileDTO.getPhone() != null && !profileDTO.getPhone().equals(user.getPhone())) {
            user.setPhone(profileDTO.getPhone());
            hasChanges = true;
        }
        if (profileDTO.getDateOfBirth() != null && !profileDTO.getDateOfBirth().equals(user.getDateOfBirth())) {
            user.setDateOfBirth(profileDTO.getDateOfBirth());
            hasChanges = true;
        }
        if (profileDTO.getGender() != null && !profileDTO.getGender().equals(user.getGender())) {
            user.setGender(profileDTO.getGender());
            hasChanges = true;
        }
        if (profileDTO.getAvatarUrl() != null && !profileDTO.getAvatarUrl().equals(user.getProfileImage())) {
            user.setProfileImage(profileDTO.getAvatarUrl());
            hasChanges = true;
        }
        
        if (hasChanges) {
            user = userRepository.save(user);
            log.info("Profile updated for user: {}", userId);
            // Clear cache
            clearUserCache(user.getEmail());
        } else {
            log.debug("No changes detected for user: {}", userId);
        }
        
        return toUserProfileDTO(user);
    }

    @Override
    @CacheEvict(value = {"user", "userProfile"}, allEntries = true)
    public User makeAdmin(String userId) {
        log.info("Making user admin: {}", userId);
        
        User user = findById(userId);
        user.setIsAdmin(true);
        user = userRepository.save(user);
        log.info("✅ USER MADE ADMIN: {}", user.getEmail());
        
        // Clear cache
        clearUserCache(user.getEmail());
        
        return user;
    }

    @Override
    @Transactional
    public void createPasswordResetToken(String email) {
        log.info("Creating password reset token for: {}", email);
        
        User user = findByEmail(email);
        
        if (!user.getEmailVerified()) {
            throw new RuntimeException("Please verify your email first before resetting password");
        }
        
        String resetToken = UUID.randomUUID().toString();
        user.setVerificationToken(resetToken);
        user.setVerificationTokenExpiry(LocalDateTime.now().plusHours(1));
        userRepository.save(user);
        
        try {
            emailService.sendPasswordResetEmail(user.getEmail(), resetToken);
            log.info("📧 Password reset email sent to: {}", user.getEmail());
        } catch (Exception e) {
            log.error("Failed to send password reset email: {}", e.getMessage());
            throw new RuntimeException("Failed to send password reset email");
        }
        
        log.info("✅ Password reset token created for user: {}", user.getEmail());
        
        // Clear cache
        clearUserCache(email);
    }

    @Override
    @Transactional
    public void resetPassword(String token, String newPassword) {
        log.info("Resetting password with token: {}", token);
        
        User user = userRepository.findByVerificationToken(token)
                .orElseThrow(() -> new RuntimeException("Invalid reset token"));

        if (user.getVerificationTokenExpiry() == null) {
            throw new RuntimeException("Invalid token: expiry date missing");
        }

        if (user.getVerificationTokenExpiry().isBefore(LocalDateTime.now())) {
            throw new RuntimeException("Reset token has expired");
        }

        if (!user.getEmailVerified()) {
            throw new RuntimeException("Cannot reset password for unverified account");
        }
        
        user.setPasswordHash(passwordEncoder.encode(newPassword));
        user.setVerificationToken(null);
        user.setVerificationTokenExpiry(null);
        userRepository.save(user);
        
        log.info("✅ Password reset successfully for user: {}", user.getEmail());
        
        // Clear cache
        clearUserCache(user.getEmail());
    }

    @Override
    public boolean existsByEmail(String email) {
        return userRepository.findByEmail(email).isPresent();
    }

    // ==================== Optimized Helper Methods ====================

    /**
     * Validate user doesn't exist - O(1)
     */
    private void validateUserNotExists(String email) {
        if (userRepository.findByEmail(email).isPresent()) {
            throw new RuntimeException("User already exists with email: " + email);
        }
    }

    /**
     * Validate admin registration - O(1)
     */
    private boolean validateAdminRegistration(RegisterRequest request) {
        if (request.getIsAdmin() != null && request.getIsAdmin()) {
            if (request.getAdminCode() == null || request.getAdminCode().isEmpty()) {
                throw new RuntimeException("Admin code is required for admin registration");
            }
            if (!request.getAdminCode().equals(ADMIN_SECRET_CODE)) {
                throw new RuntimeException("Invalid admin secret code");
            }
            log.info("👑 Admin registration validated for: {}", request.getEmail());
            return true;
        }
        return false;
    }

    /**
     * Generate verification token - O(1)
     */
    private String generateVerificationToken() {
        return UUID.randomUUID().toString();
    }

    /**
     * Build user - O(1)
     */
    private User buildUser(RegisterRequest request, boolean isAdmin, String token, LocalDateTime expiry) {
        User user = new User();
        user.setEmail(request.getEmail());
        user.setPasswordHash(passwordEncoder.encode(request.getPassword()));
        user.setFirstName(request.getFirstName());
        user.setLastName(request.getLastName());
        user.setPhone(request.getPhone());
        user.setIsActive(false);
        user.setIsAdmin(isAdmin);
        user.setEmailVerified(false);
        user.setPhoneVerified(false);
        user.setIsPending(true);
        user.setVerificationToken(token);
        user.setVerificationTokenExpiry(expiry);
        return user;
    }

    /**
     * Send verification email async - O(1)
     */
    private void sendVerificationEmailAsync(User user) {
        try {
            emailService.sendVerificationEmail(user.getEmail(), user.getVerificationToken());
            log.info("📧 Verification email sent to: {}", user.getEmail());
        } catch (Exception e) {
            log.warn("⚠️ Email not sent: {}", e.getMessage());
        }
    }

    /**
     * Validate token - O(1)
     */
    private void validateToken(String token) {
        if (token == null || token.trim().isEmpty()) {
            log.error("❌ Token is null or empty");
            throw new RuntimeException("Verification token is required");
        }
    }

    /**
     * Validate user verification - O(1)
     */
    private void validateUserVerification(User user) {
        if (user.getEmailVerified()) {
            log.warn("⚠️ Email already verified for user: {}", user.getEmail());
            throw new RuntimeException("Email already verified");
        }

        if (user.getVerificationTokenExpiry() == null) {
            log.error("❌ Token expiry is null for user: {}", user.getEmail());
            throw new RuntimeException("Invalid token: expiry date missing");
        }

        if (user.getVerificationTokenExpiry().isBefore(LocalDateTime.now())) {
            log.error("❌ Token expired for user: {}, expiry: {}", 
                user.getEmail(), user.getVerificationTokenExpiry());
            throw new RuntimeException("Verification token has expired. Please register again.");
        }
    }

    // ==================== DTO Conversion Methods ====================

    private UserProfileDTO toUserProfileDTO(User user) {
        return UserProfileDTO.builder()
                .id(user.getId())
                .email(user.getEmail())
                .firstName(user.getFirstName())
                .lastName(user.getLastName())
                .fullName(user.getFirstName() + " " + user.getLastName())
                .avatarUrl(user.getProfileImage())
                .phone(user.getPhone())
                .dateOfBirth(user.getDateOfBirth())
                .gender(user.getGender())
                .isAdmin(user.getIsAdmin())
                .isActive(user.getIsActive())
                .createdAt(user.getCreatedAt())
                .updatedAt(user.getUpdatedAt())
                .build();
    }

    // ==================== Caching Methods ====================

    /**
     * Get cached user by email - O(1)
     */
    private User getCachedUser(String email) {
        if (email == null) return null;
        String key = "email_" + email.toLowerCase();
        Long timestamp = cacheTimestamp.get(key);
        if (timestamp != null && System.currentTimeMillis() - timestamp < CACHE_EXPIRY_MS) {
            return userCache.get(key);
        }
        return null;
    }

    /**
     * Get cached user by id - O(1)
     */
    private User getCachedUserById(String id) {
        if (id == null) return null;
        String key = "id_" + id;
        Long timestamp = cacheTimestamp.get(key);
        if (timestamp != null && System.currentTimeMillis() - timestamp < CACHE_EXPIRY_MS) {
            return userCache.get(key);
        }
        return null;
    }

    /**
     * Cache user - O(1)
     */
    private void cacheUser(User user) {
        if (user == null) return;
        String emailKey = "email_" + user.getEmail().toLowerCase();
        String idKey = "id_" + user.getId();
        long now = System.currentTimeMillis();
        userCache.put(emailKey, user);
        userCache.put(idKey, user);
        cacheTimestamp.put(emailKey, now);
        cacheTimestamp.put(idKey, now);
    }

    /**
     * Cache user by email - O(1)
     */
    private void cacheUser(String email, User user) {
        if (email == null || user == null) return;
        String key = "email_" + email.toLowerCase();
        userCache.put(key, user);
        cacheTimestamp.put(key, System.currentTimeMillis());
    }

    /**
     * Get cached profile - O(1)
     */
    private UserProfileDTO getCachedProfile(String userId) {
        if (userId == null) return null;
        Long timestamp = cacheTimestamp.get("profile_" + userId);
        if (timestamp != null && System.currentTimeMillis() - timestamp < CACHE_EXPIRY_MS) {
            return profileCache.get("profile_" + userId);
        }
        return null;
    }

    /**
     * Cache profile - O(1)
     */
    private void cacheProfile(String userId, UserProfileDTO profile) {
        if (userId == null || profile == null) return;
        String key = "profile_" + userId;
        profileCache.put(key, profile);
        cacheTimestamp.put(key, System.currentTimeMillis());
    }

    /**
     * Clear user cache - O(1)
     */
    private void clearUserCache(String email) {
        if (email == null) return;
        String emailKey = "email_" + email.toLowerCase();
        userCache.remove(emailKey);
        cacheTimestamp.remove(emailKey);
        // Also clear profile cache
        profileCache.entrySet().removeIf(entry -> entry.getValue() != null && 
            email.equals(entry.getValue().getEmail()));
        log.debug("Cache cleared for user: {}", email);
    }
}