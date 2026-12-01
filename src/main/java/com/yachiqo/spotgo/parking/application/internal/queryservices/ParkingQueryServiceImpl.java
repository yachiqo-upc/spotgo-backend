package com.yachiqo.spotgo.parking.application.internal.queryservices;
import com.yachiqo.spotgo.parking.application.ParkingTariffs;
import com.yachiqo.spotgo.parking.application.internal.commandservices.ParkingCommandServiceImpl;
import com.yachiqo.spotgo.parking.domain.model.aggregates.*;
import com.yachiqo.spotgo.parking.domain.model.valueobjects.*;
import com.yachiqo.spotgo.parking.infrastructure.persistence.jpa.repositories.*;
import com.yachiqo.spotgo.iam.infrastructure.security.SpotgoUserPrincipal;
import com.yachiqo.spotgo.iam.domain.model.valueobjects.UserRole;
import com.yachiqo.spotgo.profiles.application.internal.ProfilesManagementService;
import com.yachiqo.spotgo.profiles.domain.model.valueobjects.DriverProfileType;
import com.yachiqo.spotgo.profiles.infrastructure.persistence.jpa.repositories.DriverClassificationRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.security.access.AccessDeniedException;
import com.yachiqo.spotgo.profiles.domain.model.aggregates.Profile;
import java.util.*;
import java.time.*;
@Service @Transactional(readOnly=true)
public class ParkingQueryServiceImpl {
 private final TenantRepository tenants; private final ParkingZoneRepository zones;private final ParkingSpotRepository spots;
 private final FloorPlanRepository plans;private final DigitalParkingMapRepository maps;private final ReservationRepository reservations;
 private final ParkingSessionRepository sessions;private final GuestParkingSessionRepository guests;
 private final com.yachiqo.spotgo.parking.application.ParkingOccupancyGateway occupancy;
 private final ProfilesManagementService profiles;private final ParkingCommandServiceImpl commands;private final Clock clock;
  private final DriverClassificationRepository classifications;
  private final ReservationChangeRepository reservationChanges;
  public ParkingQueryServiceImpl(TenantRepository tenants,ParkingZoneRepository zones,ParkingSpotRepository spots,FloorPlanRepository plans,
   DigitalParkingMapRepository maps,ReservationRepository reservations,ParkingSessionRepository sessions,GuestParkingSessionRepository guests,
   ProfilesManagementService profiles,ParkingCommandServiceImpl commands,Clock clock,com.yachiqo.spotgo.parking.application.ParkingOccupancyGateway occupancy,
   DriverClassificationRepository classifications,ReservationChangeRepository reservationChanges) {
  this.tenants=tenants;this.zones=zones;this.spots=spots;this.plans=plans;this.maps=maps;this.reservations=reservations;
   this.sessions=sessions;this.guests=guests;this.profiles=profiles;this.commands=commands;this.clock=clock;this.occupancy=occupancy;this.classifications=classifications;this.reservationChanges=reservationChanges;
 }
 public List<Tenant> tenants(){return tenants.findAll();}
 public Tenant tenant(UUID id){return commands.tenant(id);}
 public List<ParkingZone> zones(SpotgoUserPrincipal actor,UUID tenant){
  commands.tenant(tenant);
  if(actor.getRole()==UserRole.PARKING_ADMIN) commands.admin(actor,tenant);
  if(actor.getRole()==UserRole.DRIVER) {
   var profile=profiles.driver(actor);var type=driverType(profile,tenant);
   return zones.byTenant(tenant).stream().filter(z->z.getAllowedProfileTypes().contains(type)).toList();
  }
  if(actor.getRole()!=UserRole.PARKING_ADMIN&&actor.getRole()!=UserRole.SUPER_ADMIN)
   throw new AccessDeniedException("The caller cannot list parking zones.");
  return zones.byTenant(tenant);
 }
 public List<ParkingSpot> spots(SpotgoUserPrincipal actor,UUID zoneId){
  var zone=commands.zone(zoneId);requireZoneAccess(actor,zone);return spots.byZone(zoneId).stream().filter(s->!s.retiredFromFloorPlan()).toList();
 }
 public List<FloorPlan> plans(SpotgoUserPrincipal actor,UUID zone){var z=commands.zone(zone);commands.admin(actor,z.getTenantId());return plans.byZone(zone);}
 public List<DigitalParkingMap> maps(SpotgoUserPrincipal actor,UUID plan){var p=commands.plan(plan);commands.admin(actor,p.getZone().getTenantId());return maps.byPlan(plan);}
 public List<Reservation> reservations(SpotgoUserPrincipal actor) {
  if(actor.getRole()==UserRole.DRIVER)return reservations.byProfile(profiles.driver(actor).getId());
  commands.admin(actor,actor.getTenantId());return reservations.byTenant(actor.getTenantId());
 }
  public Reservation reservation(SpotgoUserPrincipal actor,UUID id) {
   var r=reservations.findById(id).orElseThrow(()->ParkingCommandServiceImpl.missing("Reservation"));commands.reservationAccess(actor,r);return r;
  }
  public List<ReservationChange> reservationChanges(SpotgoUserPrincipal actor,UUID id) {
   reservation(actor,id);return reservationChanges.byReservation(id);
  }
  public record ReservationOperatorDetails(String driverName,String plate,Instant startAt,Instant endAt) {}
  public ReservationOperatorDetails reservationOperatorDetails(SpotgoUserPrincipal actor,UUID id) {
   var reservation=reservation(actor,id);
   commands.admin(actor,reservation.getTenantId());
   var profile=reservation.getProfile();
   return new ReservationOperatorDetails(profile.getFirstName()+" "+profile.getLastName(),
    reservation.getVehicle().getPlate(),reservation.getStartAt(),reservation.getEndAt());
  }
 public List<ParkingSession> sessions(SpotgoUserPrincipal actor) {
  if(actor.getRole()==UserRole.DRIVER)return sessions.byProfile(profiles.driver(actor).getId());
  commands.admin(actor,actor.getTenantId());return sessions.byTenant(actor.getTenantId());
 }
 public List<GuestParkingSession> guests(SpotgoUserPrincipal actor) {
  commands.admin(actor,actor.getTenantId());return guests.byTenant(actor.getTenantId());
 }
 public record Availability(UUID spotId,boolean bookable,String reason,String physicalOccupancy,String physicalUnavailableReason) {}
 public List<Availability> availability(SpotgoUserPrincipal actor,UUID zone,Instant start,Instant end) {
  com.yachiqo.spotgo.parking.domain.model.valueobjects.ParkingValues.interval(start,end);
  requireZoneAccess(actor,commands.zone(zone));
  var reportedSpots=spots.spotsWithOpenOperatorProblems(zone);
  var employeeSpots=spots.zoneEmployeeSchedules(zone).stream()
    .filter(schedule->schedule.overlaps(start,end))
    .map(schedule->schedule.spotId()).collect(java.util.stream.Collectors.toSet());
  return spots.byZone(zone).stream().filter(s->!s.retiredFromFloorPlan()).map(s-> {
   boolean operational=s.getOperationalStatus()==com.yachiqo.spotgo.parking.domain.model.valueobjects.OperationalStatus.ACTIVE
    && s.getZone().getStatus()==com.yachiqo.spotgo.parking.domain.model.valueobjects.ZoneStatus.ACTIVE
    && s.getZone().getTenant().getStatus()==com.yachiqo.spotgo.parking.domain.model.valueobjects.TenantStatus.ACTIVE;
    boolean blocked=reservations.overlappingSpot(s.getId(),start,end).stream().anyMatch(r->r.blocks(clock.instant()))
     ||commands.pendingChangeOverlaps(s.getId(),start,end,null)
    || !sessions.openSpot(s.getId()).isEmpty() || !guests.openSpot(s.getId()).isEmpty();
   var reading=occupancy.reading(s.getId());String physical=reading.occupancy();boolean immediate=!start.isAfter(clock.instant());
   boolean observedBlock=immediate&&!physical.equals("AVAILABLE");
   boolean reported=reportedSpots.contains(s.getId());
   boolean open=ParkingTariffs.isOpen(s.getZone().getTenant().getRules(),start,end);
   boolean employeeAssigned=employeeSpots.contains(s.getId());
   String reason=!operational?"NOT_OPERATIONAL":reported?"OPEN_PROBLEM_REPORT":employeeAssigned?"EMPLOYEE_ASSIGNMENT":!open?"OUTSIDE_OPERATING_HOURS":blocked?"RESERVATION_OR_OPEN_STAY":observedBlock?"PHYSICAL_"+physical:immediate?"AVAILABLE_NOW":"FUTURE_SLOT_NO_KNOWN_BLOCK";
   return new Availability(s.getId(),operational&&open&&!employeeAssigned&&!reported&&!blocked&&!observedBlock,reason,physical,
    physical.equals("UNAVAILABLE") ? reading.reason() : null);
  }).toList();
 }
 public List<Map<String,Object>> publishedSpotGeometry(SpotgoUserPrincipal actor, UUID zoneId) {
  requireZoneAccess(actor, commands.zone(zoneId));
  return plans.byZone(zoneId).stream().filter(p -> p.getStatus() == PublicationStatus.PUBLISHED)
   .max(Comparator.comparingInt(FloorPlan::getVersion))
   .flatMap(plan -> maps.byPlan(plan.getId()).stream().filter(m -> m.getStatus() == PublicationStatus.PUBLISHED)
    .max(Comparator.comparingInt(DigitalParkingMap::getVersion)))
   .map(map -> map.getElements().stream().filter(e -> "SPOT".equals(e.get("type")))
    .map(e -> {
     Map<String,Object> geometry = new LinkedHashMap<>();
     for (var key : List.of("spot_id", "code", "x", "y", "width", "height")) {
      if (e.containsKey(key)) geometry.put(key, e.get(key));
     }
     return geometry;
    }).toList()).orElseGet(List::of);
 }

