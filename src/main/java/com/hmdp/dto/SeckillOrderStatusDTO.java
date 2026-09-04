package com.hmdp.dto;

public record SeckillOrderStatusDTO(
        Long orderId,
        String status,
        String description,
        String reason) {
}
