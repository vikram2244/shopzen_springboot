package com.shopzen.ecommerce_api.service.order;

import com.shopzen.ecommerce_api.dto.order.OrderDTO;
import com.shopzen.ecommerce_api.dto.order.OrderRequestDTO;
import com.shopzen.ecommerce_api.entity.*;
import com.shopzen.ecommerce_api.exception.ResourceNotFoundException;
import com.shopzen.ecommerce_api.exception.UnauthorizedException;
import com.shopzen.ecommerce_api.repository.*;
import com.shopzen.ecommerce_api.service.email.EmailService;
import com.shopzen.ecommerce_api.service.notification.NotificationService;
import com.shopzen.ecommerce_api.util.EntityMapper;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Transactional
@Slf4j
public class OrderServiceImpl implements OrderService {

    private final OrderRepository orderRepository;
    private final CartItemRepository cartItemRepository;
    private final CartRepository cartRepository;
    private final ProductRepository productRepository;
    private final CouponRepository couponRepository;
    private final UserRepository userRepository;
    private final EmailService emailService;
    private final NotificationService notificationService;
    private final EntityMapper entityMapper;

    private static final BigDecimal TAX_RATE = new BigDecimal("0.18");
    private static final BigDecimal FREE_SHIPPING_THRESHOLD = new BigDecimal("999");
    private static final BigDecimal SHIPPING_CHARGE = new BigDecimal("49");
    
    // Cache for product lookups
    private final Map<String, Product> productCache = new ConcurrentHashMap<>();
    private final Map<String, Long> cacheTimestamp = new ConcurrentHashMap<>();
    private static final long CACHE_EXPIRY_MS = 300_000; // 5 minutes
    
    // Cache for order status transitions
    private final Map<String, List<String>> transitionCache = new ConcurrentHashMap<>();

    @Override
    @Transactional
    public OrderDTO createOrder(String userId, OrderRequestDTO request) {
        log.info("Creating order for user: {}", userId);
        long startTime = System.nanoTime();
        
        try {
            validateRequest(request);
            
            // Get cart and items
            Cart cart = getCartOrThrow(userId);
            List<CartItem> cartItems = getCartItems(cart.getId());
            
            if (cartItems.isEmpty()) {
                throw new IllegalStateException("Cart is empty");
            }

            // Batch fetch products in one query
            List<String> productIds = cartItems.stream()
                    .map(CartItem::getProductId)
                    .distinct()
                    .collect(Collectors.toList());
            
            Map<String, Product> productMap = batchFetchProducts(productIds);
            
            // Calculate totals and validate stock
            OrderCalculationResult calcResult = calculateOrderTotals(cartItems, productMap, request);
            
            // ✅ Step 1: Build and SAVE the Order FIRST to generate ID
            Order order = buildOrder(userId, request, calcResult);
            order = orderRepository.save(order);
            log.info("Order created with ID: {}", order.getId());
            
            // ✅ Step 2: Create OrderItems with the saved order ID
            List<OrderItem> orderItems = createOrderItems(order, cartItems, productMap);
            order.setOrderItems(orderItems);
            
            // ✅ Step 3: Save the Order with its items
            order = orderRepository.save(order);
            
            // Clear cart
            clearCart(cart);
            
            // Send notifications
            sendOrderNotifications(order, userId);
            
            // Clear caches
            clearOrderCache(order.getId());
            
            long endTime = System.nanoTime();
            log.info("Order created successfully: {} in {} ms", order.getId(), (endTime - startTime) / 1_000_000);
            
            return entityMapper.toOrderDTO(order);
            
        } catch (Exception e) {
            log.error("Error creating order: {}", e.getMessage(), e);
            throw new RuntimeException("Failed to create order: " + e.getMessage());
        }
    }

    @Override
    @Cacheable(value = "order", key = "#orderId", unless = "#result == null")
    public OrderDTO getOrder(String userId, String orderId) {
        log.info("Fetching order {} for user {}", orderId, userId);
        Order order = orderRepository.findByIdAndUserId(orderId, userId)
                .orElseThrow(() -> new ResourceNotFoundException("Order not found with ID: " + orderId));
        return entityMapper.toOrderDTO(order);
    }

    @Override
    public OrderDTO getOrderByNumber(String orderNumber) {
        log.info("Fetching order by number: {}", orderNumber);
        Order order = orderRepository.findByOrderNumber(orderNumber)
                .orElseThrow(() -> new ResourceNotFoundException("Order not found with number: " + orderNumber));
        return entityMapper.toOrderDTO(order);
    }

