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
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DisplayName("OrderController End-to-End Integration Tests")
class OrderControllerIntegrationTest {

    @Autowired MockMvc           mockMvc;
    @Autowired ObjectMapper      objectMapper;
    @Autowired OrderRepository   orderRepository;
    @Autowired ProductRepository productRepository;
    @Autowired UserRepository    userRepository;

    @MockBean NotificationService notificationService;

    private User    savedUser;
    private Product savedProductA;
    private Product savedProductB;

    @BeforeEach
    void setUp() {
        orderRepository.deleteAll();
        productRepository.deleteAll();
        userRepository.deleteAll();

        savedUser = userRepository.save(User.builder()
                .name("David")
                .email("david@example.com")
                .address("Bogota")
                .password("encoded-pass")
                .role(User.Role.USER)
                .build());

        savedProductA = productRepository.save(Product.builder()
                .name("Keyboard")
                .description("Mechanical")
                .price(new BigDecimal("100.00"))
                .stockQuantity(10)
                .build());

        savedProductB = productRepository.save(Product.builder()
                .name("Mouse")
                .description("Wireless")
                .price(new BigDecimal("50.00"))
                .stockQuantity(20)
                .build());
    }

    @Test
    @WithMockUser
    @DisplayName("Order lifecycle: place -> fetch -> paginated user orders -> cancel restores stock")
    void fullOrderLifecycle_persistsAndRestoresStockOnCancel() throws Exception {
        CreateOrderRequest.OrderItemRequest itemB = new CreateOrderRequest.OrderItemRequest();
        itemB.setProductId(savedProductB.getId());
        itemB.setQuantity(2);

        CreateOrderRequest.OrderItemRequest itemA = new CreateOrderRequest.OrderItemRequest();
        itemA.setProductId(savedProductA.getId());
        itemA.setQuantity(3);

        CreateOrderRequest req = new CreateOrderRequest();
        req.setUserId(savedUser.getId());
        req.setItems(List.of(itemB, itemA));

        // 1. Place order -> 201 Created, stock deducted
        MvcResult createResult = mockMvc.perform(post("/api/v1/orders")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.status").value("PENDING"))
                .andExpect(jsonPath("$.data.totalAmount").value(400.00))
                .andExpect(jsonPath("$.data.items.length()").value(2))
                .andReturn();

        JsonNode createdJson = objectMapper.readTree(createResult.getResponse().getContentAsString());
        long orderId = createdJson.path("data").path("id").asLong();

        assertThat(productRepository.findById(savedProductA.getId()).orElseThrow().getStockQuantity()).isEqualTo(7);
        assertThat(productRepository.findById(savedProductB.getId()).orElseThrow().getStockQuantity()).isEqualTo(18);

        // 2. Fetch order by ID
        mockMvc.perform(get("/api/v1/orders/{id}", orderId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(orderId))
                .andExpect(jsonPath("$.data.items.length()").value(2));

        // 3. Fetch paginated orders for user (verifies batch fetch works with open-in-view=false)
        mockMvc.perform(get("/api/v1/users/{id}/orders", savedUser.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalElements").value(1))
                .andExpect(jsonPath("$.data.content[0].items.length()").value(2));

        // 4. Cancel order -> restores stock atomically
        UpdateOrderStatusRequest cancelReq = new UpdateOrderStatusRequest();
        cancelReq.setStatus(Order.OrderStatus.CANCELLED);

        mockMvc.perform(put("/api/v1/orders/{id}/status", orderId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(cancelReq)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("CANCELLED"));

        assertThat(productRepository.findById(savedProductA.getId()).orElseThrow().getStockQuantity()).isEqualTo(10);
        assertThat(productRepository.findById(savedProductB.getId()).orElseThrow().getStockQuantity()).isEqualTo(20);
    }
}
