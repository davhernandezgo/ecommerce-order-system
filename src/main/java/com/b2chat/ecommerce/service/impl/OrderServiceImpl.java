package com.b2chat.ecommerce.service.impl;

import com.b2chat.ecommerce.dto.request.CreateOrderRequest;
import com.b2chat.ecommerce.dto.request.UpdateOrderStatusRequest;
import com.b2chat.ecommerce.dto.response.OrderResponse;
import com.b2chat.ecommerce.dto.response.OrderSummaryResponse;
import com.b2chat.ecommerce.entity.Order;
import com.b2chat.ecommerce.entity.OrderItem;
import com.b2chat.ecommerce.entity.Product;
import com.b2chat.ecommerce.entity.User;
import com.b2chat.ecommerce.exception.IdempotencyConflictException;
import com.b2chat.ecommerce.exception.InsufficientStockException;
import com.b2chat.ecommerce.exception.InvalidOrderStatusTransitionException;
import com.b2chat.ecommerce.exception.ResourceNotFoundException;
import com.b2chat.ecommerce.repository.OrderRepository;
import com.b2chat.ecommerce.repository.ProductRepository;
import com.b2chat.ecommerce.repository.UserRepository;
import com.b2chat.ecommerce.service.NotificationService;
import com.b2chat.ecommerce.service.OrderService;
import jakarta.persistence.criteria.Predicate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Caching;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Business logic for order placement and lifecycle management.
 *
 * Stock deduction is protected with deterministic sorted pessimistic write locks to prevent
 * over-selling and lock-order deadlocks under concurrent load. Optional Idempotency-Key
 * support prevents duplicate orders across client retries.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrderServiceImpl implements OrderService {

    private final OrderRepository     orderRepository;
    private final UserRepository      userRepository;
    private final ProductRepository   productRepository;
    private final NotificationService notificationService;

    // ---------------------------------------------------------------------------
    // Allowed status transitions
    // ---------------------------------------------------------------------------
    private static final Map<Order.OrderStatus, Set<Order.OrderStatus>> ALLOWED_TRANSITIONS = Map.of(
            Order.OrderStatus.PENDING,    Set.of(Order.OrderStatus.PROCESSING, Order.OrderStatus.CANCELLED),
            Order.OrderStatus.PROCESSING, Set.of(Order.OrderStatus.COMPLETED,  Order.OrderStatus.CANCELLED),
            Order.OrderStatus.COMPLETED,  Set.of(),
            Order.OrderStatus.CANCELLED,  Set.of()
    );

    @Override
    @Transactional
    @Caching(evict = {
            @CacheEvict(value = "products", allEntries = true),
            @CacheEvict(value = "productList", allEntries = true)
    })
    public OrderResponse placeOrder(CreateOrderRequest request) {
        return executePlaceOrder(request, null).order();
    }

    @Override
    @Transactional
    @Caching(evict = {
            @CacheEvict(value = "products", allEntries = true),
            @CacheEvict(value = "productList", allEntries = true)
    })
    public OrderPlacementResult placeOrder(CreateOrderRequest request, String idempotencyKey) {
        return executePlaceOrder(request, idempotencyKey);
    }

    @Override
    @Transactional(readOnly = true)
    public OrderResponse resolveIdempotentReplay(String idempotencyKey, CreateOrderRequest request) {
        String normalizedKey = normalizeKey(idempotencyKey);
        if (normalizedKey == null) {
            throw new IllegalArgumentException("Idempotency-Key must not be blank");
        }
        Map<Long, Integer> mergedQuantities = mergeQuantitiesSorted(request);
        String fingerprint = computeFingerprint(request.getUserId(), mergedQuantities);

        Order existing = orderRepository.findByIdempotencyKeyWithItems(normalizedKey)
                .orElseThrow(() -> new ResourceNotFoundException("Order with Idempotency-Key " + normalizedKey + " not found"));

        if (!Objects.equals(existing.getRequestFingerprint(), fingerprint)) {
            throw new IdempotencyConflictException(
                    "Idempotency-Key '" + normalizedKey + "' was already used with a different order payload");
        }
        return OrderResponse.from(existing);
    }

    private OrderPlacementResult executePlaceOrder(CreateOrderRequest request, String idempotencyKey) {
        String normalizedKey = normalizeKey(idempotencyKey);
        Map<Long, Integer> mergedQuantities = mergeQuantitiesSorted(request);
        String fingerprint = normalizedKey != null ? computeFingerprint(request.getUserId(), mergedQuantities) : null;

        if (normalizedKey != null) {
            Optional<Order> existingOpt = orderRepository.findByIdempotencyKeyWithItems(normalizedKey);
            if (existingOpt.isPresent()) {
                Order existing = existingOpt.get();
                if (!Objects.equals(existing.getRequestFingerprint(), fingerprint)) {
                    throw new IdempotencyConflictException(
                            "Idempotency-Key '" + normalizedKey + "' was already used with a different order payload");
                }
                log.info("Idempotent replay for key={}, returning existing order id={}", normalizedKey, existing.getId());
                return new OrderPlacementResult(OrderResponse.from(existing), true);
            }
        }

        // 1. Validate user
        User user = userRepository.findById(request.getUserId())
                .orElseThrow(() -> new ResourceNotFoundException("User", request.getUserId()));

        // 2. Acquire pessimistic locks in deterministic ascending product ID order
        List<Long> productIds = new ArrayList<>(mergedQuantities.keySet());
        List<Product> lockedProducts = productRepository.findAllByIdWithLock(productIds);

        if (lockedProducts.size() != productIds.size()) {
            Set<Long> foundIds = lockedProducts.stream().map(Product::getId).collect(Collectors.toSet());
            productIds.stream()
                    .filter(id -> !foundIds.contains(id))
                    .findFirst()
                    .ifPresent(id -> { throw new ResourceNotFoundException("Product", id); });
        }

        Map<Long, Product> productMap = lockedProducts.stream()
                .collect(Collectors.toMap(Product::getId, Function.identity()));

        // 3. Build order
        Order order = Order.builder()
                .user(user)
                .status(Order.OrderStatus.PENDING)
                .idempotencyKey(normalizedKey)
                .requestFingerprint(fingerprint)
                .items(new ArrayList<>())
                .build();

        BigDecimal total = BigDecimal.ZERO;

        for (Map.Entry<Long, Integer> entry : mergedQuantities.entrySet()) {
            Product product = productMap.get(entry.getKey());
            int requestedQty = entry.getValue();

            // 4. Validate stock
            if (product.getStockQuantity() < requestedQty) {
                throw new InsufficientStockException(
                        product.getName(), requestedQty, product.getStockQuantity());
            }

            // 5. Deduct stock
            product.setStockQuantity(product.getStockQuantity() - requestedQty);

            // 6. Build order item (price snapshot at order time)
            OrderItem item = OrderItem.builder()
                    .order(order)
                    .product(product)
                    .quantity(requestedQty)
                    .unitPrice(product.getPrice())
                    .build();

            order.getItems().add(item);
            total = total.add(item.getSubtotal());
        }

        order.setTotalAmount(total);

        // 7. Persist (flush immediately when idempotencyKey is set so unique-constraint races surface cleanly)
        Order saved = normalizedKey != null
                ? orderRepository.saveAndFlush(order)
                : orderRepository.save(order);
        log.info("Order placed: id={}, userId={}, total={}", saved.getId(), user.getId(), total);

        // 8. Async notification on reception
        notificationService.sendOrderReceivedNotification(saved);

        return new OrderPlacementResult(OrderResponse.from(saved), false);
    }

    @Override
    @Transactional(readOnly = true)
    public OrderResponse getOrderById(Long id) {
        Order order = orderRepository.findByIdWithItems(id)
                .orElseThrow(() -> new ResourceNotFoundException("Order", id));
        return OrderResponse.from(order);
    }

    @Override
    @Transactional
    @Caching(evict = {
            @CacheEvict(value = "products", allEntries = true, condition = "#request.status.name() == 'CANCELLED'"),
            @CacheEvict(value = "productList", allEntries = true, condition = "#request.status.name() == 'CANCELLED'")
    })
    public OrderResponse updateOrderStatus(Long id, UpdateOrderStatusRequest request) {
        Order order = orderRepository.findByIdWithLock(id)
                .orElseThrow(() -> new ResourceNotFoundException("Order", id));

        Order.OrderStatus newStatus = request.getStatus();
        Order.OrderStatus current   = order.getStatus();

        Set<Order.OrderStatus> allowed = ALLOWED_TRANSITIONS.getOrDefault(current, Set.of());
        if (!allowed.contains(newStatus)) {
            throw new InvalidOrderStatusTransitionException(current.name(), newStatus.name());
        }

        if (newStatus == Order.OrderStatus.CANCELLED && order.getItems() != null && !order.getItems().isEmpty()) {
            restoreStockForCancelledOrder(order);
        }

        order.setStatus(newStatus);
        Order updated = orderRepository.save(order);
        log.info("Order {} status updated: {} -> {}", id, current, newStatus);

        if (newStatus == Order.OrderStatus.COMPLETED) {
            notificationService.sendOrderCompletedNotification(updated);
        }

        return OrderResponse.from(updated);
    }

    @Override
    @Transactional(readOnly = true)
    public Page<OrderResponse> getOrdersByUser(Long userId, Pageable pageable) {
        if (!userRepository.existsById(userId)) {
            throw new ResourceNotFoundException("User", userId);
        }

        Page<Long> idPage = orderRepository.findIdsByUserId(userId, pageable);
        if (idPage.isEmpty()) {
            return Page.empty(pageable);
        }

        Map<Long, Order> ordersById = orderRepository.findAllByIdInWithItems(idPage.getContent()).stream()
                .collect(Collectors.toMap(Order::getId, Function.identity()));

        List<OrderResponse> content = idPage.getContent().stream()
                .map(ordersById::get)
                .filter(Objects::nonNull)
                .map(OrderResponse::from)
                .collect(Collectors.toList());

        return new PageImpl<>(content, pageable, idPage.getTotalElements());
    }

    @Override
    @Transactional(readOnly = true)
    public Page<OrderResponse> searchOrders(Long userId,
                                            Order.OrderStatus status,
                                            BigDecimal minTotal,
                                            BigDecimal maxTotal,
                                            Pageable pageable) {
        if (minTotal != null && minTotal.compareTo(BigDecimal.ZERO) < 0) {
            throw new IllegalArgumentException("minTotal must not be negative");
        }
        if (maxTotal != null && maxTotal.compareTo(BigDecimal.ZERO) < 0) {
            throw new IllegalArgumentException("maxTotal must not be negative");
        }
        if (minTotal != null && maxTotal != null && minTotal.compareTo(maxTotal) > 0) {
            throw new IllegalArgumentException("minTotal cannot exceed maxTotal");
        }

        Specification<Order> spec = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            if (userId != null) {
                predicates.add(cb.equal(root.get("user").get("id"), userId));
            }
            if (status != null) {
                predicates.add(cb.equal(root.get("status"), status));
            }
            if (minTotal != null) {
                predicates.add(cb.greaterThanOrEqualTo(root.get("totalAmount"), minTotal));
            }
            if (maxTotal != null) {
                predicates.add(cb.lessThanOrEqualTo(root.get("totalAmount"), maxTotal));
            }
            return cb.and(predicates.toArray(Predicate[]::new));
        };

        Page<Order> orderPage = orderRepository.findAll(spec, pageable);
        if (orderPage.isEmpty()) {
            return Page.empty(pageable);
        }

        List<Long> ids = orderPage.getContent().stream()
                .map(Order::getId)
                .toList();

        Map<Long, Order> hydratedById = orderRepository.findAllByIdInWithItems(ids).stream()
                .collect(Collectors.toMap(Order::getId, Function.identity()));

        List<OrderResponse> content = ids.stream()
                .map(hydratedById::get)
                .filter(Objects::nonNull)
                .map(OrderResponse::from)
                .collect(Collectors.toList());

        return new PageImpl<>(content, pageable, orderPage.getTotalElements());
    }

    @Override
    @Transactional(readOnly = true)
    public OrderSummaryResponse getOrderSummary() {
        long pending = orderRepository.countByStatus(Order.OrderStatus.PENDING);
        long processing = orderRepository.countByStatus(Order.OrderStatus.PROCESSING);
        long completed = orderRepository.countByStatus(Order.OrderStatus.COMPLETED);
        long cancelled = orderRepository.countByStatus(Order.OrderStatus.CANCELLED);
        BigDecimal activeRevenue = orderRepository.sumTotalAmountByStatusNot(Order.OrderStatus.CANCELLED);

        return OrderSummaryResponse.builder()
                .totalOrders(pending + processing + completed + cancelled)
                .pendingOrders(pending)
                .processingOrders(processing)
                .completedOrders(completed)
                .cancelledOrders(cancelled)
                .activeRevenue(activeRevenue != null ? activeRevenue : BigDecimal.ZERO)
                .build();
    }

    private void restoreStockForCancelledOrder(Order order) {
        List<Long> productIds = order.getItems().stream()
                .map(item -> item.getProduct().getId())
                .distinct()
                .sorted()
                .collect(Collectors.toList());

        if (productIds.isEmpty()) {
            return;
        }

        Map<Long, Product> lockedProducts = productRepository.findAllByIdWithLock(productIds).stream()
                .collect(Collectors.toMap(Product::getId, Function.identity()));

        for (OrderItem item : order.getItems()) {
            Product product = lockedProducts.get(item.getProduct().getId());
            if (product != null) {
                product.setStockQuantity(product.getStockQuantity() + item.getQuantity());
            }
        }
        log.info("Restored stock for cancelled order {} ({} products)", order.getId(), lockedProducts.size());
    }

    private static Map<Long, Integer> mergeQuantitiesSorted(CreateOrderRequest request) {
        Map<Long, Integer> merged = new TreeMap<>();
        for (CreateOrderRequest.OrderItemRequest item : request.getItems()) {
            merged.merge(item.getProductId(), item.getQuantity(), Integer::sum);
        }
        return merged;
    }

    private static String normalizeKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return null;
        }
        return idempotencyKey.trim();
    }

    private static String computeFingerprint(Long userId, Map<Long, Integer> sortedQuantities) {
        StringBuilder canonical = new StringBuilder();
        canonical.append(userId).append('|');
        for (Map.Entry<Long, Integer> entry : sortedQuantities.entrySet()) {
            canonical.append(entry.getKey()).append(':').append(entry.getValue()).append(',');
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", e);
        }
    }
}