    @Override
    @Cacheable(value = "userOrders", key = "#userId", unless = "#result == null || #result.isEmpty()")
    public List<OrderDTO> getUserOrders(String userId) {
        log.info("Fetching all orders for user: {}", userId);
        return orderRepository.findByUserIdOrderByCreatedAtDesc(userId)
                .stream()
                .map(entityMapper::toOrderDTO)
                .collect(Collectors.toList());
    }

    @Override
    @Deprecated
    public OrderDTO updateOrderStatus(String orderId, String status) {
        log.warn("Deprecated updateOrderStatus called without admin user ID");
        return updateOrderStatus(null, orderId, status);
    }

    @Override
    @CacheEvict(value = {"order", "userOrders", "ordersByStatus", "adminOrders"}, allEntries = true)
    public OrderDTO updateOrderStatus(String adminUserId, String orderId, String status) {
        log.info("Admin {} updating order {} status to: {}", adminUserId, orderId, status);
        
        validateStatus(status);
        
        Order order = findOrderOrThrow(orderId);
        validateAdminPermission(order, adminUserId);
        
        String oldStatus = order.getStatus();
        
        if (order.getStatus().equalsIgnoreCase(status)) {
            log.info("Order {} is already in status: {}", orderId, status);
            return entityMapper.toOrderDTO(order);
        }
        
        validateStatusTransition(order.getStatus(), status);
        
        order.setStatus(status);
        
        if ("delivered".equalsIgnoreCase(status)) {
            order.setPaymentStatus("completed");
        }
        
        if ("cancelled".equalsIgnoreCase(status)) {
            order.setPaymentStatus("cancelled");
            restoreStock(order);
        }
        
        Order savedOrder = orderRepository.save(order);
        log.info("Order {} status updated to: {}", orderId, status);
        
        // Send notifications
        sendStatusNotifications(savedOrder, adminUserId, oldStatus, status);
        
        // Clear caches
        clearOrderCache(orderId);
        
        return entityMapper.toOrderDTO(savedOrder);
    }

    @Override
    public List<OrderDTO> getOrdersByStatus(String status) {
        log.info("Fetching orders with status: {}", status);
        if ("all".equalsIgnoreCase(status)) {
            return orderRepository.findAllByOrderByCreatedAtDesc()
                    .stream()
                    .map(entityMapper::toOrderDTO)
                    .collect(Collectors.toList());
        }
        return orderRepository.findByStatus(status)
                .stream()
                .map(entityMapper::toOrderDTO)
                .collect(Collectors.toList());
    }

    @Override
    @Cacheable(value = "allOrders", key = "#pageable.pageNumber + '_' + #pageable.pageSize", unless = "#result == null || #result.isEmpty()")
    public Page<OrderDTO> getAllOrders(Pageable pageable) {
        log.info("Fetching all orders with pagination: page={}, size={}", 
            pageable.getPageNumber(), pageable.getPageSize());
        return orderRepository.findAll(pageable)
                .map(entityMapper::toOrderDTO);
    }

    @Override
    @Cacheable(value = "ordersByStatus", key = "#status + '_' + #pageable.pageNumber + '_' + #pageable.pageSize", unless = "#result == null || #result.isEmpty()")
    public Page<OrderDTO> getOrdersByStatus(String status, Pageable pageable) {
        log.info("Fetching orders with status: {} with pagination", status);
        if ("all".equalsIgnoreCase(status)) {
            return orderRepository.findAll(pageable)
                    .map(entityMapper::toOrderDTO);
        }
        return orderRepository.findByStatus(status, pageable)
                .map(entityMapper::toOrderDTO);
    }

    @Override
    @Cacheable(value = "adminOrders", key = "#adminUserId + '_' + #pageable.pageNumber + '_' + #pageable.pageSize", unless = "#result == null || #result.isEmpty()")
    public Page<OrderDTO> getOrdersByAdmin(String adminUserId, Pageable pageable) {
        log.info("Fetching orders for admin (product owner): {}", adminUserId);
        return orderRepository.findByAdminId(adminUserId, pageable)
                .map(entityMapper::toOrderDTO);
    }

