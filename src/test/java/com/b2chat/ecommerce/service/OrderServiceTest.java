package com.b2chat.ecommerce.service;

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
import com.b2chat.ecommerce.service.impl.OrderServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.BDDMockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("OrderService Unit Tests")
class OrderServiceTest {

    @Mock OrderRepository     orderRepository;
    @Mock UserRepository      userRepository;
    @Mock ProductRepository   productRepository;
    @Mock NotificationService notificationService;

    @InjectMocks OrderServiceImpl orderService;

    private User        user;
    private Product     product;
    private CreateOrderRequest orderRequest;

    @BeforeEach
    void setUp() {
        user = User.builder().id(1L).name("Alice").email("alice@x.com")
                .address("NY").password("p").role(User.Role.USER).build();

        product = Product.builder().id(10L).name("Widget")
                .price(new BigDecimal("29.99")).stockQuantity(50).build();

        CreateOrderRequest.OrderItemRequest itemReq = new CreateOrderRequest.OrderItemRequest();
        itemReq.setProductId(10L);
        itemReq.setQuantity(2);

        orderRequest = new CreateOrderRequest();
        orderRequest.setUserId(1L);
        orderRequest.setItems(List.of(itemReq));
    }

    @Test
    @DisplayName("placeOrder — happy path deducts stock and saves order")
    void placeOrder_success() {
        given(userRepository.findById(1L)).willReturn(Optional.of(user));
        given(productRepository.findAllByIdWithLock(List.of(10L))).willReturn(List.of(product));

        Order savedOrder = Order.builder().id(100L).user(user)
                .status(Order.OrderStatus.PENDING)
                .totalAmount(new BigDecimal("59.98"))
                .items(new ArrayList<>())
                .build();
        given(orderRepository.save(any(Order.class))).willReturn(savedOrder);

        OrderResponse response = orderService.placeOrder(orderRequest);

        assertThat(response.getId()).isEqualTo(100L);
        assertThat(product.getStockQuantity()).isEqualTo(48); // deducted 2
        then(notificationService).should().sendOrderReceivedNotification(any(Order.class));
    }

    @Test
    @DisplayName("placeOrder — throws InsufficientStockException when stock is low")
    void placeOrder_insufficientStock() {
        product.setStockQuantity(1); // only 1, but we request 2
        given(userRepository.findById(1L)).willReturn(Optional.of(user));
        given(productRepository.findAllByIdWithLock(List.of(10L))).willReturn(List.of(product));

        assertThatThrownBy(() -> orderService.placeOrder(orderRequest))
                .isInstanceOf(InsufficientStockException.class)
                .hasMessageContaining("Widget");

        then(orderRepository).should(never()).save(any());
    }

