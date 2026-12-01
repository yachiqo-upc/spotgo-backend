package com.yachiqo.spotgo.billing.application;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import static com.yachiqo.spotgo.billing.application.SubscriptionPlans.*;

@Component
public class SubscriptionPlanCatalogInitializer implements ApplicationRunner {
    private final JdbcTemplate jdbc;

    public SubscriptionPlanCatalogInitializer(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        jdbc.update("""
                INSERT INTO subscription_plans (plan_code, app_usage_price, price_per_spot)
                VALUES (?, ?, ?) ON CONFLICT DO NOTHING
                """, TENANT_MONTHLY, TENANT_APP_USAGE_PRICE, TENANT_PRICE_PER_PARKING_SPOT);
        jdbc.update("""
                INSERT INTO subscription_plans (plan_code, price, discount_percent)
                VALUES (?, ?, ?), (?, ?, ?) ON CONFLICT DO NOTHING
                """, DRIVER_MONTHLY, DRIVER_MONTHLY_PRICE, DRIVER_MONTHLY_DISCOUNT,
                DRIVER_ANNUAL, DRIVER_ANNUAL_PRICE, DRIVER_ANNUAL_DISCOUNT);
    }
}