    @Override
    public Page<OrderDTO> getOrdersByStatusAndAdmin(String status, String adminUserId, Pageable pageable) {
        log.info("Fetching orders with status: {} for admin: {} with pagination", status, adminUserId);
        
        Page<Order> orders;
        if ("all".equalsIgnoreCase(status)) {
            orders = orderRepository.findByAdminId(adminUserId, pageable);
        } else {
            orders = orderRepository.findByStatusAndAdminId(status, adminUserId, pageable);
        }
        return orders.map(entityMapper::toOrderDTO);
    }

    @Override
    public boolean canUpdateOrder(String userId, String orderId) {
        if (userId == null || orderId == null) {
            return false;
        }
        try {
            Order order = orderRepository.findById(orderId).orElse(null);
            if (order == null) return false;
            if (order.getAdminId() == null) return false;
            return order.getAdminId().equals(userId);
        } catch (Exception e) {
            log.error("Error checking update permission: {}", e.getMessage());
            return false;
        }
    }

    @Override
    @CacheEvict(value = {"order", "userOrders"}, allEntries = true)
    public OrderDTO cancelOrder(String userId, String orderId) {
        log.info("Cancelling order {} for user {}", orderId, userId);
        
        Order order = orderRepository.findByIdAndUserId(orderId, userId)
                .orElseThrow(() -> new ResourceNotFoundException("Order not found with ID: " + orderId));
        
        if (!canCancelOrder(order)) {
            throw new IllegalStateException("Order cannot be cancelled in its current state: " + order.getStatus());
        }
        
        String oldStatus = order.getStatus();
        order.setStatus("cancelled");
        order.setPaymentStatus("refunded");
        
        restoreStock(order);
        
        Order cancelledOrder = orderRepository.save(order);
        log.info("Order {} cancelled successfully", orderId);
        
        // Send cancellation notifications
        sendCancellationNotifications(cancelledOrder, userId);
        
        // Clear caches
        clearOrderCache(orderId);
        
        return entityMapper.toOrderDTO(cancelledOrder);
    }

    // ==================== Optimized Helper Methods ====================

    /**
     * Validate request - O(1)
     */
    private void validateRequest(OrderRequestDTO request) {
        if (request.getAddress() == null) {
            throw new IllegalArgumentException("Address is required");
        }
    }

    /**
     * Get cart or throw - O(1)
     */
    private Cart getCartOrThrow(String userId) {
        return cartRepository.findByUserId(userId)
                .orElseThrow(() -> new IllegalStateException("Cart not found for user: " + userId));
    }

    /**
     * Get cart items - O(1)
     */
    private List<CartItem> getCartItems(String cartId) {
        return cartItemRepository.findByCartId(cartId);
    }

    /**
     * Batch fetch products - O(n) with single query
     */
    private Map<String, Product> batchFetchProducts(List<String> productIds) {
        Map<String, Product> productMap = new HashMap<>();
        List<String> uncachedIds = new ArrayList<>();
        
        // Check cache first
        for (String id : productIds) {
            Product cached = getCachedProduct(id);
            if (cached != null) {
                productMap.put(id, cached);
            } else {
                uncachedIds.add(id);
            }
        }
        
        // Fetch uncached products
        if (!uncachedIds.isEmpty()) {
            List<Product> products = productRepository.findAllById(uncachedIds);
            for (Product product : products) {
                cacheProduct(product);
                productMap.put(product.getId(), product);
            }
        }
        
        return productMap;
    }

    /**
     * Calculate order totals - O(n)
     */
    private OrderCalculationResult calculateOrderTotals(
            List<CartItem> cartItems, 
            Map<String, Product> productMap, 
            OrderRequestDTO request) {
        
        BigDecimal subtotal = BigDecimal.ZERO;
        String adminId = null;
        boolean multipleAdmins = false;
        
        for (CartItem item : cartItems) {
            Product product = productMap.get(item.getProductId());
            if (product == null) {
                throw new ResourceNotFoundException("Product not found: " + item.getProductId());
            }
            
            if (product.getStockQuantity() < item.getQuantity()) {
                throw new IllegalStateException("Insufficient stock for product: " + product.getName());
            }
            
            String productAdminId = product.getCreatedBy();
            if (productAdminId != null) {
                if (adminId == null) {
                    adminId = productAdminId;
                } else if (!adminId.equals(productAdminId)) {
                    multipleAdmins = true;
                }
            }
            
            subtotal = subtotal.add(product.getSellingPrice().multiply(BigDecimal.valueOf(item.getQuantity())));
        }

        if (multipleAdmins) {
            log.warn("Order contains products from multiple admins. Using admin {} for the order", adminId);
        }

        // Calculate discount
        BigDecimal discount = calculateDiscount(request.getCouponCode(), subtotal, adminId);
        
        // Calculate shipping, tax and total
        BigDecimal discountedSubtotal = subtotal.subtract(discount);
        BigDecimal shippingCharge = discountedSubtotal.compareTo(FREE_SHIPPING_THRESHOLD) >= 0 ?
                BigDecimal.ZERO : SHIPPING_CHARGE;
        BigDecimal taxableAmount = discountedSubtotal.add(shippingCharge);
        BigDecimal tax = taxableAmount.multiply(TAX_RATE).setScale(2, RoundingMode.HALF_UP);
        BigDecimal total = discountedSubtotal.add(shippingCharge).add(tax);
        
        return new OrderCalculationResult(subtotal, discount, shippingCharge, tax, total, adminId);
    }