    @Test
    @DisplayName("placeOrder — throws ResourceNotFoundException for unknown user")
    void placeOrder_unknownUser() {
        given(userRepository.findById(1L)).willReturn(Optional.empty());

        assertThatThrownBy(() -> orderService.placeOrder(orderRequest))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    @DisplayName("updateOrderStatus — valid transition PENDING -> PROCESSING")
    void updateOrderStatus_validTransition() {
        Order order = Order.builder().id(1L).user(user)
                .status(Order.OrderStatus.PENDING).items(new ArrayList<>())
                .totalAmount(BigDecimal.TEN).build();

        given(orderRepository.findByIdWithLock(1L)).willReturn(Optional.of(order));
        given(orderRepository.save(any(Order.class))).willAnswer(inv -> inv.getArgument(0));

        UpdateOrderStatusRequest req = new UpdateOrderStatusRequest();
        req.setStatus(Order.OrderStatus.PROCESSING);

        OrderResponse response = orderService.updateOrderStatus(1L, req);

        assertThat(response.getStatus()).isEqualTo(Order.OrderStatus.PROCESSING);
    }

    @Test
    @DisplayName("updateOrderStatus — throws on invalid transition COMPLETED -> PENDING")
    void updateOrderStatus_invalidTransition() {
        Order order = Order.builder().id(1L).user(user)
                .status(Order.OrderStatus.COMPLETED).items(new ArrayList<>())
                .totalAmount(BigDecimal.TEN).build();

        given(orderRepository.findByIdWithLock(1L)).willReturn(Optional.of(order));

        UpdateOrderStatusRequest req = new UpdateOrderStatusRequest();
        req.setStatus(Order.OrderStatus.PENDING);

        assertThatThrownBy(() -> orderService.updateOrderStatus(1L, req))
                .isInstanceOf(InvalidOrderStatusTransitionException.class);
    }

    @Test
    @DisplayName("placeOrder — locks product IDs in ascending order to prevent deadlocks")
    void placeOrder_locksProductIdsInSortedOrder() {
        Product p2 = Product.builder().id(20L).name("Second")
                .price(new BigDecimal("10.00")).stockQuantity(5).build();
        Product p1 = Product.builder().id(10L).name("First")
                .price(new BigDecimal("5.00")).stockQuantity(5).build();

        CreateOrderRequest.OrderItemRequest req2 = new CreateOrderRequest.OrderItemRequest();
        req2.setProductId(20L);
        req2.setQuantity(1);
        CreateOrderRequest.OrderItemRequest req1 = new CreateOrderRequest.OrderItemRequest();
        req1.setProductId(10L);
        req1.setQuantity(1);

        CreateOrderRequest multiReq = new CreateOrderRequest();
        multiReq.setUserId(1L);
        multiReq.setItems(List.of(req2, req1)); // unsorted request order

        given(userRepository.findById(1L)).willReturn(Optional.of(user));
        given(productRepository.findAllByIdWithLock(List.of(10L, 20L))).willReturn(List.of(p1, p2));
        given(orderRepository.save(any(Order.class))).willAnswer(inv -> {
            Order o = inv.getArgument(0);
            o.setId(200L);
            return o;
        });

        OrderResponse resp = orderService.placeOrder(multiReq);

        assertThat(resp.getId()).isEqualTo(200L);
        then(productRepository).should().findAllByIdWithLock(List.of(10L, 20L));
    }

    @Test
    @DisplayName("updateOrderStatus — restores product stock when transitioning to CANCELLED")
    void updateOrderStatus_cancelled_restoresStock() {
        product.setStockQuantity(45);
        Order order = Order.builder().id(1L).user(user)
                .status(Order.OrderStatus.PENDING)
                .totalAmount(new BigDecimal("89.97"))
                .items(new ArrayList<>())
                .build();
        order.getItems().add(OrderItem.builder()
                .id(1L).order(order).product(product).quantity(3)
                .unitPrice(product.getPrice()).build());

        given(orderRepository.findByIdWithLock(1L)).willReturn(Optional.of(order));
        given(productRepository.findAllByIdWithLock(List.of(10L))).willReturn(List.of(product));
        given(orderRepository.save(any(Order.class))).willAnswer(inv -> inv.getArgument(0));

        UpdateOrderStatusRequest req = new UpdateOrderStatusRequest();
        req.setStatus(Order.OrderStatus.CANCELLED);

        OrderResponse response = orderService.updateOrderStatus(1L, req);

        assertThat(response.getStatus()).isEqualTo(Order.OrderStatus.CANCELLED);
        assertThat(product.getStockQuantity()).isEqualTo(48); // restored 3
    }

    @Test
    @DisplayName("getOrdersByUser — batches item fetch without N+1 queries and preserves page order")
    void getOrdersByUser_batchFetchPreservesOrder() {
        Pageable pageable = PageRequest.of(0, 2);
        Order o2 = Order.builder().id(2L).user(user).status(Order.OrderStatus.PENDING)
                .totalAmount(BigDecimal.TEN).items(new ArrayList<>()).build();
        Order o1 = Order.builder().id(1L).user(user).status(Order.OrderStatus.COMPLETED)
                .totalAmount(BigDecimal.ONE).items(new ArrayList<>()).build();

        given(userRepository.existsById(1L)).willReturn(true);
        given(orderRepository.findIdsByUserId(1L, pageable))
                .willReturn(new PageImpl<>(List.of(2L, 1L), pageable, 2));
        // Returned in arbitrary DB order [o1, o2]
        given(orderRepository.findAllByIdInWithItems(List.of(2L, 1L)))
                .willReturn(List.of(o1, o2));

        Page<OrderResponse> page = orderService.getOrdersByUser(1L, pageable);

        assertThat(page.getTotalElements()).isEqualTo(2);
        assertThat(page.getContent()).extracting(OrderResponse::getId).containsExactly(2L, 1L);
        then(orderRepository).should(never()).findByIdWithItems(anyLong());
    }

    @Test
    @DisplayName("getOrdersByUser — returns empty page without batch query when user has no orders")
    void getOrdersByUser_emptyPage() {
        Pageable pageable = PageRequest.of(0, 10);
        given(userRepository.existsById(1L)).willReturn(true);
        given(orderRepository.findIdsByUserId(1L, pageable)).willReturn(Page.empty(pageable));

        Page<OrderResponse> page = orderService.getOrdersByUser(1L, pageable);

        assertThat(page).isEmpty();
        then(orderRepository).should(never()).findAllByIdInWithItems(anyList());
    }

    @Test
    @DisplayName("placeOrder — merges duplicate product line items before locking and deducting stock")
    void placeOrder_mergesDuplicateProductLines() {
        CreateOrderRequest.OrderItemRequest line1 = new CreateOrderRequest.OrderItemRequest();
        line1.setProductId(10L);
        line1.setQuantity(2);
        CreateOrderRequest.OrderItemRequest line2 = new CreateOrderRequest.OrderItemRequest();
        line2.setProductId(10L);
        line2.setQuantity(3);

        CreateOrderRequest dupReq = new CreateOrderRequest();
        dupReq.setUserId(1L);
        dupReq.setItems(List.of(line1, line2));

        given(userRepository.findById(1L)).willReturn(Optional.of(user));
        given(productRepository.findAllByIdWithLock(List.of(10L))).willReturn(List.of(product));
        given(orderRepository.save(any(Order.class))).willAnswer(inv -> {
            Order o = inv.getArgument(0);
            o.setId(300L);
            return o;
        });

        OrderResponse resp = orderService.placeOrder(dupReq);

        assertThat(resp.getItems()).hasSize(1);
        assertThat(resp.getItems().get(0).getQuantity()).isEqualTo(5);
        assertThat(product.getStockQuantity()).isEqualTo(45);
    }

    @Test
    @DisplayName("placeOrder — replays existing order when Idempotency-Key and payload match")
    void placeOrder_idempotentReplay() {
        given(userRepository.findById(1L)).willReturn(Optional.of(user));
        given(productRepository.findAllByIdWithLock(List.of(10L))).willReturn(List.of(product));
        given(orderRepository.findByIdempotencyKeyWithItems("idem-key-1"))
                .willReturn(Optional.empty());

        Order[] stored = new Order[1];
        given(orderRepository.saveAndFlush(any(Order.class))).willAnswer(inv -> {
            Order o = inv.getArgument(0);
            o.setId(400L);
            stored[0] = o;
            return o;
        });

        OrderService.OrderPlacementResult first = orderService.placeOrder(orderRequest, "idem-key-1");
        assertThat(first.replayed()).isFalse();
        assertThat(first.order().getId()).isEqualTo(400L);
        assertThat(product.getStockQuantity()).isEqualTo(48);

        given(orderRepository.findByIdempotencyKeyWithItems("idem-key-1"))
                .willReturn(Optional.of(stored[0]));

        OrderService.OrderPlacementResult second = orderService.placeOrder(orderRequest, "idem-key-1");
        assertThat(second.replayed()).isTrue();
        assertThat(second.order().getId()).isEqualTo(400L);
        assertThat(product.getStockQuantity()).isEqualTo(48); // unchanged on replay
        then(notificationService).should(times(1)).sendOrderReceivedNotification(any(Order.class));
    }

    @Test
    @DisplayName("placeOrder — throws IdempotencyConflictException when Idempotency-Key reused with different payload")
    void placeOrder_idempotentConflict() {
        given(userRepository.findById(1L)).willReturn(Optional.of(user));
        given(productRepository.findAllByIdWithLock(List.of(10L))).willReturn(List.of(product));
        given(orderRepository.findByIdempotencyKeyWithItems("idem-key-2"))
                .willReturn(Optional.empty());

        Order[] stored = new Order[1];
        given(orderRepository.saveAndFlush(any(Order.class))).willAnswer(inv -> {
            Order o = inv.getArgument(0);
            o.setId(401L);
            stored[0] = o;
            return o;
        });

        orderService.placeOrder(orderRequest, "idem-key-2");

        CreateOrderRequest.OrderItemRequest modifiedItem = new CreateOrderRequest.OrderItemRequest();
        modifiedItem.setProductId(10L);
        modifiedItem.setQuantity(9);
        CreateOrderRequest modifiedReq = new CreateOrderRequest();
        modifiedReq.setUserId(1L);
        modifiedReq.setItems(List.of(modifiedItem));

        given(orderRepository.findByIdempotencyKeyWithItems("idem-key-2"))
                .willReturn(Optional.of(stored[0]));

        assertThatThrownBy(() -> orderService.placeOrder(modifiedReq, "idem-key-2"))
                .isInstanceOf(IdempotencyConflictException.class);
    }

    @Test
    @DisplayName("searchOrders — validates bounds and hydrates paged results without N+1")
    @SuppressWarnings("unchecked")
    void searchOrders_validatesAndHydrates() {
        Pageable pageable = PageRequest.of(0, 10);

        assertThatThrownBy(() -> orderService.searchOrders(null, null, new BigDecimal("-1"), null, pageable))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> orderService.searchOrders(null, null, new BigDecimal("100"), new BigDecimal("50"), pageable))
                .isInstanceOf(IllegalArgumentException.class);

        Order o1 = Order.builder().id(11L).user(user).status(Order.OrderStatus.COMPLETED)
                .totalAmount(new BigDecimal("99.00")).items(new ArrayList<>()).build();
        given(orderRepository.findAll(any(Specification.class), eq(pageable)))
                .willReturn(new PageImpl<>(List.of(o1), pageable, 1));
        given(orderRepository.findAllByIdInWithItems(List.of(11L))).willReturn(List.of(o1));

        Page<OrderResponse> page = orderService.searchOrders(1L, Order.OrderStatus.COMPLETED,
                new BigDecimal("50.00"), new BigDecimal("150.00"), pageable);

        assertThat(page.getTotalElements()).isEqualTo(1);
        assertThat(page.getContent().get(0).getId()).isEqualTo(11L);
    }

    @Test
    @DisplayName("getOrderSummary — aggregates status counts and active revenue")
    void getOrderSummary_returnsAggregates() {
        given(orderRepository.countByStatus(Order.OrderStatus.PENDING)).willReturn(2L);
        given(orderRepository.countByStatus(Order.OrderStatus.PROCESSING)).willReturn(1L);
        given(orderRepository.countByStatus(Order.OrderStatus.COMPLETED)).willReturn(3L);
        given(orderRepository.countByStatus(Order.OrderStatus.CANCELLED)).willReturn(1L);
        given(orderRepository.sumTotalAmountByStatusNot(Order.OrderStatus.CANCELLED))
                .willReturn(new BigDecimal("750.50"));

        OrderSummaryResponse summary = orderService.getOrderSummary();

        assertThat(summary.getTotalOrders()).isEqualTo(7L);
        assertThat(summary.getPendingOrders()).isEqualTo(2L);
        assertThat(summary.getProcessingOrders()).isEqualTo(1L);
        assertThat(summary.getCompletedOrders()).isEqualTo(3L);
        assertThat(summary.getCancelledOrders()).isEqualTo(1L);
        assertThat(summary.getActiveRevenue()).isEqualByComparingTo("750.50");
    }
}
