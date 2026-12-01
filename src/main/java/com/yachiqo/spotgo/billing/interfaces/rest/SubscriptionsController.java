package com.yachiqo.spotgo.billing.interfaces.rest;
import com.yachiqo.spotgo.billing.application.*;
import com.yachiqo.spotgo.billing.interfaces.rest.resources.BillingResources.*;
import com.yachiqo.spotgo.iam.infrastructure.security.SpotgoUserPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.http.HttpStatus;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.NotNull;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import io.swagger.v3.oas.annotations.responses.*;
import io.swagger.v3.oas.annotations.media.Content;
import java.util.*;
import java.math.BigDecimal;

@RestController @RequestMapping(value="/api/v1/subscriptions",produces="application/json")
@PreAuthorize("hasAnyRole('DRIVER','PARKING_ADMIN','SUPER_ADMIN')")
@Tag(name="Subscriptions",description="Owned by either a Driver profile or a Tenant, never both. Only paid periods are stored; payment_id is required and unique. Each new period creates another row. plan.billing_period_months defines the duration; 1 means monthly.")
@ApiResponses({
 @ApiResponse(responseCode="400",description="Invalid UUID, JSON, data, or amount.",content=@Content),
 @ApiResponse(responseCode="401",description="The session or access token is invalid.",content=@Content),
 @ApiResponse(responseCode="403",description="The role, profile, or tenant is outside the caller's access scope.",content=@Content),
 @ApiResponse(responseCode="404",description="The requested resource was not found.",content=@Content),
 @ApiResponse(responseCode="409",description="Duplicate resource, incompatible state, or idempotency conflict.",content=@Content),
 @ApiResponse(responseCode="503",description="The configured payment provider is unavailable.",content=@Content)
})
public class SubscriptionsController {
 private final BillingService service;private final BillingQueryService queries;private final SubscriptionPlans plans;
 public SubscriptionsController(BillingService service,BillingQueryService queries,SubscriptionPlans plans){this.service=service;this.queries=queries;this.plans=plans;}

 @GetMapping @Operation(summary="List subscriptions in my scope",description="DRIVER can view their own subscriptions; PARKING_ADMIN can view subscriptions for their tenant; SUPER_ADMIN can view all subscriptions.")
 public List<SubscriptionView> list(@AuthenticationPrincipal SpotgoUserPrincipal actor){return queries.subscriptions(actor).stream().map(SubscriptionView::of).toList();}
 @GetMapping("/plans") @Operation(summary="View the configured subscription plans",description="Prices and benefits are configured by the server, not by the payer. An empty catalog means plan configuration is pending.")
 public Collection<Map<String,Object>> plans(){return plans.all();}
 @PutMapping("/plans/TENANT_MONTHLY") @PreAuthorize("hasRole('SUPER_ADMIN')")
 @Operation(summary="Update monthly tenant prices",description="Sets the monthly app usage fee and price per parking spot in PEN for future quotes and payments. Existing paid periods keep their saved prices.")
 public Map<String,Object> updateTenantPlan(@AuthenticationPrincipal SpotgoUserPrincipal actor,
     @Valid @RequestBody TenantPricesBody body){
  return plans.updateTenantPrices(actor, body.appUsagePrice(), body.pricePerSpot());
 }
 public record TenantPricesBody(
    @NotNull @DecimalMin("0.01") @Digits(integer=10,fraction=2) BigDecimal appUsagePrice,
    @NotNull @DecimalMin("0.00") @Digits(integer=10,fraction=2) BigDecimal pricePerSpot) {}
 @PutMapping("/plans/{code}") @PreAuthorize("hasRole('SUPER_ADMIN')")
 @Operation(summary="Update driver plan prices",description="Sets the price per period in PEN and the parking discount percentage for future driver subscriptions.")
 public Map<String,Object> updateDriverPlan(@AuthenticationPrincipal SpotgoUserPrincipal actor,
     @PathVariable String code,@Valid @RequestBody DriverPricesBody body){
  return plans.updateDriverPrices(actor,code,body.price(),body.discountPercent().intValueExact());
 }
 public record DriverPricesBody(
    @NotNull @DecimalMin("0.01") @Digits(integer=10,fraction=2) BigDecimal price,
    @NotNull @DecimalMin("0") @DecimalMax("100") @Digits(integer=3,fraction=0) BigDecimal discountPercent) {}
 @GetMapping("/plans/{code}/quote") @PreAuthorize("hasAnyRole('DRIVER','PARKING_ADMIN')")
 @Operation(summary="Get a subscription plan quote",description="For PARKING_ADMIN, the monthly price is calculated from every registered parking spot in the tenant. The server recalculates the price when the payment is created.")
 public Map<String,Object> quote(@AuthenticationPrincipal SpotgoUserPrincipal actor,@PathVariable String code){return service.subscriptionQuote(actor,code);}
 @GetMapping("/plans/{code}/estimate")
 @PreAuthorize("hasRole('SUPER_ADMIN')")
 @Operation(summary="Estimate a business subscription for a proposed spot count",description="Uses the configured business plan prices and accepts a proposed number of spots from 0 to 10000. It does not create or modify a subscription.")
 public PlanQuoteView estimate(@PathVariable String code,@RequestParam int parkingSpotCount){
  var plan=plans.get(code);
  if(!plans.isSpotPricedTenantPlan(plan)||parkingSpotCount<0||parkingSpotCount>SubscriptionPlans.MAX_ESTIMATE_SPOTS)
   throw new IllegalArgumentException("A business plan and a spot count between 0 and 10000 are required.");
  int months=((Number)plan.get("billing_period_months")).intValue();
  var monthly=plans.tenantMonthlyPrice(plan,parkingSpotCount);
  return new PlanQuoteView(code,months,parkingSpotCount,(BigDecimal)plan.get(SubscriptionPlans.APP_USAGE_PRICE),
    plans.pricePerIotDevice(plan),monthly,monthly.multiply(BigDecimal.valueOf(months)),"PEN");
 }
 public record PlanQuoteView(String planCode,int billingPeriodMonths,int parkingSpotCount,BigDecimal appUsagePrice,
    BigDecimal pricePerIotDevice,BigDecimal monthlyAmount,BigDecimal totalAmount,String currency) {}
 @GetMapping("/{subscriptionId}") @Operation(summary="Get an authorized subscription", description = "Returns the requested subscription when its driver or tenant owner is within the caller's access scope.")
 public SubscriptionView get(@AuthenticationPrincipal SpotgoUserPrincipal actor,@PathVariable UUID subscriptionId){return SubscriptionView.of(queries.subscription(actor,subscriptionId));}
 @PostMapping("/{subscriptionId}/cancel") @PreAuthorize("hasAnyRole('DRIVER','PARKING_ADMIN')") @Operation(summary="Cancel my subscription",description="Preserves the history and sets endAt when cancelled. Resuming requires a new row. Changing the tenant administrator does not change the business subscription owner.")
 public SubscriptionView cancel(@AuthenticationPrincipal SpotgoUserPrincipal actor,@PathVariable UUID subscriptionId){return SubscriptionView.of(service.cancelSubscription(actor,subscriptionId));}

}