    /**
     * Calculate discount - O(1)
     */
    private BigDecimal calculateDiscount(String couponCode, BigDecimal subtotal, String adminId) {
        if (couponCode == null || couponCode.isEmpty()) {
            return BigDecimal.ZERO;
        }
        
        Coupon coupon = couponRepository.findByCodeAndIsActiveTrue(couponCode).orElse(null);
        if (coupon != null && coupon.isValid()) {
            if (adminId != null && coupon.getCreatedBy() != null && !coupon.getCreatedBy().equals(adminId)) {
                log.warn("Coupon {} belongs to admin {} but products belong to admin {}", 
                    couponCode, coupon.getCreatedBy(), adminId);
                return BigDecimal.ZERO;
            }
            BigDecimal discount = coupon.calculateDiscount(subtotal);
            coupon.setUsedCount(coupon.getUsedCount() + 1);
            couponRepository.save(coupon);
            log.info("Applied coupon: {}, discount: {}", coupon.getCode(), discount);
            return discount;
        }
        log.warn("Invalid or expired coupon: {}", couponCode);
        return BigDecimal.ZERO;
    }

    /**
     * ✅ FIXED: Build order - O(1)
     * This method no longer includes order items
     */
    private Order buildOrder(String userId, OrderRequestDTO request, OrderCalculationResult calc) {
        AddressSnapshot addressSnapshot = entityMapper.toAddressSnapshot(request.getAddress());
        
        return Order.builder()
                .userId(userId)
                .orderNumber(generateOrderNumber())
                .status("pending")
                .paymentMethod(request.getPaymentMethod())
                .paymentStatus(request.getPaymentMethod().equals("cod") ? "pending" : "paid")
                .subtotal(calc.subtotal)
                .discount(calc.discount)
                .shippingCharge(calc.shippingCharge)
                .tax(calc.tax)
                .total(calc.total)
                .couponCode(request.getCouponCode())
                .addressSnapshot(addressSnapshot)
                .notes(request.getNotes())
                .createdBy(userId)
                .adminId(calc.adminId)
                .build();
    }

    /**
     * ✅ FIXED: Create order items with the saved order ID - O(n)
     */
    private List<OrderItem> createOrderItems(
            Order order, 
            List<CartItem> cartItems, 
            Map<String, Product> productMap) {
        
        List<OrderItem> orderItems = new ArrayList<>();
        
        for (CartItem cartItem : cartItems) {
            Product product = productMap.get(cartItem.getProductId());
            if (product == null) continue;
            
            OrderItem orderItem = OrderItem.builder()
                    .orderId(order.getId()) // ✅ Now order.getId() is NOT null
                    .productId(product.getId())
                    .productSnapshot(entityMapper.toProductSnapshot(product))
                    .quantity(cartItem.getQuantity())
                    .unitPrice(product.getSellingPrice())
                    .totalPrice(product.getSellingPrice().multiply(BigDecimal.valueOf(cartItem.getQuantity())))
                    .selectedColor(cartItem.getSelectedColor())
                    .selectedSize(cartItem.getSelectedSize())
                    .build();
            
            orderItems.add(orderItem);
            
            // Update stock
            int newStock = product.getStockQuantity() - cartItem.getQuantity();
            product.setStockQuantity(newStock);
            productRepository.save(product);
            log.debug("Updated stock for product {}: {}", product.getId(), newStock);
        }
        
        return orderItems;
    }

