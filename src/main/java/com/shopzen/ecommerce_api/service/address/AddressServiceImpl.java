// com.shopzen.ecommerce_api.service.address.AddressServiceImpl.java
package com.shopzen.ecommerce_api.service.address;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.shopzen.ecommerce_api.dto.address.AddressDTO;
import com.shopzen.ecommerce_api.dto.address.AddressRequestDTO;
import com.shopzen.ecommerce_api.entity.Address;
import com.shopzen.ecommerce_api.exception.ResourceNotFoundException;
import com.shopzen.ecommerce_api.repository.AddressRepository;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Transactional
@Slf4j
public class AddressServiceImpl implements AddressService {

    private final AddressRepository addressRepository;
    
    // Cache for addresses
    private final Map<String, List<AddressDTO>> addressCache = new ConcurrentHashMap<>();
    private final Map<String, AddressDTO> addressByIdCache = new ConcurrentHashMap<>();
    private final Map<String, Long> cacheTimestamp = new ConcurrentHashMap<>();
    private static final long CACHE_EXPIRY_MS = 300_000; // 5 minutes

    @Override
    @Cacheable(value = "userAddresses", key = "#userId", unless = "#result == null || #result.isEmpty()")
    public List<AddressDTO> getAddressesByUserId(String userId) {
        log.debug("Fetching addresses for user: {}", userId);
        long startTime = System.nanoTime();
        
        // Check cache first
        List<AddressDTO> cachedAddresses = getCachedAddresses(userId);
        if (cachedAddresses != null) {
            log.debug("Address cache hit for user: {}", userId);
            return cachedAddresses;
        }
        
        List<Address> addresses = addressRepository.findByUserIdOrderByIsDefaultDesc(userId);
        
        if (addresses.isEmpty()) {
            cacheAddresses(userId, Collections.emptyList());
            return Collections.emptyList();
        }
        
        List<AddressDTO> result = addresses.stream()
                .map(this::toDTO)
                .collect(Collectors.toList());
        
        // Cache the result
        cacheAddresses(userId, result);
        
        long endTime = System.nanoTime();
        log.debug("Fetched {} addresses for user {} in {} ms", result.size(), userId, (endTime - startTime) / 1_000_000);
        
        return result;
    }

    @Override
    @Cacheable(value = "address", key = "#id + '_' + #userId", unless = "#result == null")
    public AddressDTO getAddressByIdAndUserId(String id, String userId) {
        log.debug("Fetching address by id: {} for user: {}", id, userId);
        long startTime = System.nanoTime();
        
        // Check cache first
        String cacheKey = id + "_" + userId;
        AddressDTO cachedAddress = getCachedAddressById(cacheKey);
        if (cachedAddress != null) {
            log.debug("Address cache hit for id: {}", id);
            return cachedAddress;
        }
        
        Address address = addressRepository.findByIdAndUserId(id, userId)
                .orElseThrow(() -> new ResourceNotFoundException("Address not found"));
        
        AddressDTO dto = toDTO(address);
        
        // Cache the address
        cacheAddressById(cacheKey, dto);
        
        long endTime = System.nanoTime();
        log.debug("Address fetched in {} ms", (endTime - startTime) / 1_000_000);
        
        return dto;
    }

    @Override
    @CacheEvict(value = {"userAddresses", "address"}, key = "#userId", allEntries = true)
    public AddressDTO createAddress(String userId, AddressRequestDTO request) {
        log.info("Creating address for user: {}", userId);
        long startTime = System.nanoTime();
        
        // Check if this should be default
        boolean isDefault = request.getIsDefault() != null && request.getIsDefault();
        
        if (isDefault) {
            // Clear existing defaults
            addressRepository.updateAllNonDefault(userId);
        } else {
            // Check if this is the first address
            List<Address> existingAddresses = addressRepository.findByUserIdOrderByIsDefaultDesc(userId);
            if (existingAddresses.isEmpty()) {
                isDefault = true;
            }
        }

        // Build address
        Address address = Address.builder()
                .userId(userId)
                .fullName(optimizeString(request.getFullName()))
                .phone(optimizeString(request.getPhone()))
                .addressLine1(optimizeString(request.getAddressLine1()))
                .addressLine2(optimizeString(request.getAddressLine2()))
                .city(optimizeString(request.getCity()))
                .state(optimizeString(request.getState()))
                .pincode(optimizeString(request.getPincode()))
                .country(request.getCountry() != null ? optimizeString(request.getCountry()) : "India")
                .isDefault(isDefault)
                .addressType(request.getAddressType() != null ? optimizeString(request.getAddressType()) : "home")
                .build();

        address = addressRepository.save(address);
        log.info("Address created with ID: {}", address.getId());
        
        // Clear caches
        clearAddressCache(userId);
        
        long endTime = System.nanoTime();
        log.info("Address created in {} ms", (endTime - startTime) / 1_000_000);
        
        return toDTO(address);
    }