 public List<Boolean> spotTimeline(SpotgoUserPrincipal actor, UUID zoneId, UUID spotId,
                                  LocalDate date, UUID editingReservation) {
  var zone = commands.zone(zoneId);
  requireZoneAccess(actor, zone);
  var spot = spots.byZone(zoneId).stream()
   .filter(s -> s.getId().equals(spotId) && !s.retiredFromFloorPlan())
   .findFirst().orElseThrow(() -> ParkingCommandServiceImpl.missing("Parking spot"));
  if (editingReservation != null && !reservation(actor, editingReservation).getSpotId().equals(spotId))
   throw new IllegalArgumentException("The reservation belongs to another parking spot.");

  var day = date.atStartOfDay(ZoneId.of("America/Lima")).toInstant();
  var endOfDay = day.plus(Duration.ofDays(1));
  var now = clock.instant();
  var bookings = reservations.overlappingSpot(spotId, day, endOfDay).stream()
   .filter(r -> !r.getId().equals(editingReservation) && r.blocks(now)).toList();
  var changes = reservationChanges.overlapping(spotId, day, endOfDay,
   ReservationChangeStatus.PENDING_PAYMENT).stream()
   .filter(c -> !c.getReservationId().equals(editingReservation)).toList();
  var employeeSchedules = spots.zoneEmployeeSchedules(zoneId).stream()
   .filter(schedule -> schedule.spotId().equals(spotId)).toList();
  boolean enabled = spot.getOperationalStatus() == OperationalStatus.ACTIVE
   && zone.getStatus() == ZoneStatus.ACTIVE && zone.getTenant().getStatus() == TenantStatus.ACTIVE
   && !spots.spotsWithOpenOperatorProblems(zoneId).contains(spotId)
   && sessions.openSpot(spotId).isEmpty() && guests.openSpot(spotId).isEmpty();
  List<Boolean> result = new ArrayList<>(48);
  for (int slot = 0; slot < 48; slot++) {
   var start = day.plus(Duration.ofMinutes(slot * 30L));
   var end = start.plus(Duration.ofMinutes(30));
   result.add(enabled && start.isAfter(now)
    && ParkingTariffs.isOpen(zone.getTenant().getRules(), start, end)
    && employeeSchedules.stream().noneMatch(schedule -> schedule.overlaps(start, end))
    && bookings.stream().noneMatch(r -> r.getStartAt().isBefore(end) && r.getEndAt().isAfter(start))
    && changes.stream().noneMatch(c -> c.getStartAt().isBefore(end) && c.getEndAt().isAfter(start)));
  }
  return result;
 }
 private DriverProfileType driverType(Profile profile,UUID tenantId) {
  return classifications.findByProfileIdAndTenantId(profile.getId(),tenantId)
   .map(com.yachiqo.spotgo.profiles.domain.model.aggregates.DriverClassification::getProfileType)
   .orElse(DriverProfileType.PRIVATE);
 }
 private void requireZoneAccess(SpotgoUserPrincipal actor,ParkingZone zone) {
  if(actor.getRole()==UserRole.PARKING_ADMIN) {
   commands.admin(actor,zone.getTenantId());return;
  }
  if(actor.getRole()==UserRole.SUPER_ADMIN)return;
  if(actor.getRole()!=UserRole.DRIVER) throw new AccessDeniedException("The caller cannot access this parking zone.");
  var profile=profiles.driver(actor);
  if(!zone.getAllowedProfileTypes().contains(driverType(profile,zone.getTenantId())))
   throw new AccessDeniedException("The driver's profile type is not allowed in this parking zone.");
 }
}
