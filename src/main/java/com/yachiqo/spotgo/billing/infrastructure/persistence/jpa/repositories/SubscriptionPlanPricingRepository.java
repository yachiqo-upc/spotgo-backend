package com.yachiqo.spotgo.billing.infrastructure.persistence.jpa.repositories;

import com.yachiqo.spotgo.billing.domain.model.aggregates.SubscriptionPlanPricing;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface SubscriptionPlanPricingRepository extends JpaRepository<SubscriptionPlanPricing, String> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select plan from SubscriptionPlanPricing plan where plan.planCode = :code")
    Optional<SubscriptionPlanPricing> lockByCode(@Param("code") String code);
}
