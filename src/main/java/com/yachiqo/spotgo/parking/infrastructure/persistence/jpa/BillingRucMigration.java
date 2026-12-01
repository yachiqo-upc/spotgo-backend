package com.yachiqo.spotgo.parking.infrastructure.persistence.jpa;

import com.yachiqo.spotgo.parking.domain.model.aggregates.Tenant;
import com.yachiqo.spotgo.parking.infrastructure.persistence.jpa.repositories.TenantRepository;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class BillingRucMigration implements ApplicationRunner {
    private final TenantRepository tenants;

    public BillingRucMigration(TenantRepository tenants) {
        this.tenants = tenants;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        tenants.lockForBillingRucMigration().forEach(Tenant::migrateLegacyBillingRuc);
    }
}
