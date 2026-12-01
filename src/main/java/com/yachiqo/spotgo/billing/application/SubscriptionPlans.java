package com.yachiqo.spotgo.billing.application;

import com.yachiqo.spotgo.billing.domain.model.aggregates.SubscriptionPlanPricing;
import com.yachiqo.spotgo.billing.infrastructure.persistence.jpa.repositories.SubscriptionPlanPricingRepository;
import com.yachiqo.spotgo.iam.application.OperationalAuditService;
import com.yachiqo.spotgo.iam.domain.model.valueobjects.UserRole;
import com.yachiqo.spotgo.iam.infrastructure.security.SpotgoUserPrincipal;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.*;

import static com.yachiqo.spotgo.billing.domain.model.valueobjects.BillingValues.amount;
import static com.yachiqo.spotgo.billing.domain.model.valueobjects.BillingValues.positive;

/** Server-side catalog containing the driver plans and the single monthly tenant plan. */
@Component
public class SubscriptionPlans {
    public static final String TENANT_MONTHLY = "TENANT_MONTHLY";
    public static final String DRIVER_MONTHLY = "DRIVER_MONTHLY";
    public static final String DRIVER_ANNUAL = "DRIVER_ANNUAL";
    static final BigDecimal DRIVER_MONTHLY_PRICE = new BigDecimal("15.00");
    static final BigDecimal DRIVER_ANNUAL_PRICE = new BigDecimal("160.00");
    static final int DRIVER_MONTHLY_DISCOUNT = 10;
    static final int DRIVER_ANNUAL_DISCOUNT = 15;
    public static final int MAX_ESTIMATE_SPOTS = 10000;
    public static final String APP_USAGE_PRICE = "app_usage_price";
    public static final String PRICE_PER_IOT_DEVICE = "price_per_iot_device";
    public static final BigDecimal TENANT_APP_USAGE_PRICE = new BigDecimal("30.00");
    public static final BigDecimal TENANT_PRICE_PER_PARKING_SPOT = new BigDecimal("1.00");
    private static final String LICENSED_SPOT_IDS = "licensed_spot_ids";

    private final Map<String, Map<String, Object>> driverPlans;
    private final SubscriptionPlanPricingRepository pricing;
    private final OperationalAuditService audit;

    public SubscriptionPlans(SubscriptionPlanPricingRepository pricing, OperationalAuditService audit) {
        this.pricing = pricing;
        this.audit = audit;
        var catalog = new LinkedHashMap<String, Map<String, Object>>();
        addStandardDriverPlans(catalog);
        driverPlans = Collections.unmodifiableMap(catalog);
    }

    private static void addStandardDriverPlans(Map<String, Map<String, Object>> catalog) {
        catalog.put(DRIVER_MONTHLY, Map.of(
                "code", DRIVER_MONTHLY,
                "audience", "DRIVER",
                "billing_period_months", 1,
                "price", DRIVER_MONTHLY_PRICE,
                "discount_percent", DRIVER_MONTHLY_DISCOUNT));
        catalog.put(DRIVER_ANNUAL, Map.of(
                "code", DRIVER_ANNUAL,
                "audience", "DRIVER",
                "billing_period_months", 12,
                "price", DRIVER_ANNUAL_PRICE,
                "discount_percent", DRIVER_ANNUAL_DISCOUNT));
    }

    private static Map<String, Object> tenantPlan(BigDecimal appUsagePrice, BigDecimal pricePerSpot) {
        return Map.of(
                "code", TENANT_MONTHLY,
                "audience", "PARKING_ADMIN",
                "billing_period_months", 1,
                APP_USAGE_PRICE, appUsagePrice,
                PRICE_PER_IOT_DEVICE, pricePerSpot);
    }

    private Map<String, Object> currentTenantPlan() {
        return tenantPlan(pricing.findById(TENANT_MONTHLY).orElse(null));
    }

    private Map<String, Object> tenantPlan(SubscriptionPlanPricing stored) {
        return stored == null ? tenantPlan(TENANT_APP_USAGE_PRICE, TENANT_PRICE_PER_PARKING_SPOT)
                : tenantPlan(stored.getAppUsagePrice(), stored.getPricePerSpot());
    }

    private Map<String, Object> driverPlan(Map<String, Object> defaults, SubscriptionPlanPricing stored) {
        if (stored == null) return defaults;
        var plan = new LinkedHashMap<>(defaults);
        plan.put("price", stored.getPrice());
        plan.put("discount_percent", stored.getDiscountPercent());
        return Map.copyOf(plan);
    }

    public Collection<Map<String, Object>> all() {
        var catalog = new ArrayList<Map<String, Object>>();
        driverPlans.keySet().forEach(code -> catalog.add(get(code)));
        catalog.add(currentTenantPlan());
        return List.copyOf(catalog);
    }

    public Map<String, Object> get(String code) {
        if (TENANT_MONTHLY.equals(code)) return currentTenantPlan();
        return driverPlan(driverDefaults(code), pricing.findById(code).orElse(null));
    }

    private Map<String, Object> driverDefaults(String code) {
        var defaults = driverPlans.get(code);
        if (defaults == null) throw new BillingException(HttpStatus.BAD_REQUEST, "Plan is not configured in the server catalog.");
        return defaults;
    }

