package com.yachiqo.spotgo.monitoring.application;

import com.yachiqo.spotgo.billing.application.SubscriptionSpotsActivated;
import com.yachiqo.spotgo.iam.domain.model.valueobjects.AssignmentStatus;
import com.yachiqo.spotgo.iam.domain.model.valueobjects.UserRole;
import com.yachiqo.spotgo.iam.infrastructure.persistence.jpa.repositories.RoleAssignmentRepository;
import com.yachiqo.spotgo.iam.infrastructure.security.SpotgoUserPrincipal;
import com.yachiqo.spotgo.monitoring.domain.model.aggregates.OccupancySensor;
import com.yachiqo.spotgo.monitoring.domain.model.valueobjects.OccupancyStatus;
import com.yachiqo.spotgo.monitoring.domain.model.valueobjects.SensorProtocol;
import com.yachiqo.spotgo.monitoring.infrastructure.persistence.jpa.repositories.OccupancySensorRepository;
import com.yachiqo.spotgo.parking.domain.model.valueobjects.OperationalStatus;
import com.yachiqo.spotgo.parking.domain.model.valueobjects.TenantStatus;
import com.yachiqo.spotgo.parking.domain.model.valueobjects.ZoneStatus;
import com.yachiqo.spotgo.parking.infrastructure.persistence.jpa.repositories.GuestParkingSessionRepository;
import com.yachiqo.spotgo.parking.infrastructure.persistence.jpa.repositories.ParkingSpotRepository;
import com.yachiqo.spotgo.parking.infrastructure.persistence.jpa.repositories.ReservationRepository;
import com.yachiqo.spotgo.parking.infrastructure.persistence.jpa.repositories.TenantRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Component
@Profile({"dev", "production"})
@ConditionalOnProperty(name = "app.monitoring.simulator.enabled", havingValue = "true")
public class LocalSensorSimulator {
    private static final Logger LOG = LoggerFactory.getLogger(LocalSensorSimulator.class);
    private static final BigDecimal QUALITY = BigDecimal.valueOf(99);
    private static final Map<String, Object> CONFIGURATION = Map.of("local_simulator", true);

    enum Mode { FOLLOW_RESERVATION, NO_SHOW, OVERSTAY, OFFLINE }

    private final Duration overstay;
    private final Map<UUID, Mode> spotModes;
    private final Set<UUID> scopedTenants;
    private final Clock clock;
    private final TransactionTemplate transaction;
    private final RoleAssignmentRepository roles;
    private final TenantRepository tenants;
    private final ParkingSpotRepository spots;
    private final OccupancySensorRepository sensors;
    private final ReservationRepository reservations;
    private final GuestParkingSessionRepository guests;
    private final MonitoringSubscriptionGateway subscriptions;
    private final MonitoringService monitoring;

    public LocalSensorSimulator(
            @Value("${app.monitoring.simulator.overstay-seconds:900}") long overstaySeconds,
            Environment environment, Clock clock, PlatformTransactionManager transactions,
            RoleAssignmentRepository roles, TenantRepository tenants, ParkingSpotRepository spots,
            OccupancySensorRepository sensors, ReservationRepository reservations,
            GuestParkingSessionRepository guests, MonitoringSubscriptionGateway subscriptions, MonitoringService monitoring) {
        this.overstay = Duration.ofSeconds(overstaySeconds);
        if (overstay.isNegative()) throw new IllegalArgumentException("Simulator overstay must be nonnegative.");
        this.spotModes = Binder.get(environment)
                .bind("app.monitoring.simulator.spot-modes", Bindable.mapOf(UUID.class, Mode.class))
                .orElse(Map.of());
        this.scopedTenants = Set.copyOf(Binder.get(environment)
                .bind("app.monitoring.simulator.tenant-ids", Bindable.listOf(UUID.class))
                .orElseGet(java.util.List::of));
        this.clock = clock;
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.roles = roles;
        this.tenants = tenants;
        this.spots = spots;
        this.sensors = sensors;
        this.reservations = reservations;
        this.guests = guests;
        this.subscriptions = subscriptions;
        this.monitoring = monitoring;
    }

    @Scheduled(initialDelayString = "${app.monitoring.simulator.interval-ms:30000}",
               fixedDelayString = "${app.monitoring.simulator.interval-ms:30000}")
    @EventListener(ApplicationReadyEvent.class)
    public synchronized void tick() {
        for (var tenant : tenants.findAll()) {
            if (tenant.getStatus() != TenantStatus.ACTIVE) continue;
            try {
                simulateTenant(tenant.getId());
            } catch (RuntimeException error) {
                LOG.warn("Could not simulate sensors for tenant {}: {}", tenant.getId(), error.getMessage());
            }
        }
    }

