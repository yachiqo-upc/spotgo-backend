package com.yachiqo.spotgo.parking.interfaces.rest;

import com.yachiqo.spotgo.iam.infrastructure.security.SpotgoUserPrincipal;
import com.yachiqo.spotgo.shared.application.events.SpotgoDomainEventPublisher;
import com.yachiqo.spotgo.monitoring.application.MonitoringService;
import com.yachiqo.spotgo.monitoring.domain.model.aggregates.OccupancyAlert;
import com.yachiqo.spotgo.monitoring.domain.model.valueobjects.AlertResolutionClassification;
import com.yachiqo.spotgo.monitoring.domain.model.valueobjects.AlertStatus;
import com.yachiqo.spotgo.monitoring.domain.model.valueobjects.AlertType;
import com.yachiqo.spotgo.monitoring.domain.model.valueobjects.Severity;
import com.yachiqo.spotgo.parking.application.internal.commandservices.ParkingCommandServiceImpl;
import com.yachiqo.spotgo.parking.application.EmployeeSchedule;
import com.yachiqo.spotgo.parking.application.internal.queryservices.ParkingQueryServiceImpl;
import com.yachiqo.spotgo.parking.domain.model.aggregates.ParkingSpot;
import com.yachiqo.spotgo.parking.domain.model.aggregates.Reservation;
import com.yachiqo.spotgo.parking.domain.model.aggregates.Tenant;
import com.yachiqo.spotgo.parking.domain.model.valueobjects.OperationalStatus;
import com.yachiqo.spotgo.parking.infrastructure.persistence.jpa.repositories.GuestParkingSessionRepository;
import com.yachiqo.spotgo.parking.infrastructure.persistence.jpa.repositories.ParkingSessionRepository;
import com.yachiqo.spotgo.parking.infrastructure.persistence.jpa.repositories.ReservationRepository;
import com.yachiqo.spotgo.parking.infrastructure.persistence.jpa.repositories.ReservationChangeRepository;
import com.yachiqo.spotgo.parking.domain.model.valueobjects.ReservationChangeStatus;
import jakarta.persistence.*;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/spot-operations")
@PreAuthorize("hasRole('PARKING_ADMIN')")
@Transactional
public class SpotOperationsController {
    enum Role { CLEANING, TECHNICIAN, GENERAL }
    enum Kind { MAINTENANCE, PROBLEM }
    enum Reason { CLEANING, LEAK, ELECTRICAL, DAMAGE, OBSTRUCTION, SENSOR, OTHER }

    @PersistenceContext private EntityManager db;
    private final ParkingCommandServiceImpl parking;
    private final Clock clock;
    private final GuestParkingSessionRepository guests;
    private final ParkingSessionRepository sessions;
    private final ReservationRepository reservations;
    private final ParkingQueryServiceImpl queries;
    private final MonitoringService monitoring;
    private final ReservationChangeRepository reservationChanges;
    private final SpotgoDomainEventPublisher events;

    public SpotOperationsController(ParkingCommandServiceImpl parking, Clock clock,
                                    GuestParkingSessionRepository guests, ParkingSessionRepository sessions,
                                    ReservationRepository reservations, ParkingQueryServiceImpl queries,
                                    MonitoringService monitoring, ReservationChangeRepository reservationChanges,
                                    SpotgoDomainEventPublisher events) {
        this.parking = parking;
        this.clock = clock;
        this.guests = guests;
        this.sessions = sessions;
        this.reservations = reservations;
        this.queries = queries;
        this.monitoring = monitoring;
        this.reservationChanges = reservationChanges;
        this.events = events;
    }