    @Transactional
    public Map<String, Object> updateTenantPrices(SpotgoUserPrincipal actor, BigDecimal appPrice, BigDecimal spotPrice) {
        requireSuperAdmin(actor);

        BigDecimal base = positive(appPrice);
        BigDecimal perSpot = amount(spotPrice);
        amount(base.add(perSpot.multiply(BigDecimal.valueOf(MAX_ESTIMATE_SPOTS))));

        var current = tenantPlan(pricing.lockByCode(TENANT_MONTHLY).orElse(null));
        if (!base.equals(current.get(APP_USAGE_PRICE)) || !perSpot.equals(current.get(PRICE_PER_IOT_DEVICE))) {
            pricing.saveAndFlush(new SubscriptionPlanPricing(TENANT_MONTHLY, null, null, base, perSpot));
            audit.record(actor, "billing.tenant_plan.prices_updated", "Billing", Map.of(
                    "previous_app_usage_price", current.get(APP_USAGE_PRICE).toString(),
                    "previous_price_per_spot", current.get(PRICE_PER_IOT_DEVICE).toString(),
                    "app_usage_price", base.toPlainString(),
                    "price_per_spot", perSpot.toPlainString()));
        }
        return tenantPlan(base, perSpot);
    }

    @Transactional
    public Map<String, Object> updateDriverPrices(SpotgoUserPrincipal actor, String code, BigDecimal price, int discount) {
        requireSuperAdmin(actor);
        var defaults = driverDefaults(code);
        BigDecimal periodPrice = positive(price);
        if (discount < 0 || discount > 100) throw new IllegalArgumentException("Discount must be between 0 and 100.");

        var current = driverPlan(defaults, pricing.lockByCode(code).orElse(null));
        if (periodPrice.compareTo((BigDecimal) current.get("price")) != 0 || !Objects.equals(discount, current.get("discount_percent"))) {
            var updated = pricing.saveAndFlush(new SubscriptionPlanPricing(code, periodPrice, discount, null, null));
            audit.record(actor, "billing.driver_plan.prices_updated", "Billing", Map.of(
                    "plan_code", code, "previous_price", current.get("price").toString(),
                    "previous_discount_percent", current.get("discount_percent").toString(),
                    "price", periodPrice.toPlainString(), "discount_percent", Integer.toString(discount)));
            return driverPlan(defaults, updated);
        }
        return current;
    }

    private void requireSuperAdmin(SpotgoUserPrincipal actor) {
        if (actor == null || actor.getRole() != UserRole.SUPER_ADMIN) {
            throw new AccessDeniedException("Only SUPER_ADMIN can update subscription plan prices.");
        }
    }

    public boolean isSpotPricedTenantPlan(Map<String, Object> plan) {
        return "PARKING_ADMIN".equals(plan.get("audience"))
                && plan.containsKey(APP_USAGE_PRICE)
                && plan.containsKey(PRICE_PER_IOT_DEVICE);
    }

    public boolean hasSpotPricing(Map<String, Object> plan) {
        return plan.containsKey(APP_USAGE_PRICE) || plan.containsKey(PRICE_PER_IOT_DEVICE);
    }

    public BigDecimal pricePerIotDevice(Map<String, Object> plan) {
        return amount(new BigDecimal(plan.get(PRICE_PER_IOT_DEVICE).toString()));
    }

    public BigDecimal tenantMonthlyPrice(Map<String, Object> plan, long parkingSpotCount) {
        if (!isSpotPricedTenantPlan(plan)) {
            return positive(new BigDecimal(plan.get("price").toString()));
        }
        if (parkingSpotCount < 0) throw new IllegalArgumentException("Invalid number of parking spots.");
        BigDecimal appUsagePrice = positive(new BigDecimal(plan.get(APP_USAGE_PRICE).toString()));
        return positive(amount(appUsagePrice.add(
                pricePerIotDevice(plan).multiply(BigDecimal.valueOf(parkingSpotCount)))));
    }

    public Map<String, Object> snapshotForTenant(Map<String, Object> plan, Collection<UUID> parkingSpotIds) {
        if (!isSpotPricedTenantPlan(plan)) return plan;

        var sortedSpotIds = parkingSpotIds.stream().map(UUID::toString).sorted().toList();
        var snapshot = new LinkedHashMap<>(plan);
        snapshot.put("price", tenantMonthlyPrice(plan, sortedSpotIds.size()));
        snapshot.put("parking_spot_count", sortedSpotIds.size());
        snapshot.put("included_sensors", sortedSpotIds.size());
        snapshot.put(LICENSED_SPOT_IDS, sortedSpotIds);
        return Collections.unmodifiableMap(snapshot);
    }

    public Set<String> licensedSpotIds(Map<String, Object> plan) {
        Object ids = plan.get(LICENSED_SPOT_IDS);
        if (!(ids instanceof Collection<?> values)) return Set.of();
        var result = new LinkedHashSet<String>();
        for (Object value : values) if (value != null) result.add(value.toString());
        return Collections.unmodifiableSet(result);
    }

    public static java.time.Instant periodEnd(com.yachiqo.spotgo.billing.domain.model.aggregates.Subscription subscription) {
        Object months = subscription.getPlan().get("billing_period_months");
        if (months == null) throw new IllegalArgumentException("The plan does not define billing_period_months.");
        return subscription.getStartAt().atZone(java.time.ZoneOffset.UTC)
                .plusMonths(new BigDecimal(months.toString()).longValueExact()).toInstant();
    }
}