    private void simulateTenant(UUID tenantId) {
        var actor = simulatorActor(tenantId);
        if (actor == null) return;
        for (var spot : spots.byTenant(tenantId)) {
            if (spot.getOperationalStatus() == OperationalStatus.ACTIVE) simulateSpot(actor, spot.getId());
        }
        monitoring.captureSimulatedCapacity(tenantId);
    }

    @TransactionalEventListener
    public void initializePaidSpots(SubscriptionSpotsActivated event) {
        try {
            var actor = transaction.execute(status -> simulatorActor(event.tenantId()));
            if (actor == null) return;
            for (var spotId : event.spotIds()) {
                if (spotModes.get(spotId) != Mode.OFFLINE) simulateSpot(actor, spotId);
            }
        } catch (RuntimeException error) {
            LOG.warn("Could not initialize paid sensors for tenant {}: {}", event.tenantId(), error.getMessage());
        }
    }

    private SpotgoUserPrincipal simulatorActor(UUID tenantId) {
        if (!scopedTenants.isEmpty() && !scopedTenants.contains(tenantId)) return null;
        var admins = roles.findEffectiveAccountIdsByTenantAndRole(
                tenantId, UserRole.PARKING_ADMIN, AssignmentStatus.ACTIVE, clock.instant());
        if (admins.isEmpty() || subscriptions.sensorLimit(tenantId) < 1) return null;
        return new SpotgoUserPrincipal(admins.getFirst(), null, UserRole.PARKING_ADMIN, tenantId, null);
    }

    private void simulateSpot(SpotgoUserPrincipal actor, UUID spotId) {
        var mode = spotModes.getOrDefault(spotId, Mode.FOLLOW_RESERVATION);
        try {
            transaction.executeWithoutResult(status -> report(actor, spotId, mode));
        } catch (RuntimeException error) {
            LOG.warn("Could not simulate sensor for spot {}: {}", spotId, error.getMessage());
        }
    }

    private void report(SpotgoUserPrincipal actor, UUID spotId, Mode mode) {
        var tenantId = actor.getTenantId();
        var tenant = tenants.lock(tenantId).orElseThrow();
        var spot = spots.lock(spotId).orElseThrow();
        if (tenant.getStatus() != TenantStatus.ACTIVE || spot.getZone().getStatus() != ZoneStatus.ACTIVE
                || spot.getOperationalStatus() != OperationalStatus.ACTIVE
                || !subscriptions.spotLicensed(tenantId, spotId)) return;
        var activeSensors = sensors.activeSpot(spotId);
        var now = clock.instant();
        if (activeSensors.isEmpty()) {
            monitoring.register(actor, spotId, SensorProtocol.HTTP, CONFIGURATION, now,
                    occupancy(spotId, mode, now), now, QUALITY, false);
        } else if (mode != Mode.OFFLINE && activeSensors.size() == 1) {
            var sensor = activeSensors.getFirst();
            if (isSimulated(sensor) && sensor.getLastSeenAt().isBefore(now)) {
                monitoring.receive(actor, sensor.getId(), occupancy(spotId, mode, now), now, QUALITY, false);
            }
        }
    }

    private static boolean isSimulated(OccupancySensor sensor) {
        var configuration = sensor.getConfiguration();
        return Boolean.TRUE.equals(configuration.get("local_simulator"))
                || (configuration.get("topic") instanceof String topic && topic.startsWith("demo/spotgo/sensors/"));
    }

    private OccupancyStatus occupancy(UUID spotId, Mode mode, Instant now) {
        if (!guests.openSpot(spotId).isEmpty()) return OccupancyStatus.OCCUPIED;
        if (mode == Mode.NO_SHOW) return OccupancyStatus.AVAILABLE;
        var extra = mode == Mode.OVERSTAY ? overstay : Duration.ZERO;
        var occupied = reservations.overlappingSpot(spotId, now.minus(extra), now.plusMillis(1)).stream()
                .anyMatch(reservation -> switch (reservation.getStatus()) {
                    case RESERVED, ACTIVE, OVERSTAYED -> !now.isBefore(reservation.getStartAt())
                            && now.isBefore(reservation.getEndAt().plus(extra));
                    default -> false;
                });
        return occupied ? OccupancyStatus.OCCUPIED : OccupancyStatus.AVAILABLE;
    }
}