    public record StaffBody(@NotBlank @Size(max=100) String name, @NotNull Role role,
                            @Size(max=80) String roleLabel) {}
    public record StaffView(UUID id, String name, Role role, String roleLabel) {}
    public record AssignmentBody(@NotNull UUID spotId, @NotNull UUID workerId,
                                 @NotEmpty Set<@NotNull @Min(1) @Max(7) Integer> days,
                                 @Min(0) @Max(1439) int startMinute, @Min(1) @Max(1440) int endMinute) {}
    public record AssignmentView(UUID id, UUID spotId, String spotCode, UUID zoneId,
                                 StaffView worker, List<Integer> days,
                                 int startMinute, int endMinute, boolean activeNow) {}
    public record ReportBody(@NotNull UUID spotId, @NotNull Kind kind, @NotNull Reason reason,
                             @Size(max=500) String details, @NotNull Severity severity, UUID workerId,
                             @Size(max=100) String failureType, @Size(max=100) String subject) {}
    public record ResolutionBody(@NotBlank @Size(max=1000) String action) {}
    public record MaintenanceBody(@NotNull UUID workerId) {}
    public record DriverReportBody(@NotNull UUID reservationId,
                                   @NotBlank @Size(max=100) String subject,
                                   @NotBlank @Size(max=500) String details) {}
    public record ReportView(UUID id, UUID spotId, UUID zoneId, String spotCode, Kind kind, Reason reason,
                             String details, Severity severity, StaffView worker, Instant createdAt,
                             Instant acknowledgedAt, Instant closedAt, String resolution, String subject,
                             boolean fromDriver, String failureType, UUID occupancyAlertId,
                             Instant maintenanceStartedAt, Instant sourceAlertCreatedAt,
                             Instant sourceAlertAcknowledgedAt) {}

    @GetMapping("/staff")
    @Operation(summary = "List parking staff",
            description = "Returns staff in the administrator's assigned tenant.")
    @Transactional(readOnly=true)
    public List<StaffView> staff(@AuthenticationPrincipal SpotgoUserPrincipal actor) {
        parking.admin(actor, actor.getTenantId());
        return db.createQuery("select w from ParkingStaffMember w where w.tenant.id=:tenant order by w.name", ParkingStaffMember.class)
                .setParameter("tenant", actor.getTenantId()).getResultList().stream().map(this::staffView).toList();
    }

    @PostMapping("/staff")
    @Operation(summary = "Register a staff member",
            description = "Registers a staff member in the administrator's tenant.")
    @ResponseStatus(HttpStatus.CREATED)
    public StaffView addStaff(@AuthenticationPrincipal SpotgoUserPrincipal actor, @Valid @RequestBody StaffBody body) {
        parking.admin(actor, actor.getTenantId());
        var worker = new ParkingStaffMember();
        worker.tenant = parking.tenant(actor.getTenantId());
        worker.name = body.name().strip();
        worker.role = body.role();
        worker.roleLabel = roleLabel(body);
        db.persist(worker);
        events.publish("parking.employee.created","Parking Infrastructure","Employee",worker.getId(),
                actor.getTenantId(),List.of(),Map.of("role",worker.getRole().name()));
        return staffView(worker);
    }

