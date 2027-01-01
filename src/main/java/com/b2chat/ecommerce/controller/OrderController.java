package com.b2chat.ecommerce.controller;

import com.b2chat.ecommerce.dto.request.CreateOrderRequest;
import com.b2chat.ecommerce.dto.request.UpdateOrderStatusRequest;
import com.b2chat.ecommerce.dto.response.ApiResponse;
import com.b2chat.ecommerce.dto.response.OrderResponse;
import com.b2chat.ecommerce.dto.response.OrderSummaryResponse;
import com.b2chat.ecommerce.entity.Order;
import com.b2chat.ecommerce.service.OrderService;
import com.b2chat.ecommerce.service.OrderService.OrderPlacementResult;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;

/**
 * REST controller for order lifecycle management.
 * All endpoints require authentication.
 */
@RestController
@RequestMapping("/api/v1/orders")
@RequiredArgsConstructor
@Tag(name = "Orders", description = "Order lifecycle management")
@SecurityRequirement(name = "bearerAuth")
public class OrderController {

    private static final String IDEMPOTENCY_REPLAYED_HEADER = "Idempotency-Replayed";

    private final OrderService orderService;

    @PostMapping
    @PreAuthorize("isAuthenticated()")
    @Operation(summary = "Place a new order (supports Idempotency-Key header for safe retries)")
    public ResponseEntity<ApiResponse<OrderResponse>> placeOrder(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody CreateOrderRequest request) {
        try {
            OrderPlacementResult result = orderService.placeOrder(request, idempotencyKey);
            if (result.replayed()) {
                return ResponseEntity.ok()
                        .header(IDEMPOTENCY_REPLAYED_HEADER, "true")
                        .body(ApiResponse.success("Order already processed (idempotent replay)", result.order()));
            }
            ResponseEntity.BodyBuilder builder = ResponseEntity.status(HttpStatus.CREATED);
            if (idempotencyKey != null && !idempotencyKey.isBlank()) {
                builder.header(IDEMPOTENCY_REPLAYED_HEADER, "false");
            }
            return builder.body(ApiResponse.success("Order placed successfully", result.order()));
        } catch (DataIntegrityViolationException ex) {
            if (idempotencyKey != null && !idempotencyKey.isBlank()) {
                OrderResponse replayed = orderService.resolveIdempotentReplay(idempotencyKey, request);
                return ResponseEntity.ok()
                        .header(IDEMPOTENCY_REPLAYED_HEADER, "true")
                        .body(ApiResponse.success("Order already processed (idempotent replay)", replayed));
            }
            throw ex;
        }
    }

    @GetMapping
    @PreAuthorize("isAuthenticated()")
    @Operation(summary = "Search and filter orders with pagination")
    public ResponseEntity<ApiResponse<Page<OrderResponse>>> searchOrders(
            @RequestParam(value = "userId", required = false) Long userId,
            @RequestParam(value = "status", required = false) Order.OrderStatus status,
            @RequestParam(value = "minTotal", required = false) BigDecimal minTotal,
            @RequestParam(value = "maxTotal", required = false) BigDecimal maxTotal,
            @PageableDefault(size = 20, sort = "createdAt", direction = Sort.Direction.DESC) Pageable pageable) {
        return ResponseEntity.ok(ApiResponse.success(
                orderService.searchOrders(userId, status, minTotal, maxTotal, pageable)));
    }

    @GetMapping("/summary")
    @PreAuthorize("isAuthenticated()")
    @Operation(summary = "Get aggregated order counts by status and active revenue")
    public ResponseEntity<ApiResponse<OrderSummaryResponse>> getOrderSummary() {
        return ResponseEntity.ok(ApiResponse.success(orderService.getOrderSummary()));
    }

    @GetMapping("/{id}")
    @PreAuthorize("isAuthenticated()")
    @Operation(summary = "Fetch order details by ID")
    public ResponseEntity<ApiResponse<OrderResponse>> getOrderById(@PathVariable Long id) {
        return ResponseEntity.ok(ApiResponse.success(orderService.getOrderById(id)));
    }

    @PutMapping("/{id}/status")
    @PreAuthorize("isAuthenticated()")
    @Operation(summary = "Update order status (triggers completion notification)")
    public ResponseEntity<ApiResponse<OrderResponse>> updateOrderStatus(
            @PathVariable Long id,
            @Valid @RequestBody UpdateOrderStatusRequest request) {
        OrderResponse updated = orderService.updateOrderStatus(id, request);
        return ResponseEntity.ok(ApiResponse.success("Order status updated successfully", updated));
    }
}
