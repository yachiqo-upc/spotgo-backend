package com.yachiqo.spotgo.billing.interfaces.rest;

import com.yachiqo.spotgo.billing.application.BillingQueryService;
import com.yachiqo.spotgo.billing.application.BillingQueryService.FinancialSummary;
import com.yachiqo.spotgo.iam.infrastructure.security.SpotgoUserPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/billing-summary")
@PreAuthorize("hasRole('SUPER_ADMIN')")
public class BillingSummaryController {
    private final BillingQueryService queries;

    public BillingSummaryController(BillingQueryService queries) {
        this.queries = queries;
    }

    @GetMapping
    @Operation(summary = "View platform billing totals",
            description = "Returns all-time approved payments, completed refunds, net collections and open balances in PEN.")
    public FinancialSummary summary(@AuthenticationPrincipal SpotgoUserPrincipal actor) {
        return queries.financialSummary(actor);
    }
}
