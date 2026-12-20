package com.b2chat.ecommerce.service;

import com.b2chat.ecommerce.dto.request.CreateProductRequest;
import com.b2chat.ecommerce.dto.request.UpdateProductRequest;
import com.b2chat.ecommerce.dto.response.ProductResponse;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.math.BigDecimal;
import java.util.List;

public interface ProductService {
    ProductResponse createProduct(CreateProductRequest request);
    List<ProductResponse> getAllProducts();
    Page<ProductResponse> searchProducts(String query, BigDecimal minPrice, BigDecimal maxPrice, Boolean inStockOnly, Pageable pageable);
    ProductResponse getProductById(Long id);
    ProductResponse updateProduct(Long id, UpdateProductRequest request);
    void deleteProduct(Long id);
}
