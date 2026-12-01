package com.yachiqo.spotgo.billing.domain.model.aggregates;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.math.BigDecimal;

@Entity
@Table(name = "subscription_plans")
public class SubscriptionPlanPricing {
    @Id
    @Column(name = "plan_code", length = 32)
    private String planCode;

    @Column(name = "price", precision = 12, scale = 2)
    private BigDecimal price;

    @Column(name = "discount_percent")
    private Integer discountPercent;

    @Column(name = "app_usage_price", precision = 12, scale = 2)
    private BigDecimal appUsagePrice;

    @Column(name = "price_per_spot", precision = 12, scale = 2)
    private BigDecimal pricePerSpot;

    protected SubscriptionPlanPricing() {}

    public SubscriptionPlanPricing(String planCode, BigDecimal price, Integer discountPercent,
                                   BigDecimal appUsagePrice, BigDecimal pricePerSpot) {
        this.planCode = planCode;
        this.price = price;
        this.discountPercent = discountPercent;
        this.appUsagePrice = appUsagePrice;
        this.pricePerSpot = pricePerSpot;
    }

    public BigDecimal getAppUsagePrice() { return appUsagePrice; }
    public BigDecimal getPricePerSpot() { return pricePerSpot; }
    public BigDecimal getPrice() { return price; }
    public Integer getDiscountPercent() { return discountPercent; }
}
