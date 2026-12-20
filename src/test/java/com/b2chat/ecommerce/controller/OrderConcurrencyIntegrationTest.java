package com.b2chat.ecommerce.controller;

import com.b2chat.ecommerce.dto.request.CreateOrderRequest;
import com.b2chat.ecommerce.dto.request.UpdateOrderStatusRequest;
import com.b2chat.ecommerce.entity.Order;
import com.b2chat.ecommerce.entity.Product;
import com.b2chat.ecommerce.entity.User;
import com.b2chat.ecommerce.repository.OrderRepository;
import com.b2chat.ecommerce.repository.ProductRepository;
import com.b2chat.ecommerce.repository.UserRepository;
import com.b2chat.ecommerce.service.NotificationService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.cache.CacheManager;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DisplayName("Order Concurrency & Idempotency Integration Tests")
class OrderConcurrencyIntegrationTest {

    @Autowired MockMvc           mockMvc;
    @Autowired ObjectMapper      objectMapper;
    @Autowired OrderRepository   orderRepository;
    @Autowired ProductRepository productRepository;
    @Autowired UserRepository    userRepository;
    @Autowired CacheManager      cacheManager;

    @MockBean NotificationService notificationService;

    private User    savedUser;
    private Product scarceProduct;

    @BeforeEach
    void setUp() {
        orderRepository.deleteAll();
        productRepository.deleteAll();
        userRepository.deleteAll();

        savedUser = userRepository.save(User.builder()
                .name("David")
                .email("david-concurrency@example.com")
                .address("Bogota")
                .password("encoded-pass")
                .role(User.Role.USER)
                .build());

        scarceProduct = productRepository.save(Product.builder()
                .name("Limited GPU")
                .description("Founders Edition")
                .price(new BigDecimal("999.00"))
                .stockQuantity(5)
                .build());
    }

