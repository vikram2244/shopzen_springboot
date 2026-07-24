// src/main/java/com/shopzen/ecommerce_api/entity/Notification.java
package com.shopzen.ecommerce_api.entity;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.UuidGenerator;

import java.time.LocalDateTime;
import java.util.UUID;

@Entity
@Table(name = "notifications")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@EqualsAndHashCode(callSuper = true)
public class Notification extends BaseEntity {

    @Id
    @GeneratedValue
    @UuidGenerator
    @Column(columnDefinition = "CHAR(36)", updatable = false, nullable = false)
    private String id;

    @Column(name = "user_id", nullable = false, columnDefinition = "CHAR(36)")
    private String userId;

    @Column(name = "order_id", columnDefinition = "CHAR(36)")
    private String orderId;

    @Column(name = "title", nullable = false, length = 255, columnDefinition = "VARCHAR(255) CHARACTER SET utf8mb4")
    private String title;

    @Column(name = "message", nullable = false, columnDefinition = "TEXT CHARACTER SET utf8mb4")
    private String message;

    @Column(name = "type", nullable = false, length = 50, columnDefinition = "VARCHAR(50) CHARACTER SET utf8mb4")
    private String type;

    @Column(name = "is_read", nullable = false)
    @Builder.Default
    private Boolean isRead = false;

    @Column(name = "link", length = 500, columnDefinition = "VARCHAR(500) CHARACTER SET utf8mb4")
    private String link;

    @Column(name = "read_at")
    private LocalDateTime readAt;

    @PrePersist
    protected void onCreate() {
        if (id == null || id.isEmpty()) {
            id = UUID.randomUUID().toString();
        }
    }
}