    @Override
    @CacheEvict(value = {"userAddresses", "address"}, key = "#userId", allEntries = true)
    public AddressDTO updateAddress(String id, String userId, AddressRequestDTO request) {
        log.info("Updating address: {} for user: {}", id, userId);
        long startTime = System.nanoTime();
        
        Address address = addressRepository.findByIdAndUserId(id, userId)
                .orElseThrow(() -> new ResourceNotFoundException("Address not found"));
        
        // Check if making this default
        boolean isDefault = request.getIsDefault() != null && request.getIsDefault();
        if (isDefault && !address.getIsDefault()) {
            addressRepository.updateAllNonDefault(userId);
        }

        // Update only changed fields
        boolean hasChanges = false;
        
        if (request.getFullName() != null && !request.getFullName().equals(address.getFullName())) {
            address.setFullName(optimizeString(request.getFullName()));
            hasChanges = true;
        }
        if (request.getPhone() != null && !request.getPhone().equals(address.getPhone())) {
            address.setPhone(optimizeString(request.getPhone()));
            hasChanges = true;
        }
        if (request.getAddressLine1() != null && !request.getAddressLine1().equals(address.getAddressLine1())) {
            address.setAddressLine1(optimizeString(request.getAddressLine1()));
            hasChanges = true;
        }
        if (request.getAddressLine2() != null && !request.getAddressLine2().equals(address.getAddressLine2())) {
            address.setAddressLine2(optimizeString(request.getAddressLine2()));
            hasChanges = true;
        }
        if (request.getCity() != null && !request.getCity().equals(address.getCity())) {
            address.setCity(optimizeString(request.getCity()));
            hasChanges = true;
        }
        if (request.getState() != null && !request.getState().equals(address.getState())) {
            address.setState(optimizeString(request.getState()));
            hasChanges = true;
        }
        if (request.getPincode() != null && !request.getPincode().equals(address.getPincode())) {
            address.setPincode(optimizeString(request.getPincode()));
            hasChanges = true;
        }
        if (request.getCountry() != null && !request.getCountry().equals(address.getCountry())) {
            address.setCountry(optimizeString(request.getCountry()));
            hasChanges = true;
        }
        if (isDefault != address.getIsDefault()) {
            address.setIsDefault(isDefault);
            hasChanges = true;
        }
        if (request.getAddressType() != null && !request.getAddressType().equals(address.getAddressType())) {
            address.setAddressType(optimizeString(request.getAddressType()));
            hasChanges = true;
        }

        if (hasChanges) {
            address = addressRepository.save(address);
            log.info("Address updated: {}", id);
        } else {
            log.debug("No changes detected for address: {}", id);
        }
        
        // Clear caches
        clearAddressCache(userId);
        
        long endTime = System.nanoTime();
        log.info("Address updated in {} ms", (endTime - startTime) / 1_000_000);
        
        return toDTO(address);
    }

    @Override
    @CacheEvict(value = {"userAddresses", "address"}, key = "#userId", allEntries = true)
    public void deleteAddress(String id, String userId) {
        log.info("Deleting address: {} for user: {}", id, userId);
        long startTime = System.nanoTime();
        
        Address address = addressRepository.findByIdAndUserId(id, userId)
                .orElseThrow(() -> new ResourceNotFoundException("Address not found"));
        
        // If this was the default address, set a new default
        if (address.getIsDefault()) {
            List<Address> otherAddresses = addressRepository.findByUserIdOrderByIsDefaultDesc(userId)
                    .stream()
                    .filter(a -> !a.getId().equals(id))
                    .collect(Collectors.toList());
            
            if (!otherAddresses.isEmpty()) {
                Address newDefault = otherAddresses.get(0);
                newDefault.setIsDefault(true);
                addressRepository.save(newDefault);
                log.info("New default address set: {}", newDefault.getId());
            }
        }
        
        addressRepository.delete(address);
        log.info("Address deleted: {}", id);
        
        // Clear caches
        clearAddressCache(userId);
        
        long endTime = System.nanoTime();
        log.info("Address deleted in {} ms", (endTime - startTime) / 1_000_000);
    }

