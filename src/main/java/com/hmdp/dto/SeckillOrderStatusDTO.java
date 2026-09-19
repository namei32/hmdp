package com.hmdp.dto;

public record SeckillOrderStatusDTO(
        @com.fasterxml.jackson.annotation.JsonFormat(shape = com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING) Long orderId,
        String status,
        String description,
        String reason) {
}
