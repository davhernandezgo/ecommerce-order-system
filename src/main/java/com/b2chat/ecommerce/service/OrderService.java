package com.b2chat.ecommerce.service;

import com.b2chat.ecommerce.dto.request.CreateOrderRequest;
import com.b2chat.ecommerce.dto.request.UpdateOrderStatusRequest;
import com.b2chat.ecommerce.dto.response.OrderResponse;
import com.b2chat.ecommerce.dto.response.OrderSummaryResponse;
import com.b2chat.ecommerce.entity.Order;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.math.BigDecimal;

public interface OrderService {

    OrderResponse placeOrder(CreateOrderRequest request);

    OrderPlacementResult placeOrder(CreateOrderRequest request, String idempotencyKey);

    OrderResponse resolveIdempotentReplay(String idempotencyKey, CreateOrderRequest request);

    OrderResponse getOrderById(Long id);

    OrderResponse updateOrderStatus(Long id, UpdateOrderStatusRequest request);

    Page<OrderResponse> getOrdersByUser(Long userId, Pageable pageable);

    Page<OrderResponse> searchOrders(Long userId, Order.OrderStatus status, BigDecimal minTotal, BigDecimal maxTotal, Pageable pageable);

    OrderSummaryResponse getOrderSummary();

    record OrderPlacementResult(OrderResponse order, boolean replayed) {}
}
