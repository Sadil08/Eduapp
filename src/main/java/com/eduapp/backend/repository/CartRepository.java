package com.eduapp.backend.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;
import com.eduapp.backend.model.Cart;

public interface CartRepository extends JpaRepository<Cart, Long> {
    java.util.List<Cart> findByUserId(Long userId);

    /** Race-safe create: a concurrent insert for the same user is a no-op (unique index uq_carts_user). */
    @Transactional
    @Modifying
    @Query(value = "INSERT INTO carts (user_id) VALUES (:userId) ON CONFLICT (user_id) DO NOTHING", nativeQuery = true)
    int insertIfAbsent(@Param("userId") Long userId);
}
