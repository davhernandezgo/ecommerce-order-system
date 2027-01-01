package com.b2chat.ecommerce.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;

/**
 * Aggregated order lifecycle metrics and active revenue (excluding cancelled orders).
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class OrderSummaryResponse {

    private long totalOrders;
    private long pendingOrders;
    private long processingOrders;
    private long completedOrders;
    private long cancelledOrders;
    private BigDecimal activeRevenue;
}