    /**
     * Clear cart - O(1)
     */
    private void clearCart(Cart cart) {
        cartItemRepository.deleteByCartId(cart.getId());
        log.info("Cleared cart: {}", cart.getId());
    }

    /**
     * Send order notifications - O(1)
     */
    private void sendOrderNotifications(Order order, String userId) {
        try {
            User user = userRepository.findById(userId)
                    .orElseThrow(() -> new ResourceNotFoundException("User not found: " + userId));
            
            emailService.sendOrderConfirmationEmail(order, user);
            notificationService.createOrderConfirmationNotification(order, user);
            log.info("Order notifications sent for: {}", order.getId());
        } catch (Exception e) {
            log.error("Failed to send order notifications: {}", e.getMessage());
        }
    }

    /**
     * Send status notifications - O(1)
     */
    private void sendStatusNotifications(Order order, String adminUserId, String oldStatus, String newStatus) {
        try {
            User user = userRepository.findById(order.getUserId())
                    .orElseThrow(() -> new ResourceNotFoundException("User not found: " + order.getUserId()));
            
            sendStatusUpdateEmail(order, user, oldStatus, newStatus);
            createNotificationForStatusChange(order, user, oldStatus, newStatus);
            log.info("Status notifications sent for order: {}", order.getId());
        } catch (Exception e) {
            log.error("Failed to send status notifications: {}", e.getMessage());
        }
    }

    /**
     * Send cancellation notifications - O(1)
     */
    private void sendCancellationNotifications(Order order, String userId) {
        try {
            User user = userRepository.findById(userId)
                    .orElseThrow(() -> new ResourceNotFoundException("User not found: " + userId));
            
            emailService.sendOrderCancelledEmail(order, user);
            notificationService.createOrderCancelledNotification(order, user);
            log.info("Cancellation notifications sent for order: {}", order.getId());
        } catch (Exception e) {
            log.error("Failed to send cancellation notifications: {}", e.getMessage());
        }
    }

    /**
     * Generate order number - O(1)
     */
    private String generateOrderNumber() {
        return "ORD" + System.currentTimeMillis() + 
               UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    }

    /**
     * Validate status - O(1)
     */
    private void validateStatus(String status) {
        if (status == null || status.trim().isEmpty()) {
            throw new IllegalArgumentException("Status cannot be null or empty");
        }
    }

    /**
     * Find order or throw - O(1)
     */
    private Order findOrderOrThrow(String orderId) {
        return orderRepository.findById(orderId)
                .orElseThrow(() -> new ResourceNotFoundException("Order not found with ID: " + orderId));
    }

    /**
     * Validate admin permission - O(1)
     */
    private void validateAdminPermission(Order order, String adminUserId) {
        if (adminUserId != null && order.getAdminId() != null && !order.getAdminId().equals(adminUserId)) {
            log.warn("Admin {} tried to update order {} owned by admin {}", adminUserId, order.getId(), order.getAdminId());
            throw new UnauthorizedException("You are not authorized to update this order.");
        }
    }

    /**
     * Validate status transition - O(1)
     */
    private void validateStatusTransition(String currentStatus, String newStatus) {
        List<String> validTransitions = getValidTransitions(currentStatus);
        if (!validTransitions.contains(newStatus.toLowerCase())) {
            String errorMsg = String.format("Invalid status transition from %s to %s. Allowed transitions: %s", 
                    currentStatus, newStatus, validTransitions);
            log.error(errorMsg);
            throw new IllegalStateException(errorMsg);
        }
    }

    /**
     * Get valid transitions with caching - O(1)
     */
    private List<String> getValidTransitions(String currentStatus) {
        if (currentStatus == null) {
            return List.of("pending", "confirmed", "processing");
        }
        
        // Check cache first
        String key = currentStatus.toLowerCase();
        List<String> cached = transitionCache.get(key);
        if (cached != null) {
            return cached;
        }
        
        List<String> transitions;
        switch (key) {
            case "pending":
                transitions = List.of("confirmed", "processing", "cancelled");
                break;
            case "confirmed":
                transitions = List.of("processing", "shipped", "cancelled");
                break;
            case "processing":
                transitions = List.of("shipped", "cancelled");
                break;
            case "shipped":
                transitions = List.of("delivered", "cancelled");
                break;
            case "delivered":
            case "cancelled":
                transitions = List.of();
                break;
            default:
                transitions = List.of("pending", "confirmed", "processing", "shipped", "delivered", "cancelled");
                break;
        }
        
        // Cache the result
        transitionCache.put(key, transitions);
        return transitions;
    }