    @Test
    @WithMockUser
    @DisplayName("Idempotency-Key replays identical order without deducting stock twice and rejects payload mismatch with 409")
    void idempotencyKey_replaysSafelyAndRejectsMismatch() throws Exception {
        CreateOrderRequest.OrderItemRequest item = new CreateOrderRequest.OrderItemRequest();
        item.setProductId(scarceProduct.getId());
        item.setQuantity(2);

        CreateOrderRequest req = new CreateOrderRequest();
        req.setUserId(savedUser.getId());
        req.setItems(List.of(item));

        // Prime product cache first to verify inventory mutation evicts stale cached stock
        mockMvc.perform(get("/api/v1/products/{id}", scarceProduct.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.stockQuantity").value(5));

        MvcResult first = mockMvc.perform(post("/api/v1/orders")
                        .header("Idempotency-Key", "checkout-retry-001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotency-Replayed", "false"))
                .andReturn();

        long orderId = objectMapper.readTree(first.getResponse().getContentAsString())
                .path("data").path("id").asLong();

        // Retry with same Idempotency-Key -> 200 OK with Idempotency-Replayed: true
        mockMvc.perform(post("/api/v1/orders")
                        .header("Idempotency-Key", "checkout-retry-001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isOk())
                .andExpect(header().string("Idempotency-Replayed", "true"))
                .andExpect(jsonPath("$.data.id").value(orderId));

        // Stock deducted only once (5 - 2 = 3) and product cache reflects fresh stock
        assertThat(productRepository.findById(scarceProduct.getId()).orElseThrow().getStockQuantity()).isEqualTo(3);
        mockMvc.perform(get("/api/v1/products/{id}", scarceProduct.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.stockQuantity").value(3));

        // Same key with modified quantity -> 409 Conflict
        item.setQuantity(1);
        mockMvc.perform(post("/api/v1/orders")
                        .header("Idempotency-Key", "checkout-retry-001")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isConflict());
    }

    @Test
    @DisplayName("Concurrent orders competing for scarce stock never oversell under pessimistic write locks")
    void concurrentOrders_preventOversell() throws Exception {
        int threads = 8; // 8 threads each requesting 1 unit, only 5 units available
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);

        AtomicInteger createdCount = new AtomicInteger();
        AtomicInteger rejectedCount = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();

        CreateOrderRequest.OrderItemRequest item = new CreateOrderRequest.OrderItemRequest();
        item.setProductId(scarceProduct.getId());
        item.setQuantity(1);
        CreateOrderRequest req = new CreateOrderRequest();
        req.setUserId(savedUser.getId());
        req.setItems(List.of(item));
        String payload = objectMapper.writeValueAsString(req);

        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                start.await();
                int status = mockMvc.perform(post("/api/v1/orders")
                                .with(user("david-concurrency@example.com"))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(payload))
                        .andReturn()
                        .getResponse()
                        .getStatus();
                if (status == 201) {
                    createdCount.incrementAndGet();
                } else if (status == 422) {
                    rejectedCount.incrementAndGet();
                }
                return null;
            }));
        }

        ready.await();
        start.countDown();
        for (Future<?> f : futures) {
            f.get(15, TimeUnit.SECONDS);
        }
        pool.shutdown();

        assertThat(createdCount.get()).isEqualTo(5);
        assertThat(rejectedCount.get()).isEqualTo(3);
        assertThat(productRepository.findById(scarceProduct.getId()).orElseThrow().getStockQuantity()).isZero();
        assertThat(orderRepository.count()).isEqualTo(5);
    }

    @Test
    @DisplayName("Concurrent retries sharing an Idempotency-Key persist exactly one order")
    void concurrentIdempotentRetries_persistSingleOrder() throws Exception {
        int threads = 6;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);

        Set<Long> returnedOrderIds = ConcurrentHashMap.newKeySet();
        List<Future<?>> futures = new ArrayList<>();

        CreateOrderRequest.OrderItemRequest item = new CreateOrderRequest.OrderItemRequest();
        item.setProductId(scarceProduct.getId());
        item.setQuantity(2);
        CreateOrderRequest req = new CreateOrderRequest();
        req.setUserId(savedUser.getId());
        req.setItems(List.of(item));
        String payload = objectMapper.writeValueAsString(req);

        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                start.await();
                MvcResult res = mockMvc.perform(post("/api/v1/orders")
                                .with(user("david-concurrency@example.com"))
                                .header("Idempotency-Key", "race-idem-999")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(payload))
                        .andReturn();
                int status = res.getResponse().getStatus();
                assertThat(status).isIn(200, 201);
                JsonNode json = objectMapper.readTree(res.getResponse().getContentAsString());
                returnedOrderIds.add(json.path("data").path("id").asLong());
                return null;
            }));
        }

        ready.await();
        start.countDown();
        for (Future<?> f : futures) {
            f.get(15, TimeUnit.SECONDS);
        }
        pool.shutdown();

        assertThat(returnedOrderIds).hasSize(1);
        assertThat(orderRepository.count()).isEqualTo(1);
        assertThat(productRepository.findById(scarceProduct.getId()).orElseThrow().getStockQuantity()).isEqualTo(3);
    }

    @Test
    @DisplayName("Concurrent cancellations on the same order restore stock exactly once under order lock")
    void concurrentOrderCancellation_restoresStockExactlyOnce() throws Exception {
        CreateOrderRequest.OrderItemRequest item = new CreateOrderRequest.OrderItemRequest();
        item.setProductId(scarceProduct.getId());
        item.setQuantity(3);
        CreateOrderRequest req = new CreateOrderRequest();
        req.setUserId(savedUser.getId());
        req.setItems(List.of(item));

        MvcResult created = mockMvc.perform(post("/api/v1/orders")
                        .with(user("david-concurrency@example.com"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isCreated())
                .andReturn();

        long orderId = objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("id").asLong();
        assertThat(productRepository.findById(scarceProduct.getId()).orElseThrow().getStockQuantity()).isEqualTo(2);

        UpdateOrderStatusRequest cancelReq = new UpdateOrderStatusRequest();
        cancelReq.setStatus(Order.OrderStatus.CANCELLED);
        String cancelPayload = objectMapper.writeValueAsString(cancelReq);

        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();

        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                start.await();
                int status = mockMvc.perform(put("/api/v1/orders/{id}/status", orderId)
                                .with(user("david-concurrency@example.com"))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(cancelPayload))
                        .andReturn()
                        .getResponse()
                        .getStatus();
                if (status == 200) {
                    succeeded.incrementAndGet();
                } else if (status == 400 || status == 409) {
                    rejected.incrementAndGet();
                }
                return null;
            }));
        }

        ready.await();
        start.countDown();
        for (Future<?> f : futures) {
            f.get(15, TimeUnit.SECONDS);
        }
        pool.shutdown();

        assertThat(succeeded.get()).isEqualTo(1);
        assertThat(rejected.get()).isEqualTo(threads - 1);
        assertThat(productRepository.findById(scarceProduct.getId()).orElseThrow().getStockQuantity()).isEqualTo(5);
    }
}