    @PutMapping("/staff/{id}")
    @Operation(summary = "Update a staff member",
            description = "Updates the name and operational role of an existing staff member.")
    public StaffView editStaff(@AuthenticationPrincipal SpotgoUserPrincipal actor, @PathVariable UUID id,
                              @Valid @RequestBody StaffBody body) {
        var worker = db.find(ParkingStaffMember.class, id, LockModeType.PESSIMISTIC_WRITE);
        if (worker == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Worker not found.");
        parking.admin(actor, worker.tenant.getId());
        worker.name = body.name().strip();
        worker.role = body.role();
        worker.roleLabel = roleLabel(body);
        events.publish("parking.employee.updated","Parking Infrastructure","Employee",id,
                actor.getTenantId(),List.of(),Map.of("role",worker.getRole().name()));
        return staffView(worker);
    }

    @GetMapping("/staff-assignments")
    @Operation(summary = "List staff assignments",
            description = "Returns staff assignments for parking spots in the administrator's tenant.")
    @Transactional(readOnly=true)
    public List<AssignmentView> assignments(@AuthenticationPrincipal SpotgoUserPrincipal actor) {
        parking.admin(actor, actor.getTenantId());
        var now = clock.instant();
        return db.createQuery("select a from ParkingStaffSpotAssignment a join fetch a.spot join fetch a.worker where a.spot.zone.tenant.id=:tenant order by a.spot.code,a.startMinute", ParkingStaffSpotAssignment.class)
                .setParameter("tenant", actor.getTenantId()).getResultList().stream()
                .map(a -> assignmentView(a, now)).toList();
    }

    @PostMapping("/staff-assignments")
    @Operation(summary = "Assign staff to a parking spot",
            description = "Creates an assignment with the requested staff member, spot and schedule.")
    @ResponseStatus(HttpStatus.CREATED)
    public AssignmentView assignStaff(@AuthenticationPrincipal SpotgoUserPrincipal actor,
                                      @Valid @RequestBody AssignmentBody body) {
        return saveAssignment(actor, null, body);
    }

    @PutMapping("/staff-assignments/{id}")
    @Operation(summary = "Update a staff assignment",
            description = "Changes the staff member, spot or schedule of an existing assignment.")
    public AssignmentView updateAssignment(@AuthenticationPrincipal SpotgoUserPrincipal actor,
                                           @PathVariable UUID id, @Valid @RequestBody AssignmentBody body) {
        return saveAssignment(actor, id, body);
    }

    private AssignmentView saveAssignment(SpotgoUserPrincipal actor, UUID id, AssignmentBody body) {
        var spot = parking.spot(body.spotId());
        parking.admin(actor, spot.getTenantId());
        db.refresh(spot, LockModeType.PESSIMISTIC_WRITE);
        var assignment = id == null ? new ParkingStaffSpotAssignment()
                : db.find(ParkingStaffSpotAssignment.class, id, LockModeType.PESSIMISTIC_WRITE);
        if (assignment == null || (id != null && !assignment.spot.getId().equals(spot.getId())))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Assignment not found.");
        if (id == null) parking.requireAvailableOperation(spot);
        var worker = db.find(ParkingStaffMember.class, body.workerId(), LockModeType.PESSIMISTIC_WRITE);
        if (worker == null || !worker.getTenantId().equals(spot.getTenantId()))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Worker not found.");
        if (body.startMinute() >= body.endMinute())
            throw new IllegalArgumentException("End time must be after start time.");
        int mask = body.days().stream().mapToInt(day -> 1 << (day - 1)).reduce(0, (a,b) -> a | b);
        var schedule = new EmployeeSchedule(spot.getId(), mask, body.startMinute(), body.endMinute());
        var now = clock.instant();
        if (db.createQuery("select a from ParkingStaffSpotAssignment a where a.spot.id=:spot or a.worker.id=:worker", ParkingStaffSpotAssignment.class)
                .setParameter("spot", spot.getId()).setParameter("worker", worker.getId()).getResultList()
                .stream().anyMatch(a -> !a.id.equals(id) && (a.weekdays & mask) != 0
                        && a.startMinute < body.endMinute() && a.endMinute > body.startMinute()))
            throw conflict("The spot or employee already has an overlapping assignment.");
        if (reservations.upcomingForSpot(spot.getId(),now).stream()
                .anyMatch(r -> r.getEndAt().isAfter(now) && r.blocks(now)
                        && schedule.overlaps(r.getStartAt().isBefore(now) ? now : r.getStartAt(),r.getEndAt()))
                || reservationChanges.upcomingForSpot(spot.getId(), ReservationChangeStatus.PENDING_PAYMENT,now).stream()
                .anyMatch(c -> schedule.overlaps(c.getStartAt().isBefore(now) ? now : c.getStartAt(),c.getEndAt()))
                || schedule.overlaps(now,now.plusNanos(1)) &&
                    (!guests.openSpot(spot.getId()).isEmpty() || !sessions.openSpot(spot.getId()).isEmpty()))
            throw conflict("The schedule overlaps an existing reservation or parking session.");
        assignment.spot = spot;
        assignment.worker = worker;
        assignment.weekdays = mask;
        assignment.startMinute = body.startMinute();
        assignment.endMinute = body.endMinute();
        if (id == null) db.persist(assignment);
        events.publish(id == null ? "parking.employee.spot_assigned" : "parking.employee.assignment_updated",
                "Parking Infrastructure","Employee assignment",assignment.id,
                spot.getTenantId(),List.of(),Map.of("spot_id",spot.getId().toString(),"spot_code",spot.getCode(),
                        "zone_id",spot.getZoneId().toString(),"worker_id",worker.getId().toString(),"employee_name",worker.getName(),
                        "days",body.days().stream().sorted().toList().toString(),
                        "start_minute",Integer.toString(body.startMinute()),"end_minute",Integer.toString(body.endMinute())));
        return assignmentView(assignment, now);
    }

    @DeleteMapping("/staff-assignments/{id}")
    @Operation(summary = "Remove a staff assignment",
            description = "Removes the specified assignment from the administrator's tenant.")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void removeAssignment(@AuthenticationPrincipal SpotgoUserPrincipal actor, @PathVariable UUID id) {
        var assignment = db.find(ParkingStaffSpotAssignment.class, id, LockModeType.PESSIMISTIC_WRITE);
        if (assignment == null) return;
        parking.admin(actor, assignment.spot.getTenantId());
        events.publish("parking.employee.assignment_removed","Parking Infrastructure","Employee assignment",id,
                assignment.spot.getTenantId(),List.of(),Map.of("spot_id",assignment.spot.getId().toString(),
                        "spot_code",assignment.spot.getCode(),"worker_id",assignment.worker.getId().toString()));
        db.remove(assignment);
    }

    private AssignmentView assignmentView(ParkingStaffSpotAssignment assignment, Instant now) {
        var spot = assignment.spot;
        var days = IntStream.rangeClosed(1,7)
                .filter(day -> (assignment.weekdays & (1 << (day - 1))) != 0).boxed().toList();
        var schedule = new EmployeeSchedule(spot.getId(),assignment.weekdays,assignment.startMinute,assignment.endMinute);
        return new AssignmentView(assignment.id,spot.getId(),spot.getCode(),spot.getZoneId(),
                staffView(assignment.worker),days,assignment.startMinute,assignment.endMinute,
                schedule.overlaps(now,now.plusNanos(1)));
    }

    @GetMapping("/reports")
    @Operation(summary = "List parking spot reports",
            description = "Returns parking spot reports for the administrator's tenant.")
    @Transactional(readOnly=true)
    public List<ReportView> reports(@AuthenticationPrincipal SpotgoUserPrincipal actor) {
        parking.admin(actor, actor.getTenantId());
        return db.createQuery("select r from ParkingSpotReport r left join fetch r.spot left join fetch r.worker left join fetch r.occupancyAlert where r.tenant.id=:tenant order by r.createdAt desc", ParkingSpotReport.class)
                .setParameter("tenant", actor.getTenantId()).getResultList().stream().map(this::reportView).toList();
    }

    @PostMapping("/driver-reports")
    @Operation(summary = "Report a parking incident as a Driver",
            description = "Creates an incident report for a parking spot associated with the Driver's reservation.")
    @PreAuthorize("hasRole('DRIVER')")
    @ResponseStatus(HttpStatus.CREATED)
    public ReportView driverReport(@AuthenticationPrincipal SpotgoUserPrincipal actor,
                                   @Valid @RequestBody DriverReportBody body) {
        var reservation = queries.reservation(actor, body.reservationId());
        var spot = parking.spot(reservation.getSpotId());
        db.refresh(spot, LockModeType.PESSIMISTIC_WRITE);
        parking.zone(spot.getZoneId());
        var report = new ParkingSpotReport();
        report.tenant = spot.getZone().getTenant();
        report.spot = spot;
        report.kind = Kind.PROBLEM;
        report.reason = Reason.OTHER;
        report.subject = body.subject().strip();
        report.details = body.details().strip();
        report.severity = Severity.MEDIUM;
        report.reservation = reservation;
        report.createdBy = actor.getAccountId();
        report.createdAt = clock.instant();
        db.persist(report);
        events.publish("parking.spot_report.created","Parking Infrastructure","Spot report",report.id,
                spot.getTenantId(),List.of(),Map.of("spot_id",spot.getId().toString(),"spot_code",spot.getCode()));
        return reportView(report);
    }

    @PostMapping("/reports")
    @Operation(summary = "Register a parking spot report",
            description = "Records an issue for a spot in the administrator's tenant.")
    @ResponseStatus(HttpStatus.CREATED)
    public ReportView report(@AuthenticationPrincipal SpotgoUserPrincipal actor, @Valid @RequestBody ReportBody body) {
        var spot = parking.spot(body.spotId());
        parking.admin(actor, spot.getTenantId());
        db.refresh(spot, LockModeType.PESSIMISTIC_WRITE);
        if (spot.retiredFromFloorPlan()) throw conflict("This spot was retired from the floor plan.");
        if ((body.reason()==Reason.OTHER && (body.subject()==null || body.subject().isBlank())
                || "Other".equalsIgnoreCase(body.failureType())) &&
                (body.details()==null || body.details().isBlank()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Describe the other reason.");
        var report = new ParkingSpotReport();
        report.spot = spot;
        report.tenant = spot.getZone().getTenant();
        report.kind = body.kind();
        report.reason = body.reason();
        report.details = body.details()==null ? null : body.details().strip();
        report.failureType = body.failureType()==null || body.failureType().isBlank()
                ? null : body.failureType().strip();
        report.subject = body.subject()==null || body.subject().isBlank() ? null : body.subject().strip();
        report.severity = body.severity();
        report.createdBy = actor.getAccountId();
        report.createdAt = clock.instant();
        if (body.kind()==Kind.MAINTENANCE) {
            assignMaintenance(report, body.workerId());
        }
        db.persist(report);
        auditReport(report, body.kind()==Kind.MAINTENANCE ? "parking.maintenance.started" : "parking.spot_report.created");
        return reportView(report);
    }

    @PostMapping("/reports/{id}/maintenance")
    @Operation(summary = "Start maintenance for a report",
            description = "Assigns a staff member and starts maintenance for the spot associated with the report.")
    public ReportView startMaintenance(@AuthenticationPrincipal SpotgoUserPrincipal actor, @PathVariable UUID id,
                                       @Valid @RequestBody MaintenanceBody body) {
        var report = authorizedReport(actor, id);
        if (report.closedAt != null) throw conflict("This report is already resolved.");
        if (report.kind == Kind.MAINTENANCE && report.worker != null &&
                report.worker.getId().equals(body.workerId())) return reportView(report);
        if (report.kind == Kind.MAINTENANCE) throw conflict("Maintenance has already started.");
        if (report.spot == null) throw conflict("This report has no assigned spot.");
        db.refresh(report.spot, LockModeType.PESSIMISTIC_WRITE);
        assignMaintenance(report, body.workerId());
        report.kind = Kind.MAINTENANCE;
        auditReport(report, "parking.maintenance.started");
        return reportView(report);
    }

    private void assignMaintenance(ParkingSpotReport report, UUID workerId) {
        if (workerId == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Assign a worker.");
        var spot = report.spot;
        var worker = db.find(ParkingStaffMember.class, workerId);
        if (worker == null || !worker.tenant.getId().equals(spot.getTenantId()))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Worker not found.");
        if (spot.retiredFromFloorPlan() || spot.getOperationalStatus() != OperationalStatus.ACTIVE)
            throw conflict("Only an active spot can enter maintenance.");
        var now = clock.instant();
        if (!guests.openSpot(spot.getId()).isEmpty() || !sessions.openSpot(spot.getId()).isEmpty()
                || parking.pendingChangeOverlaps(spot.getId(), now, now.plus(Duration.ofDays(366)), null)
                || reservations.upcomingForSpot(spot.getId(), now).stream()
                .anyMatch(r -> r.getEndAt().isAfter(now) && r.blocks(now)))
            throw conflict("This spot has a parking session or reservation. Free it before starting maintenance.");
        report.worker = worker;
        report.maintenanceStartedAt = now;
        spot.setOperationalStatus(OperationalStatus.MAINTENANCE);
    }

    @PostMapping("/occupancy-alerts/{id}/maintenance")
    @Operation(summary = "Start maintenance from an occupancy alert",
            description = "Starts maintenance for the spot associated with the selected occupancy alert.")
    public ReportView startAlertMaintenance(@AuthenticationPrincipal SpotgoUserPrincipal actor, @PathVariable UUID id,
                                            @Valid @RequestBody MaintenanceBody body) {
        var alert = db.find(OccupancyAlert.class, id);
        if (alert == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Occupancy alert not found.");
        parking.admin(actor, alert.getTenantId());
        var spot = alert.getSpot();
        db.refresh(spot, LockModeType.PESSIMISTIC_WRITE);
        db.refresh(alert, LockModeType.PESSIMISTIC_WRITE);
        if (alert.getStatus() == AlertStatus.CLOSED) throw conflict("This alert is already resolved.");
        var existing = db.createQuery("select r from ParkingSpotReport r where r.occupancyAlert.id=:id and r.closedAt is null", ParkingSpotReport.class)
                .setParameter("id", id).getResultList();
        if (!existing.isEmpty()) {
            var report = existing.getFirst();
            if (report.worker.getId().equals(body.workerId())) return reportView(report);
            throw conflict("Maintenance has already started.");
        }
        var report = new ParkingSpotReport();
        report.spot = spot;
        report.tenant = spot.getZone().getTenant();
        report.occupancyAlert = alert;
        report.kind = Kind.MAINTENANCE;
        report.reason = alert.getAlertType() == AlertType.SENSOR_FAILURE ? Reason.SENSOR : Reason.OTHER;
        report.details = alert.getHealthEvent() == null ? alert.getConflict().getConflictType().name()
                : alert.getHealthEvent().getReason();
        report.severity = alert.getSeverity();
        report.createdBy = actor.getAccountId();
        report.createdAt = clock.instant();
        assignMaintenance(report, body.workerId());
        db.persist(report);
        auditReport(report, "parking.maintenance.started");
        return reportView(report);
    }

    @PostMapping("/reports/{id}/acknowledge")
    @Operation(summary = "Acknowledge a parking spot report",
            description = "Records that the administrator has reviewed the reported issue.")
    public ReportView acknowledge(@AuthenticationPrincipal SpotgoUserPrincipal actor, @PathVariable UUID id) {
        var report = authorizedReport(actor, id);
        if (report.closedAt==null && report.acknowledgedAt==null) report.acknowledgedAt = clock.instant();
        return reportView(report);
    }

    @PostMapping("/reports/{id}/close")
    @Operation(summary = "Close a parking spot report",
            description = "Closes the selected report with the resolution recorded by the administrator.")
    public ReportView close(@AuthenticationPrincipal SpotgoUserPrincipal actor, @PathVariable UUID id,
                            @Valid @RequestBody ResolutionBody body) {
        var report = authorizedReport(actor, id);
        if (report.closedAt != null) return reportView(report);
        if (report.occupancyAlert != null) {
            var classification = report.reason == Reason.SENSOR
                    ? AlertResolutionClassification.SENSOR_RECOVERED : AlertResolutionClassification.OTHER;
            monitoring.resolveHandledAlert(actor, report.occupancyAlert.getId(), classification, body.action().strip());
        }
        if (report.kind==Kind.MAINTENANCE) {
            db.refresh(report.spot, LockModeType.PESSIMISTIC_WRITE);
            if (report.spot.getOperationalStatus()==OperationalStatus.MAINTENANCE)
                parking.updateSpot(actor, report.spot.getId(), report.spot.getCode(), report.spot.getSpotType(),
                        report.spot.getFeatures(), OperationalStatus.ACTIVE);
        }
        report.closedAt = clock.instant();
        report.resolution = body.action().strip();
        auditReport(report, "parking.spot_report.resolved");
        return reportView(report);
    }

    private void auditReport(ParkingSpotReport report, String action) {
        var data = new java.util.LinkedHashMap<String,String>();
        if (report.spot != null) {
            data.put("spot_id", report.spot.getId().toString());
            data.put("spot_code", report.spot.getCode());
            data.put("zone_id", report.spot.getZoneId().toString());
        }
        if (report.worker != null) data.put("worker_id", report.worker.getId().toString());
        events.publish(action, "Parking Infrastructure", "Spot report", report.id,
                report.tenant.getId(), List.of(), data);
    }

    private ParkingSpotReport authorizedReport(SpotgoUserPrincipal actor, UUID id) {
        var report = db.find(ParkingSpotReport.class, id, LockModeType.PESSIMISTIC_WRITE);
        if (report==null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Spot report not found.");
        parking.admin(actor, report.tenant.getId());
        return report;
    }

    private StaffView staffView(ParkingStaffMember worker) {
        return new StaffView(worker.getId(), worker.getName(), worker.getRole(), worker.getRoleLabel());
    }

    private String roleLabel(StaffBody body) {
        return body.roleLabel() == null || body.roleLabel().isBlank() ? null : body.roleLabel().strip();
    }

    private ReportView reportView(ParkingSpotReport report) {
        var spot = report.spot;
        var source = report.occupancyAlert;
        return new ReportView(report.id, spot == null ? null : spot.getId(),
                spot == null ? null : spot.getZoneId(), spot == null ? null : spot.getCode(),
                report.kind, report.reason, report.details, report.severity, report.worker==null?null:staffView(report.worker),
                report.createdAt, report.acknowledgedAt, report.closedAt, report.resolution, report.subject,
                report.reservation != null, report.failureType,
                source == null ? null : source.getId(), report.maintenanceStartedAt,
                source == null ? null : source.getCreatedAt(),
                source == null ? null : source.getAcknowledgedAt());
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}

@Entity
@Table(name="parking_staff_spot_assignments", indexes={
        @Index(name="idx_staff_assignment_spot",columnList="spot_id"),
        @Index(name="idx_staff_assignment_worker",columnList="worker_id")
})
class ParkingStaffSpotAssignment {
    @Id @GeneratedValue(strategy=GenerationType.UUID) UUID id;
    @ManyToOne(fetch=FetchType.LAZY,optional=false) @JoinColumn(name="spot_id") ParkingSpot spot;
    @ManyToOne(fetch=FetchType.LAZY,optional=false) @JoinColumn(name="worker_id") ParkingStaffMember worker;
    @Column(nullable=false) int weekdays;
    @Column(name="start_minute",nullable=false) int startMinute;
    @Column(name="end_minute",nullable=false) int endMinute;
}

@Entity
@Table(name="parking_staff")
class ParkingStaffMember {
    @Id @GeneratedValue(strategy=GenerationType.UUID) UUID id;
    @ManyToOne(fetch=FetchType.LAZY, optional=false) @JoinColumn(name="tenant_id") Tenant tenant;
    @Column(nullable=false, length=100) String name;
    @Enumerated(EnumType.STRING) @Column(nullable=false) SpotOperationsController.Role role;
    @Column(name="role_label",length=80) String roleLabel;
    public UUID getId() { return id; }
    public UUID getTenantId() { return tenant.getId(); }
    public String getName() { return name; }
    public SpotOperationsController.Role getRole() { return role; }
    public String getRoleLabel() { return roleLabel; }
}

@Entity
@Table(name="parking_spot_reports")
class ParkingSpotReport {
    @Id @GeneratedValue(strategy=GenerationType.UUID) UUID id;
    @ManyToOne(fetch=FetchType.LAZY, optional=false) @JoinColumn(name="tenant_id") Tenant tenant;
    @ManyToOne(fetch=FetchType.LAZY) @JoinColumn(name="spot_id") ParkingSpot spot;
    @ManyToOne(fetch=FetchType.LAZY) @JoinColumn(name="worker_id") ParkingStaffMember worker;
    @Enumerated(EnumType.STRING) @Column(nullable=false) SpotOperationsController.Kind kind;
    @Enumerated(EnumType.STRING) @Column(nullable=false) SpotOperationsController.Reason reason;
    @Enumerated(EnumType.STRING) @Column(nullable=false) Severity severity;
    @Column(length=500) String details;
    @Column(name="failure_type", length=100) String failureType;
    @Column(length=100) String subject;
    @ManyToOne(fetch=FetchType.LAZY) @JoinColumn(name="reservation_id") Reservation reservation;
    @ManyToOne(fetch=FetchType.LAZY) @JoinColumn(name="occupancy_alert_id") OccupancyAlert occupancyAlert;
    @Column(name="created_by",nullable=false) UUID createdBy;
    @Column(name="created_at",nullable=false) Instant createdAt;
    @Column(name="acknowledged_at") Instant acknowledgedAt;
    @Column(name="maintenance_started_at") Instant maintenanceStartedAt;
    @Column(name="closed_at") Instant closedAt;
    @Column(length=1000) String resolution;
}