    /**
     * Check if order can be cancelled - O(1)
     */
    private boolean canCancelOrder(Order order) {
        if (order == null || order.getStatus() == null) {
            return false;
        }
        String status = order.getStatus().toLowerCase();
        return "pending".equals(status) || 
               "confirmed".equals(status) || 
               "processing".equals(status) || 
               "shipped".equals(status);
    }

    /**
     * Restore stock - O(n)
     */
    private void restoreStock(Order order) {
        if (order.getOrderItems() == null || order.getOrderItems().isEmpty()) {
            return;
        }
        
        for (OrderItem item : order.getOrderItems()) {
            try {
                Product product = getProductWithCache(item.getProductId());
                if (product != null) {
                    int newStock = product.getStockQuantity() + item.getQuantity();
                    product.setStockQuantity(newStock);
                    productRepository.save(product);
                }
            } catch (Exception e) {
                log.error("Error restoring stock for product: {}", item.getProductId(), e);
            }
        }
    }

    /**
     * Get product with cache - O(1)
     */
    private Product getProductWithCache(String productId) {
        Product cached = getCachedProduct(productId);
        if (cached != null) {
            return cached;
        }
        
        Product product = productRepository.findById(productId).orElse(null);
        if (product != null) {
            cacheProduct(product);
        }
        return product;
    }

    /**
     * Cache product - O(1)
     */
    private void cacheProduct(Product product) {
        productCache.put(product.getId(), product);
        cacheTimestamp.put(product.getId(), System.currentTimeMillis());
    }

    /**
     * Get cached product - O(1)
     */
    private Product getCachedProduct(String productId) {
        Long timestamp = cacheTimestamp.get(productId);
        if (timestamp != null && System.currentTimeMillis() - timestamp < CACHE_EXPIRY_MS) {
            return productCache.get(productId);
        }
        return null;
    }

    /**
     * Clear order cache - O(1)
     */
    private void clearOrderCache(String orderId) {
        // Spring cache eviction is handled by @CacheEvict annotations
        log.debug("Order cache cleared for: {}", orderId);
    }

    // ==================== Email and Notification Methods ====================

    private void sendStatusUpdateEmail(Order order, User user, String oldStatus, String newStatus) {
        switch (newStatus.toLowerCase()) {
            case "confirmed":
                emailService.sendOrderStatusUpdateEmail(order, user, oldStatus, newStatus);
                break;
            case "processing":
                emailService.sendOrderStatusUpdateEmail(order, user, oldStatus, newStatus);
                break;
            case "shipped":
                emailService.sendOrderShippedEmail(order, user);
                break;
            case "delivered":
                emailService.sendOrderDeliveredEmail(order, user);
                break;
            case "cancelled":
                emailService.sendOrderCancelledEmail(order, user);
                break;
            default:
                emailService.sendOrderStatusUpdateEmail(order, user, oldStatus, newStatus);
                break;
        }
    }

    private void createNotificationForStatusChange(Order order, User user, String oldStatus, String newStatus) {
        switch (newStatus.toLowerCase()) {
            case "confirmed":
                notificationService.createOrderConfirmationNotification(order, user);
                break;
            case "processing":
                notificationService.createOrderStatusNotification(order, user, oldStatus, newStatus);
                break;
            case "shipped":
                notificationService.createOrderShippedNotification(order, user);
                break;
            case "delivered":
                notificationService.createOrderDeliveredNotification(order, user);
                break;
            case "cancelled":
                notificationService.createOrderCancelledNotification(order, user);
                break;
            default:
                notificationService.createOrderStatusNotification(order, user, oldStatus, newStatus);
                break;
        }
    }

    // ==================== Inner Class for Calculation Results ====================

    private static class OrderCalculationResult {
        final BigDecimal subtotal;
        final BigDecimal discount;
        final BigDecimal shippingCharge;
        final BigDecimal tax;
        final BigDecimal total;
        final String adminId;

        OrderCalculationResult(BigDecimal subtotal, BigDecimal discount, BigDecimal shippingCharge, 
                              BigDecimal tax, BigDecimal total, String adminId) {
            this.subtotal = subtotal;
            this.discount = discount;
            this.shippingCharge = shippingCharge;
            this.tax = tax;
            this.total = total;
            this.adminId = adminId;
        }
    }
}