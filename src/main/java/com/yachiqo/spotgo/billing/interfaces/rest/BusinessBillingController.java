package com.yachiqo.spotgo.billing.interfaces.rest;

import com.yachiqo.spotgo.billing.application.BillingAccess;
import com.yachiqo.spotgo.billing.application.BillingService;
import com.yachiqo.spotgo.iam.infrastructure.security.SpotgoUserPrincipal;
import com.yachiqo.spotgo.parking.infrastructure.persistence.jpa.repositories.TenantRepository;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/business-billing")
@PreAuthorize("hasRole('PARKING_ADMIN')")
public class BusinessBillingController {
    private final BillingAccess access;
    private final TenantRepository tenants;

    public BusinessBillingController(BillingAccess access, TenantRepository tenants) {
        this.access = access;
        this.tenants = tenants;
    }

    @GetMapping
    @Operation(summary = "Read business billing details",
            description = "Returns billing details and the registered RUC for the administrator's tenant.")
    public Object get(@AuthenticationPrincipal SpotgoUserPrincipal actor) {
        access.tenant(actor, actor.getTenantId());
        var tenant = tenants.findById(actor.getTenantId())
                .orElseThrow(() -> BillingService.missing("Tenant"));
        return tenant.billingDetails();
    }

    @PutMapping
    @Operation(summary = "Update business billing details",
            description = "Updates the legal name, billing email and address of the administrator's tenant. Only a Super Admin can change the registered RUC.")
    @Transactional
    public Map<String, Object> save(@AuthenticationPrincipal SpotgoUserPrincipal actor,
                                    @Valid @RequestBody Details details) {
        access.tenant(actor, actor.getTenantId());
        var tenant = tenants.lock(actor.getTenantId())
                .orElseThrow(() -> BillingService.missing("Tenant"));
        if (details.ruc() != null && !details.ruc().equals(tenant.getRuc()))
            throw new AccessDeniedException("Only a Super Admin can register the RUC.");
        Map<String, Object> values = Map.of(
                "legalName", details.legalName().strip(),
                "email", details.email(), "address", details.address().strip(),
                "district", details.district().strip(), "city", details.city().strip());
        tenant.setBillingDetails(values);
        return tenant.billingDetails();
    }

    public record Details(
            @NotBlank @Size(max = 200) String legalName,
            @Pattern(regexp = "[0-9]{11}") String ruc,
            @NotBlank @Email @Size(max = 254) String email,
            @NotBlank @Size(max = 250) String address,
            @NotBlank @Size(max = 100) String district,
            @NotBlank @Size(max = 100) String city) {}
}