    @Override
    @CacheEvict(value = {"userAddresses", "address"}, key = "#userId", allEntries = true)
    public AddressDTO setDefaultAddress(String id, String userId) {
        log.info("Setting default address: {} for user: {}", id, userId);
        long startTime = System.nanoTime();
        
        // Clear existing defaults
        addressRepository.updateAllNonDefault(userId);
        
        Address address = addressRepository.findByIdAndUserId(id, userId)
                .orElseThrow(() -> new ResourceNotFoundException("Address not found"));
        
        address.setIsDefault(true);
        address = addressRepository.save(address);
        log.info("Default address set: {}", id);
        
        // Clear caches
        clearAddressCache(userId);
        
        long endTime = System.nanoTime();
        log.info("Default address set in {} ms", (endTime - startTime) / 1_000_000);
        
        return toDTO(address);
    }

    // ==================== Optimized Helper Methods ====================

    /**
     * Optimize string - O(n)
     */
    private String optimizeString(String value) {
        if (value == null) return null;
        return value.trim().replaceAll("\\s+", " ");
    }

    /**
     * Convert to DTO - O(1)
     */
    private AddressDTO toDTO(Address address) {
        if (address == null) return null;
        
        return AddressDTO.builder()
                .id(address.getId())
                .userId(address.getUserId())
                .fullName(address.getFullName())
                .phone(address.getPhone())
                .addressLine1(address.getAddressLine1())
                .addressLine2(address.getAddressLine2())
                .city(address.getCity())
                .state(address.getState())
                .pincode(address.getPincode())
                .country(address.getCountry())
                .isDefault(address.getIsDefault())
                .addressType(address.getAddressType())
                .createdAt(address.getCreatedAt() != null ? address.getCreatedAt().toString() : null)
                .updatedAt(address.getUpdatedAt() != null ? address.getUpdatedAt().toString() : null)
                .build();
    }

    // ==================== Caching Methods ====================

    /**
     * Get cached addresses - O(1)
     */
    private List<AddressDTO> getCachedAddresses(String userId) {
        if (userId == null) return null;
        Long timestamp = cacheTimestamp.get("addr_user_" + userId);
        if (timestamp != null && System.currentTimeMillis() - timestamp < CACHE_EXPIRY_MS) {
            return addressCache.get("addr_user_" + userId);
        }
        return null;
    }

    /**
     * Cache addresses - O(1)
     */
    private void cacheAddresses(String userId, List<AddressDTO> addresses) {
        if (userId == null) return;
        String key = "addr_user_" + userId;
        addressCache.put(key, addresses);
        cacheTimestamp.put(key, System.currentTimeMillis());
    }

    /**
     * Get cached address by id - O(1)
     */
    private AddressDTO getCachedAddressById(String cacheKey) {
        if (cacheKey == null) return null;
        Long timestamp = cacheTimestamp.get("addr_id_" + cacheKey);
        if (timestamp != null && System.currentTimeMillis() - timestamp < CACHE_EXPIRY_MS) {
            return addressByIdCache.get("addr_id_" + cacheKey);
        }
        return null;
    }

    /**
     * Cache address by id - O(1)
     */
    private void cacheAddressById(String cacheKey, AddressDTO address) {
        if (cacheKey == null || address == null) return;
        String key = "addr_id_" + cacheKey;
        addressByIdCache.put(key, address);
        cacheTimestamp.put(key, System.currentTimeMillis());
    }

    /**
     * Clear address cache - O(1)
     */
    private void clearAddressCache(String userId) {
        if (userId == null) return;
        
        String userKey = "addr_user_" + userId;
        addressCache.remove(userKey);
        cacheTimestamp.remove(userKey);
        
        // Clear individual address caches for this user
        addressByIdCache.entrySet().removeIf(entry -> {
            AddressDTO dto = entry.getValue();
            return dto != null && userId.equals(dto.getUserId());
        });
        
        log.debug("Address cache cleared for user: {}", userId);
    }
}