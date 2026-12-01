package com.yachiqo.spotgo.parking.application;
import com.yachiqo.spotgo.iam.application.*;
import com.yachiqo.spotgo.iam.domain.model.valueobjects.*;
import com.yachiqo.spotgo.iam.infrastructure.security.SpotgoUserPrincipal;
import com.yachiqo.spotgo.iam.infrastructure.persistence.jpa.repositories.RoleAssignmentRepository;
import com.yachiqo.spotgo.iam.interfaces.rest.resources.AuthenticatedUserResource;
import com.yachiqo.spotgo.profiles.application.internal.ProfilesManagementService;
import com.yachiqo.spotgo.profiles.domain.model.aggregates.*;
import com.yachiqo.spotgo.profiles.infrastructure.persistence.jpa.repositories.VehicleRepository;
import com.yachiqo.spotgo.profiles.domain.model.valueobjects.DriverProfileType;
import com.yachiqo.spotgo.parking.application.internal.commandservices.ParkingCommandServiceImpl;
import com.yachiqo.spotgo.parking.application.internal.queryservices.ParkingQueryServiceImpl;
import com.yachiqo.spotgo.parking.domain.model.aggregates.*;
import com.yachiqo.spotgo.parking.domain.model.valueobjects.*;
import com.yachiqo.spotgo.parking.infrastructure.persistence.jpa.repositories.*;
import com.fasterxml.jackson.databind.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.junit.jupiter.api.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.math.BigDecimal;
import java.net.*;
import java.net.http.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
 "spring.datasource.url=jdbc:h2:mem:parking-integration;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;NON_KEYWORDS=VALUE,HOUR,ROWNUM,DAY",
 "app.parking.lock-cleanup-ms=3600000"
})
@ActiveProfiles("test")
class ParkingInfrastructureTest {
 @Autowired ParkingCommandServiceImpl commands;
 @Autowired ParkingQueryServiceImpl queries;
 @Autowired AuthenticationService iam;
 @Autowired JwtTokenService jwt;
 @Autowired SessionAuthenticationService authentication;
 @Autowired RoleAssignmentRepository roles;
 @Autowired ProfilesManagementService profiles;
 @Autowired VehicleRepository vehicles;
 @Autowired ReservationRepository reservations;
 @Autowired ParkingSessionRepository sessions;
 @Autowired DigitalParkingMapRepository maps;
 @Autowired ReservationLifecycleService lifecycle;
 @Autowired JdbcTemplate jdbc;
 @Autowired com.yachiqo.spotgo.parking.infrastructure.persistence.jpa.repositories.TenantRepository tenantRepository;
 @Autowired com.yachiqo.spotgo.billing.application.BillingService billing;
 @Autowired com.yachiqo.spotgo.billing.application.SubscriptionPlanCatalogInitializer subscriptionCatalog;
 @LocalServerPort int port;
 @TestBean(enforceOverride=true) Clock clock;
 @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
 com.yachiqo.spotgo.monitoring.application.MonitoringOccupancyService occupancy;
 @MockitoBean PasswordResetNotificationService notifications;
 static final AtomicReference<Instant> now=new AtomicReference<>(Instant.parse("2030-01-01T10:00:00Z"));
 static Clock clock(){return ((java.time.InstantSource) now::get).withZone(ZoneOffset.UTC);}
 ObjectMapper json=new ObjectMapper().findAndRegisterModules();
 AuthenticatedUserResource driverAuth,adminAuth,otherAuth,superAuth;
 SpotgoUserPrincipal driver,admin,other,superAdmin;
 Tenant tenant;
 ParkingZone zone;
 ParkingSpot spot,second;
 Vehicle vehicle,otherVehicle;
 Map<String,Object> rules(){return Map.of("tariff_rules",Map.of("period_minutes",60,"price_per_period",5,"rounding","CEILING"),
  "overstay_tolerance_minutes",5,"lock_duration_minutes",10,"allocation_rules",Map.of(),"coexistence_rules",List.of("Keep exits clear"));}
 SpotgoUserPrincipal principal(AuthenticatedUserResource auth){return authentication.authenticate(jwt.parseAccessToken(auth.accessToken()));}
 AuthenticatedUserResource register(String name){return iam.signUp(name+"@example.com","Password123!","TEST");}
 @BeforeEach void setup(){
  jdbc.update("UPDATE subscription_plans SET app_usage_price=30.00, price_per_spot=1.00 WHERE plan_code='TENANT_MONTHLY'");
  jdbc.update("UPDATE subscription_plans SET price=15.00, discount_percent=10 WHERE plan_code='DRIVER_MONTHLY'");
  jdbc.update("UPDATE subscription_plans SET price=160.00, discount_percent=15 WHERE plan_code='DRIVER_ANNUAL'");
  jdbc.update("DELETE FROM parking_staff_spot_assignments");
  jdbc.update("DELETE FROM parking_spot_reports");
  jdbc.update("DELETE FROM parking_staff");
  now.set(Instant.parse("2030-01-01T10:00:00Z"));

  for(String table:List.of("favorite_tenants","capacity_alerts","occupancy_alerts","occupancy_reports","capacity_snapshots","occupancy_conflicts","sensor_health_events","occupancy_readings","occupancy_sensors","billing_documents", "refunds","reservation_changes", "outstanding_balances", "additional_charges", "subscriptions", "payment_attempts", "parking_sessions","guest_parking_sessions","reservations","digital_parking_maps","floor_plans","parking_spots","parking_zones",
   "driver_classifications","digital_payments","audit_entries","sessions","credentials","role_assignments","passwordResetCodes","tenants","payment_tokens","vehicles","profiles","accounts")) jdbc.update("DELETE FROM "+table);
  superAuth=register("super");
  var sr=roles.findByAccountId(superAuth.accountId()).orElseThrow();sr.assign(UserRole.SUPER_ADMIN,null,Instant.EPOCH,null,AssignmentStatus.ACTIVE);roles.saveAndFlush(sr);
  superAdmin=principal(superAuth);
  tenant=commands.createTenant(superAdmin,"Parking Demo","Av Demo",Map.of("latitude",-12,"longitude",-77),Map.of("email","parking@example.com"),rules());
  adminAuth=register("admin");
  var ar=roles.findByAccountId(adminAuth.accountId()).orElseThrow();ar.assign(UserRole.PARKING_ADMIN,tenant.getId(),Instant.EPOCH,null,AssignmentStatus.ACTIVE);roles.saveAndFlush(ar);
  admin=principal(adminAuth);profiles.create(admin,"Ana","Demo","900000001");
  driverAuth=register("driver");driver=principal(driverAuth);
  var p=profiles.create(driver,"Juan","Demo","900000002");
  vehicle=vehicles.saveAndFlush(new Vehicle(p,"DEMO-1","Kia","Rio","Red"));
  otherAuth=register("other");other=principal(otherAuth);
  var op=profiles.create(other,"Sofia","Demo","900000003");
  otherVehicle=vehicles.saveAndFlush(new Vehicle(op,"DEMO-2","Toyota","Yaris","Blue"));
  zone=commands.createZone(admin,tenant.getId(),"Floor1-A",Map.of("reference","North"),"#2563EB");
  spot=commands.createSpot(admin,zone.getId(),"A-01","STANDARD",Map.of("covered",true));
  second=commands.createSpot(admin,zone.getId(),"A-02","STANDARD",Map.of());
 }
 Reservation reserve(){return commands.reserve(driver,spot.getId(),vehicle.getId(),now.get().plusSeconds(60),now.get().plusSeconds(5460));}
 void payment(UUID id,UUID profile,BigDecimal amount,String status){

    jdbc.update("INSERT INTO digital_payments(payment_id,profile_id,amount,status,operation_type,currency,idempotency_key,request_hash,first_seen_at,last_seen_at,result_reference,created_at) VALUES (?,?,?,?,?,'PEN',?,'fixture',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,'fixture',CURRENT_TIMESTAMP)",id,profile,amount,status,"RESERVATION",id.toString());
  jdbc.update("UPDATE reservations SET payment_id=? WHERE payment_id is null AND profile_id=? AND status='PENDING_PAYMENT'",id,vehicle.getProfileId());
 }
 HttpResponse<String> request(String method,String path,Object body,String token) throws Exception {
  var builder=HttpRequest.newBuilder(URI.create("http://localhost:"+port+path)).header("Content-Type","application/json");
  if(token!=null)builder.header("Authorization","Bearer "+token);
  builder.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
  try(var client=HttpClient.newHttpClient()){return client.send(builder.build(),HttpResponse.BodyHandlers.ofString());}
 }
 @Test void uploadedFloorPlanPublishesFiveRealSpotsAndRetiresOnlyUnusedSpots() throws Exception {
  var image=planImage(5);
  var preview=request("POST","/api/v1/floor-plans/preview",Map.of("image",image),adminAuth.accessToken());
  assertEquals(200,preview.statusCode(),preview.body());
  assertEquals(5,json.readTree(preview.body()).path("spots").size());

  var evCode=json.readTree(preview.body()).path("spots").get(1).path("code").asText();
  var body=Map.of("zoneId",zone.getId(),"expectedVersion",0,"image",image,"spotTypes",Map.of(evCode,List.of("EV","COVERED")));
  var published=request("POST","/api/v1/floor-plans/publish-image",body,adminAuth.accessToken());
  assertEquals(200,published.statusCode(),published.body());
  var result=json.readTree(published.body());
  assertEquals(1,result.path("version").asInt());
  var spots=queries.spots(driver,zone.getId());
  assertEquals(5,spots.size());
  var ev=spots.stream().filter(p->p.getCode().equals(evCode)).findFirst().orElseThrow();
  assertEquals("EV",ev.getSpotType());
  assertEquals(true,ev.getFeatures().get("ev_charger"));
  assertEquals(true,ev.getFeatures().get("covered"));
  var editTypesPath="/api/v1/floor-plans/zones/"+zone.getId()+"/spot-types";
  var edit=request("PUT",editTypesPath,Map.of("expectedVersion",1,"spotTypes",Map.of(evCode,"ACCESSIBLE")),adminAuth.accessToken());
  assertEquals(200,edit.statusCode(),edit.body());
  var edited=queries.spots(driver,zone.getId()).stream().filter(p->p.getId().equals(ev.getId())).findFirst().orElseThrow();
  assertEquals("ACCESSIBLE",edited.getSpotType());
  assertTrue(Boolean.TRUE.equals(edited.getFeatures().get("accessible")));
  assertFalse(edited.getFeatures().containsKey("ev_charger"));
  assertTrue(spots.stream().anyMatch(p->p.getId().equals(spot.getId())&&Boolean.TRUE.equals(p.getFeatures().get("covered"))));
  var elementIds=new HashSet<String>();
  result.path("elements").forEach(e->elementIds.add(e.path("spot_id").asText()));
  assertEquals(new HashSet<>(spots.stream().map(p->p.getId().toString()).toList()),elementIds);

  // Seeded plans have image bytes but may use a demo reference in storage.
  jdbc.update("UPDATE floor_plans SET file_reference = ? WHERE zone_id = ?", "demo://floor-plan/floor1-a", zone.getId());
  var current=request("GET","/api/v1/floor-plans/current?zoneId="+zone.getId(),null,adminAuth.accessToken());
  assertEquals(200,current.statusCode(),current.body());
  var currentPlan=json.readTree(current.body());
  assertTrue(currentPlan.path("hasImage").asBoolean());
  assertEquals(result.path("fileReference"),currentPlan.path("fileReference"));
  var imageRequest=HttpRequest.newBuilder(URI.create("http://localhost:"+port+currentPlan.path("fileReference").asText()))
      .header("Authorization","Bearer "+adminAuth.accessToken()).GET().build();
  try(var client=HttpClient.newHttpClient()){
   var downloaded=client.send(imageRequest,HttpResponse.BodyHandlers.ofByteArray());
   assertEquals(200,downloaded.statusCode());assertArrayEquals(image,downloaded.body());
  }

  var replace=Map.of("zoneId",zone.getId(),"expectedVersion",1,"image",planImage(1));
  var held=reserve();
  assertEquals(409,request("POST","/api/v1/floor-plans/publish-image",replace,adminAuth.accessToken()).statusCode());
  assertEquals(5,queries.spots(driver,zone.getId()).size());
  commands.cancel(driver,held.getId());
  jdbc.update("UPDATE reservations SET status='OVERSTAYED', start_at=?, end_at=? WHERE reservation_id=?",
   now.get().minusSeconds(7200).atOffset(ZoneOffset.UTC),now.get().minusSeconds(3600).atOffset(ZoneOffset.UTC),held.getId());
  commands.updateSpot(admin,second.getId(),"A-02","STANDARD",Map.of(),OperationalStatus.MAINTENANCE);
  assertEquals(409,request("POST","/api/v1/floor-plans/publish-image",replace,adminAuth.accessToken()).statusCode());
  commands.updateSpot(admin,second.getId(),"A-02","STANDARD",Map.of(),OperationalStatus.ACTIVE);
  var replaced=request("POST","/api/v1/floor-plans/publish-image",replace,adminAuth.accessToken());
  assertEquals(200,replaced.statusCode(),replaced.body());
  assertEquals(2,json.readTree(replaced.body()).path("version").asInt());
  assertEquals(List.of(spot.getId()),queries.spots(driver,zone.getId()).stream().map(ParkingSpot::getId).toList());
  assertEquals(5,jdbc.queryForObject("select count(*) from parking_spots where zone_id=?",Integer.class,zone.getId()));
  assertEquals(409,request("POST","/api/v1/floor-plans/publish-image",replace,adminAuth.accessToken()).statusCode());
 }

 @Test void createsZoneAndPublishesPlanTogether() throws Exception {
  var card=billing.registerToken(admin,"simulated-visa-4242");
  var membership=billing.subscriptionPayment(admin,"TENANT_MONTHLY",card.getId(),"new-floor-membership");
  billing.process(admin,membership.getId(),false);
  billing.reconcile(admin,membership.getId());
  var body=Map.of("newZone",Map.of("name","New floor","location",Map.of("address","Test"),"colorCode","#2563EB","status","ACTIVE","allowedProfileTypes",List.of("PRIVATE","EMPLOYEE","TAXI")),
      "expectedVersion",0,"image",planImage(5));
  var response=request("POST","/api/v1/floor-plans/publish-image",body,adminAuth.accessToken());
  assertEquals(200,response.statusCode(),response.body());
  var zoneId=UUID.fromString(json.readTree(response.body()).path("zoneId").asText());
  var savedSpots=queries.spots(driver,zoneId);
  assertEquals(5,savedSpots.size());
  assertTrue(savedSpots.stream().allMatch(s->s.getOperationalStatus()==OperationalStatus.INACTIVE));
  assertEquals("INITIATED",json.readTree(response.body()).path("billing").path("status").asText());
  assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM floor_plans WHERE zone_id=?",Integer.class,zoneId));
 }

 @Test void spotReportsPersistWorkerMaintenanceAndCriticalProblem() throws Exception {
  var base="/api/v1/spot-operations";
  var worker=request("POST",base+"/staff",Map.of("name","Test technician","role","TECHNICIAN"),adminAuth.accessToken());
  assertEquals(201,worker.statusCode(),worker.body());
  var workerId=json.readTree(worker.body()).path("id").asText();
  var report=request("POST",base+"/reports",Map.of("spotId",spot.getId(),"kind","MAINTENANCE","reason","ELECTRICAL","severity","MEDIUM","workerId",workerId),adminAuth.accessToken());
  assertEquals(201,report.statusCode(),report.body());
  var reportId=json.readTree(report.body()).path("id").asText();
  assertEquals(OperationalStatus.MAINTENANCE,commands.spot(spot.getId()).getOperationalStatus());
  assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM parking_spot_reports WHERE spot_id=? AND worker_id=?",Integer.class,spot.getId(),UUID.fromString(workerId)));
  var problem=request("POST",base+"/reports",Map.of("spotId",second.getId(),"kind","PROBLEM","reason","OTHER",
    "subject","Unauthorized occupancy","failureType","Unauthorized vehicle","severity","CRITICAL"),adminAuth.accessToken());
  assertEquals(201,problem.statusCode(),problem.body());
  assertEquals("CRITICAL",json.readTree(problem.body()).path("severity").asText());
  assertEquals("Unauthorized occupancy",json.readTree(problem.body()).path("subject").asText());
  assertEquals(403,request("GET",base+"/reports",null,driverAuth.accessToken()).statusCode());
  assertEquals(2,json.readTree(request("GET",base+"/reports",null,adminAuth.accessToken()).body()).size());
  var closed=request("POST",base+"/reports/"+reportId+"/close",Map.of("action","Repaired wiring"),adminAuth.accessToken());
  assertEquals(200,closed.statusCode(),closed.body());
  assertEquals(OperationalStatus.ACTIVE,commands.spot(spot.getId()).getOperationalStatus());
 }

 @Test void problemReportStartsAndClosesMaintenanceInTheSameRow() throws Exception {
  var base="/api/v1/spot-operations";
  var worker=request("POST",base+"/staff",Map.of("name","Maintenance technician","role","TECHNICIAN"),adminAuth.accessToken());
  assertEquals(201,worker.statusCode(),worker.body());
  var workerId=UUID.fromString(json.readTree(worker.body()).path("id").asText());
  var problem=request("POST",base+"/reports",Map.of("spotId",spot.getId(),"kind","PROBLEM",
      "reason","LEAK","failureType","Water leak","details","Water on floor","severity","HIGH"),adminAuth.accessToken());
  assertEquals(201,problem.statusCode(),problem.body());
  var reportId=UUID.fromString(json.readTree(problem.body()).path("id").asText());
  var reportPath=base+"/reports/"+reportId;
  var start=now.get().plusSeconds(60);
  var unavailable=queries.availability(driver,zone.getId(),start,start.plusSeconds(1800)).stream()
      .filter(item->item.spotId().equals(spot.getId())).findFirst().orElseThrow();
  assertFalse(unavailable.bookable());
  assertEquals("OPEN_PROBLEM_REPORT",unavailable.reason());
  assertThrows(ParkingException.class,this::reserve);
  now.set(now.get().plusSeconds(60));
  var started=request("POST",reportPath+"/maintenance",Map.of("workerId",workerId),adminAuth.accessToken());
  assertEquals(200,started.statusCode(),started.body());
  assertEquals("MAINTENANCE",json.readTree(started.body()).path("kind").asText());
  assertEquals(now.get().toString(),json.readTree(started.body()).path("maintenanceStartedAt").asText());
  assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM parking_spot_reports WHERE id=? AND worker_id=? AND details=? AND failure_type=?",Integer.class,reportId,workerId,"Water on floor","Water leak"));
  assertEquals(OperationalStatus.MAINTENANCE,commands.spot(spot.getId()).getOperationalStatus());
  assertThrows(ParkingException.class,this::reserve);
  var resolved=request("POST",reportPath+"/close",Map.of("action","Maintenance completed"),adminAuth.accessToken());
  assertEquals(200,resolved.statusCode(),resolved.body());
  assertNotNull(jdbc.queryForObject("SELECT closed_at FROM parking_spot_reports WHERE id=?",java.sql.Timestamp.class,reportId));
  assertEquals(OperationalStatus.ACTIVE,commands.spot(spot.getId()).getOperationalStatus());
  assertNotNull(reserve().getId());
 }

 @Test void driverReportsReachParkingAdminWithReservedSpot() throws Exception {
  var reservation=reserve();
  var path="/api/v1/spot-operations/driver-reports";
  var general=Map.of("reservationId",reservation.getId(),"subject","Ventilation",
      "details","Second floor extractor is not working");
  assertEquals(403,request("POST",path,general,otherAuth.accessToken()).statusCode());
  var response=request("POST",path,general,driverAuth.accessToken());
  assertEquals(201,response.statusCode(),response.body());
  assertEquals(spot.getId().toString(),json.readTree(response.body()).path("spotId").asText());
  assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM parking_spot_reports WHERE reservation_id=? AND spot_id=?",Integer.class,reservation.getId(),spot.getId()));
  var reports=request("GET","/api/v1/spot-operations/reports",null,adminAuth.accessToken());
  assertEquals(200,reports.statusCode(),reports.body());
  assertEquals(spot.getCode(),json.readTree(reports.body()).get(0).path("spotCode").asText());
  assertEquals(OperationalStatus.ACTIVE,commands.spot(spot.getId()).getOperationalStatus());
 }

 @Test void replacingPlanChargesGrowthFromTheLatestPublishedCount() throws Exception {
  var card=billing.registerToken(admin,"simulated-visa-4242");
  var membership=billing.subscriptionPayment(admin,"TENANT_MONTHLY",card.getId(),"replacement-membership");
  billing.process(admin,membership.getId(),false);
  billing.reconcile(admin,membership.getId());

  var image=planImage(2);
  var original=new com.yachiqo.spotgo.parking.infrastructure.imaging.FloorPlanDetector().detect(image);
  var first=original.spots().getFirst();
  var second=original.spots().getLast();
  var reduced=new com.yachiqo.spotgo.parking.infrastructure.imaging.FloorPlanDetector.Detection("image/png",List.of(first));
  var shrunk=commands.publishDetectedFloorPlan(admin,zone.getId(),null,0,image,reduced,Map.of());
  assertNull(shrunk.billing());
  assertEquals(1,billing.sensorLimit(tenant.getId()));
  assertEquals(new BigDecimal("32.00"),billing.reconcile(admin,membership.getId()).getAmount());

  var restored=commands.publishDetectedFloorPlan(admin,zone.getId(),null,1,image,original,Map.of());
  assertEquals(new BigDecimal("1.00"),restored.billing().amount());
  assertEquals(1,queries.spots(driver,zone.getId()).stream().filter(s->s.getOperationalStatus()==OperationalStatus.ACTIVE).count());
  billing.process(admin,restored.billing().paymentId(),false);
  billing.reconcile(admin,restored.billing().paymentId());

  var recoded=new com.yachiqo.spotgo.parking.infrastructure.imaging.FloorPlanDetector.Spot(
   "B-01",second.x(),second.y(),second.width(),second.height());
  var reused=new com.yachiqo.spotgo.parking.infrastructure.imaging.FloorPlanDetector.Detection("image/png",List.of(first,recoded));
  assertNull(commands.publishDetectedFloorPlan(admin,zone.getId(),null,2,image,reused,Map.of()).billing());
  var reusedSpot=queries.spots(driver,zone.getId()).stream().filter(s->s.getCode().equals("B-01")).findFirst().orElseThrow();
  assertEquals(OperationalStatus.ACTIVE,reusedSpot.getOperationalStatus());
  assertTrue(billing.spotLicensed(tenant.getId(),reusedSpot.getId()));

  var expanded=new com.yachiqo.spotgo.parking.infrastructure.imaging.FloorPlanDetector.Detection("image/png",List.of(first,recoded,second));
  var growth=commands.publishDetectedFloorPlan(admin,zone.getId(),null,3,image,expanded,Map.of());
  assertEquals(new BigDecimal("1.00"),growth.billing().amount());
  assertEquals("INITIATED",growth.billing().status());
  assertEquals(2,queries.spots(driver,zone.getId()).stream().filter(s->s.getOperationalStatus()==OperationalStatus.ACTIVE).count());
  assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM refunds",Integer.class));
 }

 private byte[] planImage(int count) throws Exception {
  var image=new java.awt.image.BufferedImage(320,160,java.awt.image.BufferedImage.TYPE_INT_RGB);
  var graphics=image.createGraphics();
  try{
   graphics.setColor(java.awt.Color.WHITE);graphics.fillRect(0,0,320,160);
   for(int i=0;i<count;i++){
    graphics.setColor(java.awt.Color.BLACK);graphics.fillRect(12+i*44,30,36,58);
    graphics.setColor(java.awt.Color.WHITE);graphics.fillRect(15+i*44,33,30,52);
   }
  }finally{graphics.dispose();}
  var stream=new java.io.ByteArrayOutputStream();
  javax.imageio.ImageIO.write(image,"png",stream);
  return stream.toByteArray();
 }

 @Test void seederLoadsNewParkingTablesAndJsonRules() throws Exception {
  new com.yachiqo.spotgo.shared.infrastructure.persistence.jpa.seeder.DbSeeder(jdbc,new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder()).run();
  var seeded=queries.tenant(UUID.fromString("00000000-0000-4000-8000-000000000021"));
  assertTrue(seeded.getRules().get("tariff_rules") instanceof Map);
  var demoTenantId=UUID.fromString("00000000-0000-4000-8000-000000000022");
  assertEquals("Miraflores Parking",queries.tenant(demoTenantId).getName());
  var demoZoneId=UUID.fromString("00000000-0000-4000-8000-000000000033");
  assertEquals(6,queries.spots(driver,demoZoneId).size());
  var seededMap=maps.findById(UUID.fromString("00000000-0000-4000-8000-000000000151")).orElseThrow();
  assertEquals(24,seededMap.getElements().size());
  assertEquals("CLOSED",jdbc.queryForObject("SELECT status FROM guest_parking_sessions WHERE guest_session_id=?",String.class,UUID.fromString("00000000-0000-4000-8000-000000000171")));
 }
 @Test void nativeUuidTablesAndRelationshipsArePresent(){
  for(String table:List.of("tenants","parking_zones","parking_spots","floor_plans","digital_parking_maps","reservations","parking_sessions","guest_parking_sessions"))
   assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE lower(table_name)=?",Integer.class,table));
  UUID zoneTenant=jdbc.queryForObject("SELECT tenant_id FROM parking_zones WHERE zone_id=?",UUID.class,zone.getId());assertEquals(tenant.getId(),zoneTenant);
  assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->jdbc.update("UPDATE parking_zones SET tenant_id=? WHERE zone_id=?",UUID.randomUUID(),zone.getId()));
 }
 @Test void createsPendingHalfHourReservationWithProportionalPrice(){
  var start=now.get().plusSeconds(60);
  var r=commands.reserve(driver,spot.getId(),vehicle.getId(),start,start.plusSeconds(1800));
  assertEquals(ReservationStatus.PENDING_PAYMENT,r.getStatus());assertNull(r.getPaymentId());
  assertEquals(vehicle.getProfileId(),r.getProfileId());assertEquals(tenant.getId(),r.getTenantId());
  assertEquals(new BigDecimal("2.50"),r.getAmount());assertEquals(now.get().plusSeconds(600),r.getLockExpiresAt());
 }
 @Test void ownershipAndTenantScopesAreEnforced(){
  assertThrows(org.springframework.security.access.AccessDeniedException.class,()->commands.reserve(other,spot.getId(),vehicle.getId(),now.get().plusSeconds(60),now.get().plusSeconds(3600)));
  var t2=commands.createTenant(superAdmin,"Otro","Demo",Map.of("latitude",0,"longitude",0),Map.of(),rules());
  assertThrows(org.springframework.security.access.AccessDeniedException.class,()->commands.createZone(admin,t2.getId(),"X",Map.of(),"#000000"));
  var r=reserve();assertThrows(org.springframework.security.access.AccessDeniedException.class,()->queries.reservation(other,r.getId()));
 }
 @Test void rejectsOverlapButAllowsAdjacentIntervals(){
  var r=reserve();
  assertThrows(ParkingException.class,()->commands.reserve(other,spot.getId(),otherVehicle.getId(),r.getStartAt(),r.getEndAt()));
  assertThrows(ParkingException.class,()->commands.reserve(driver,second.getId(),vehicle.getId(),r.getStartAt(),r.getEndAt()));
  assertNotNull(commands.reserve(other,spot.getId(),otherVehicle.getId(),r.getEndAt(),r.getEndAt().plusSeconds(3600)).getId());
 }
 @Test void concurrentReservationsCannotBothAcquireSameSpot() throws Exception {
  var from=now.get().plusSeconds(60);var to=from.plusSeconds(3600);
  try(var executor=Executors.newVirtualThreadPerTaskExecutor()){
   var gate=new CountDownLatch(1);
   var tasks=List.of(executor.submit(()->{gate.await();try{commands.reserve(driver,spot.getId(),vehicle.getId(),from,to);return true;}catch(ParkingException e){return false;}}),
    executor.submit(()->{gate.await();try{commands.reserve(other,spot.getId(),otherVehicle.getId(),from,to);return true;}catch(ParkingException e){return false;}}));
   gate.countDown();int accepted=0;for(var task:tasks)if(task.get(20,TimeUnit.SECONDS))accepted++;assertEquals(1,accepted);
  }
 }
 @Test void lockExpiresAndReleasesAvailability(){
  var r=reserve();now.set(now.get().plusSeconds(601));lifecycle.expireLocks();
  var expired=reservations.findById(r.getId()).orElseThrow();assertEquals(LockStatus.EXPIRED,expired.getLockStatus());assertEquals(ReservationStatus.CANCELLED,expired.getStatus());
  assertNotNull(commands.reserve(other,spot.getId(),otherVehicle.getId(),now.get().plusSeconds(60),now.get().plusSeconds(3660)));
 }
 @Test void cannotConfirmMissingBillingOrUnapprovedPayment(){
  var r=reserve();var id=UUID.randomUUID();
  assertEquals(409,assertThrows(ParkingException.class,()->commands.confirm(driver,r.getId(),id)).getStatusCode().value());
  payment(id,r.getProfileId(),r.getAmount(),"REJECTED");
  assertEquals(409,assertThrows(com.yachiqo.spotgo.billing.application.BillingException.class,()->commands.confirm(driver,r.getId(),id)).getStatusCode().value());
  assertEquals(ReservationStatus.PENDING_PAYMENT,reservations.findById(r.getId()).orElseThrow().getStatus());
 }
 @Test void confirmationRequiresMatchingOwnerAndAmount(){
  var r=reserve();UUID id=UUID.randomUUID();payment(id,otherVehicle.getProfileId(),r.getAmount(),"APPROVED");
  assertThrows(com.yachiqo.spotgo.billing.application.BillingException.class,()->commands.confirm(driver,r.getId(),id));
  jdbc.update("UPDATE digital_payments SET profile_id=?,amount=1 WHERE payment_id=?",r.getProfileId(),id);
  assertThrows(com.yachiqo.spotgo.billing.application.BillingException.class,()->commands.confirm(driver,r.getId(),id));
 }
 @Test void reservationPaymentAndParkingEntryExitFlow(){
  var r=reserve();UUID id=UUID.randomUUID();payment(id,r.getProfileId(),r.getAmount(),"APPROVED");
  assertEquals(ReservationStatus.RESERVED,commands.confirm(driver,r.getId(),id).getStatus());
  now.set(r.getStartAt());var s=commands.enter(admin,r.getId());assertNull(s.getExitAt());
  assertThrows(ParkingException.class,()->commands.enter(admin,r.getId()));
  now.set(r.getEndAt());var done=commands.exit(admin,s.getId());assertEquals(ParkingSessionStatus.COMPLETED,done.getStatus());
  assertEquals(ReservationStatus.COMPLETED,reservations.findById(r.getId()).orElseThrow().getStatus());
 }
 @Test void overstayMarksReservationAndCreatesBillingCharge(){
  var r=reserve();UUID id=UUID.randomUUID();payment(id,r.getProfileId(),r.getAmount(),"APPROVED");commands.confirm(driver,r.getId(),id);
  now.set(r.getStartAt());var s=commands.enter(admin,r.getId());now.set(r.getEndAt().plusSeconds(360));commands.exit(admin,s.getId());
  assertEquals(ReservationStatus.OVERSTAYED,reservations.findById(r.getId()).orElseThrow().getStatus());
  assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM additional_charges WHERE reservation_id=?",Integer.class,r.getId()));
 }
 @Test void cancellationReleasesSpotAndOnlyOwnerOrTenantAdminCanCancel(){
  var r=reserve();assertThrows(org.springframework.security.access.AccessDeniedException.class,()->commands.cancel(other,r.getId()));
  assertEquals(ReservationStatus.CANCELLED,commands.cancel(driver,r.getId()).getStatus());
  assertNotNull(commands.reserve(other,spot.getId(),otherVehicle.getId(),r.getStartAt(),r.getEndAt()));
 }
 @Test void guestFlowHasNoProfileAndCanRegularizePhysicalPayment(){
  assertThrows(ParkingException.class,()->commands.guestEnter(admin,spot.getId(),"abc-123",PhysicalPaymentMethod.CASH));
  doReturn("AVAILABLE").when(occupancy).physicalOccupancy(spot.getId());
  var g=commands.guestEnter(admin,spot.getId(),"abc-123",PhysicalPaymentMethod.CASH);
  assertNull(g.getExitAt());assertFalse(g.isPhysicalPaymentConfirmed());assertEquals("ABC-123",g.getManualPlate());
  assertThrows(ParkingException.class,()->commands.guestEnter(admin,spot.getId(),"otro",PhysicalPaymentMethod.POS));
  now.set(now.get().plusSeconds(5400));var exited=commands.guestExit(admin,g.getId(),false);
  assertEquals(new BigDecimal("7.50"),exited.getCalculatedAmount());assertEquals(GuestSessionStatus.PENDING_REVIEW,exited.getStatus());
  assertEquals(GuestSessionStatus.CLOSED,commands.guestPaid(admin,g.getId()).getStatus());
 }
 @Test void reservationOperatorDetailsAreScopedToTheParkingAdministrator() throws Exception {
  var reservation=reserve();
  var path="/api/v1/reservations/"+reservation.getId()+"/operator-details";
  var response=request("GET",path,null,adminAuth.accessToken());
  assertEquals(200,response.statusCode(),response.body());
  var details=json.readTree(response.body());
  assertEquals(vehicle.getPlate(),details.path("plate").asText());
  assertFalse(details.path("driverName").asText().isBlank());
  assertEquals(403,request("GET",path,null,driverAuth.accessToken()).statusCode());
 }
 @Test void inactiveSpotAndSuspendedTenantCannotBeReserved(){
  commands.updateSpot(admin,spot.getId(),"A-01","STANDARD",Map.of(),OperationalStatus.MAINTENANCE);
  assertThrows(ParkingException.class,this::reserve);
  commands.updateSpot(admin,spot.getId(),"A-01","STANDARD",Map.of(),OperationalStatus.ACTIVE);
  commands.updateTenant(superAdmin,tenant.getId(),"Demo","Demo",Map.of("latitude",0,"longitude",0),Map.of(),rules(),TenantStatus.SUSPENDED);
  assertThrows(ParkingException.class,this::reserve);
 }
 @Test void codesAreUniqueWithinZoneAndMayRepeatInOtherZones(){
  assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->commands.createSpot(admin,zone.getId(),"a-01","STANDARD",Map.of()));
  var z2=commands.createZone(admin,tenant.getId(),"Floor2-A",Map.of(),"#000000");
  assertNotNull(commands.createSpot(admin,z2.getId(),"A-01","STANDARD",Map.of()).getId());
 }
 @Test void floorPlansAndMapsEnforceZoneAndOnePublishedVersion(){
  var p=commands.createPlan(admin,zone.getId(),1,"demo/floor-plan.pdf");assertNull(p.getPublishedAt());
  var m1=commands.createMap(admin,p.getId(),1,List.of(Map.of("type","SPOT","spot_id",spot.getId().toString(),"x",0,"y",0)));
  assertThrows(ParkingException.class,()->commands.publishMap(admin,m1.getId(),false));
  commands.publishPlan(admin,p.getId(),false);commands.publishMap(admin,m1.getId(),false);
  var m2=commands.createMap(admin,p.getId(),2,List.of());commands.publishMap(admin,m2.getId(),false);
  assertEquals(1,maps.byPlan(p.getId()).stream().filter(m->m.getStatus()==PublicationStatus.PUBLISHED).count());
  assertThrows(ParkingException.class,()->commands.createPlan(admin,zone.getId(),1,"otro"));
 }
 @Test void mapCannotReferenceSpotFromAnotherZone(){
  var z2=commands.createZone(admin,tenant.getId(),"Otro",Map.of(),"#000000");var p=commands.createPlan(admin,z2.getId(),1,"demo");
  assertThrows(ParkingException.class,()->commands.createMap(admin,p.getId(),1,List.of(Map.of("type","SPOT","spot_id",spot.getId().toString()))));
 }
 @Test void driverReadsPublishedGeometryAndAllTimelineSlotsForAnAllowedFloor() throws Exception {
  var plan=commands.createPlan(admin,zone.getId(),1,"demo/floor-plan.png");
  var map=commands.createMap(admin,plan.getId(),1,List.of(Map.of("type","SPOT","spot_id",spot.getId().toString(),
   "code",spot.getCode(),"x",0.1,"y",0.2,"width",0.08,"height",0.16,"other","hidden")));
  var geometryPath="/api/v1/floor-plans/published-spots?zoneId="+zone.getId();
  var draft=request("GET",geometryPath,null,driverAuth.accessToken());
  assertEquals(200,draft.statusCode(),draft.body());
  assertEquals(0,json.readTree(draft.body()).size());
  commands.publishPlan(admin,plan.getId(),false);
  commands.publishMap(admin,map.getId(),false);
  var geometry=request("GET",geometryPath,null,driverAuth.accessToken());
  assertEquals(200,geometry.statusCode(),geometry.body());
  var element=json.readTree(geometry.body()).get(0);
  assertEquals(spot.getId().toString(),element.path("spot_id").asText());
  assertEquals(0.1,element.path("x").asDouble());
  assertFalse(element.has("other"));

  var reservation=reserve();
  var timeline="/api/v1/parking-spots/"+spot.getId()+"/timeline?zoneId="+zone.getId()+"&date=2030-01-01";
  var availability=request("GET",timeline,null,driverAuth.accessToken());
  assertEquals(200,availability.statusCode(),availability.body());
  var slots=json.readTree(availability.body());
  assertEquals(48,slots.size());
  assertFalse(slots.get(10).asBoolean());
  assertFalse(slots.get(11).asBoolean());
  var edit=request("GET",timeline+"&reservationId="+reservation.getId(),null,driverAuth.accessToken());
  assertEquals(200,edit.statusCode(),edit.body());
  assertTrue(json.readTree(edit.body()).get(11).asBoolean(),edit.body());
  assertEquals(403,request("GET",timeline+"&reservationId="+reservation.getId(),null,otherAuth.accessToken()).statusCode());

  commands.updateZone(admin,zone.getId(),zone.getName(),zone.getLocation(),zone.getColorCode(),zone.getStatus(),Set.of(DriverProfileType.TAXI));
  assertEquals(403,request("GET",geometryPath,null,driverAuth.accessToken()).statusCode());
  assertEquals(403,request("GET",timeline,null,driverAuth.accessToken()).statusCode());
 }
 @Test void availabilityIsDerivedAndDoesNotClaimPhysicalOccupancy(){
  var r=reserve();var available=queries.availability(driver,zone.getId(),r.getStartAt(),r.getEndAt());
  assertFalse(available.stream().filter(a->a.spotId().equals(spot.getId())).findFirst().orElseThrow().bookable());
  assertEquals("UNAVAILABLE",available.get(0).physicalOccupancy());
  assertEquals(OperationalStatus.ACTIVE,commands.spot(spot.getId()).getOperationalStatus());
 }
 @Test void driverProfileTypeFiltersZonesAndIsEnforcedForAvailabilityAndReservation(){
  commands.updateZone(admin,zone.getId(),zone.getName(),zone.getLocation(),zone.getColorCode(),zone.getStatus(),Set.of(DriverProfileType.TAXI));
  assertTrue(queries.zones(driver,tenant.getId()).isEmpty());
  assertThrows(org.springframework.security.access.AccessDeniedException.class,()->queries.availability(driver,zone.getId(),now.get().plusSeconds(60),now.get().plusSeconds(3600)));
  assertThrows(org.springframework.security.access.AccessDeniedException.class,this::reserve);

  profiles.assign(admin,tenant.getId(),profiles.driver(driver).getId(),DriverProfileType.TAXI);
  assertEquals(Set.of(DriverProfileType.TAXI),queries.zones(driver,tenant.getId()).getFirst().getAllowedProfileTypes());
  assertNotNull(reserve());
 }
 @Test void unconfiguredZoneAllowsAllDriverProfileTypesAndDefaultsToPrivate(){
  assertEquals(EnumSet.allOf(DriverProfileType.class),zone.getAllowedProfileTypes());
  assertNotNull(reserve());
 }
 @Test void zoneRequiresInfrastructureAndUpdateStillSupportsAllowedProfileTypes() throws Exception {
  var requestBody=Map.of("name","Taxi only","location",Map.of("reference","East"),"colorCode","#112233","allowedProfileTypes",List.of("TAXI"));
  var created=request("POST","/api/v1/parking-zones?tenantId="+tenant.getId(),requestBody,adminAuth.accessToken());
  assertEquals(409,created.statusCode());
  var update=new HashMap<>(requestBody);
  update.put("status","ACTIVE");
  var updated=request("PUT","/api/v1/parking-zones/"+zone.getId(),update,adminAuth.accessToken());
  assertEquals(200,updated.statusCode(),updated.body());
  var jsonZone=json.readTree(updated.body());assertEquals(List.of("TAXI"),json.convertValue(jsonZone.path("allowedProfileTypes"),List.class));
  var id=UUID.fromString(jsonZone.path("zoneId").asText());
  assertEquals(403,request("GET","/api/v1/parking-spots/availability?zoneId="+id+"&startAt="+now.get().plusSeconds(60)+"&endAt="+now.get().plusSeconds(3600),null,driverAuth.accessToken()).statusCode());
 }
 @Test void deletesOnlyAvailableZonesAndKeepsTheirDatabaseHistory() throws Exception {
  var path="/api/v1/parking-zones/"+zone.getId();
  assertEquals(403,request("DELETE",path,null,driverAuth.accessToken()).statusCode());
  doReturn("OCCUPIED").when(occupancy).physicalOccupancy(spot.getId());
  assertEquals(409,request("DELETE",path,null,adminAuth.accessToken()).statusCode());
  doReturn("AVAILABLE").when(occupancy).physicalOccupancy(spot.getId());
  doReturn("AVAILABLE").when(occupancy).physicalOccupancy(second.getId());
  var reservation=reserve();
  assertEquals(409,request("DELETE",path,null,adminAuth.accessToken()).statusCode());
  jdbc.update("UPDATE reservations SET status='CANCELLED' WHERE reservation_id=?",reservation.getId());
  assertEquals(204,request("DELETE",path,null,adminAuth.accessToken()).statusCode());
  assertTrue(queries.zones(admin,tenant.getId()).isEmpty());
  assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM parking_zones WHERE zone_id=? AND archived_at IS NOT NULL",
      Integer.class,zone.getId()));
  assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM reservations WHERE reservation_id=?",Integer.class,reservation.getId()));
 }
 @Test void swaggerAndHttpActuallyEnforceRoles() throws Exception {
  assertEquals(401,request("GET","/api/v1/reservations",null,null).statusCode());
  assertEquals(403,request("POST","/api/v1/parking-zones?tenantId="+tenant.getId(),Map.of("name","X","location",Map.of(),"colorCode","#000000"),driverAuth.accessToken()).statusCode());
  assertEquals(200,request("GET","/api/v1/parking-spots?zoneId="+zone.getId(),null,driverAuth.accessToken()).statusCode());
  var docs=request("GET","/v3/api-docs/03-parking",null,null);assertEquals(200,docs.statusCode());
  var paths=json.readTree(docs.body()).path("paths");
  for(String endpoint:List.of("tenants","parking-zones","parking-spots","floor-plans","digital-parking-maps","reservations","parking-sessions","guest-parking-sessions"))assertTrue(paths.has("/api/v1/"+endpoint),endpoint);
  assertFalse(paths.has("/api/v1/parkings"));assertFalse(paths.has("/api/v1/detectedSpots"));
 }
  @Test void invalidUuidAndIntervalProduce400() throws Exception {
  assertEquals(400,request("GET","/api/v1/parking-spots?zoneId=not-uuid",null,driverAuth.accessToken()).statusCode());
  assertEquals(400,request("POST","/api/v1/reservations",Map.of("spotId",spot.getId(),"vehicleId",vehicle.getId(),"startAt",now.get(),"endAt",now.get()),driverAuth.accessToken()).statusCode());
  }
  @Test void favoriteEndpointsPersistIdempotentlyAndEnforceOwnerScope() throws Exception {
   var body=Map.of("tenantId",tenant.getId());
   var created=request("POST","/api/v1/favorites",body,driverAuth.accessToken());
   assertEquals(201,created.statusCode());
   var favorite=json.readTree(created.body());
   var favoriteId=favorite.path("favoriteId").asText();
   assertFalse(favoriteId.isBlank());
   assertEquals(tenant.getId().toString(),favorite.path("tenantId").asText());

   var repeated=request("POST","/api/v1/favorites",body,driverAuth.accessToken());
   assertEquals(201,repeated.statusCode());
   assertEquals(favoriteId,json.readTree(repeated.body()).path("favoriteId").asText());
   assertEquals(1,json.readTree(request("GET","/api/v1/favorites",null,driverAuth.accessToken()).body()).size());
   assertEquals(0,json.readTree(request("GET","/api/v1/favorites",null,otherAuth.accessToken()).body()).size());

   assertEquals(404,request("DELETE","/api/v1/favorites/"+favoriteId,null,otherAuth.accessToken()).statusCode());
   assertEquals(204,request("DELETE","/api/v1/favorites/"+favoriteId,null,driverAuth.accessToken()).statusCode());
   assertEquals(0,json.readTree(request("GET","/api/v1/favorites",null,driverAuth.accessToken()).body()).size());
  }
 @Test void tariffsValidatePeriodAndRoundOnlyWhenNeeded(){
  var t=now.get();assertEquals(new BigDecimal("5.00"),ParkingTariffs.price(rules(),t,t.plusSeconds(3600)));
  assertEquals(new BigDecimal("5.00"),ParkingTariffs.price(rules(),t,t.plusSeconds(3601)));
  assertThrows(IllegalArgumentException.class,()->ParkingTariffs.validate(Map.of("tariff_rules",Map.of("period_minutes",0,"price_per_period",5))));
 }
 @Test void employeeScheduleBlocksOnlyItsAssignedHours() throws Exception {
  var base="/api/v1/spot-operations";
  var worker=request("POST",base+"/staff",Map.of("name","Ana","role","GENERAL","roleLabel","Security"),adminAuth.accessToken());
  assertEquals(201,worker.statusCode(),worker.body());
  var workerId=json.readTree(worker.body()).path("id").asText();
  assertEquals("Security",json.readTree(worker.body()).path("roleLabel").asText());
  var day=now.get().atZone(ZoneId.of("America/Lima")).getDayOfWeek().getValue();
  var body=Map.of("spotId",spot.getId(),"workerId",workerId,"days",List.of(day),"startMinute",300,"endMinute",360);
  var assignment=request("POST",base+"/staff-assignments",body,adminAuth.accessToken());
  assertEquals(201,assignment.statusCode(),assignment.body());
  var saved=json.readTree(assignment.body());
  assertTrue(saved.path("activeNow").asBoolean());
  var audit=request("GET","/api/v1/audit-entries/parking",null,adminAuth.accessToken());
  assertEquals(200,audit.statusCode(),audit.body());
  var auditEntries=json.readTree(audit.body()).path("entries");
  assertTrue(auditEntries.findValuesAsText("action").contains("parking.employee.spot_assigned"));
  assertTrue(auditEntries.findValuesAsText("spot_code").contains(spot.getCode()));
  assertEquals(409,request("POST",base+"/staff-assignments",body,adminAuth.accessToken()).statusCode());
  var updated=request("PUT",base+"/staff-assignments/"+saved.path("id").asText(),
      Map.of("spotId",spot.getId(),"workerId",workerId,"days",List.of(day),"startMinute",300,"endMinute",350),
      adminAuth.accessToken());
  assertEquals(200,updated.statusCode(),updated.body());
  var edited=json.readTree(updated.body());
  assertEquals(saved.path("id"),edited.path("id"));
  assertEquals(350,edited.path("endMinute").asInt());
  var earlier=now.get().plusSeconds(60);
  var condition=queries.availability(driver,zone.getId(),earlier,earlier.plusSeconds(900)).stream()
      .filter(item->item.spotId().equals(spot.getId())).findFirst().orElseThrow();
  assertEquals("EMPLOYEE_ASSIGNMENT",condition.reason());
  assertThrows(ParkingException.class,()->commands.reserve(driver,spot.getId(),vehicle.getId(),earlier,earlier.plusSeconds(900)));
  var later=now.get().plusSeconds(3600);
  assertNotNull(commands.reserve(driver,spot.getId(),vehicle.getId(),later,later.plusSeconds(1800)).getId());
  assertEquals(204,request("DELETE",base+"/staff-assignments/"+saved.path("id").asText(),null,adminAuth.accessToken()).statusCode());
  assertNotNull(commands.reserve(driver,spot.getId(),vehicle.getId(),earlier,earlier.plusSeconds(900)).getId());
 }

 @Test void monthlyPlanPricesAreSavedAndSharedByQuotes() throws Exception {
  String plan="/api/v1/subscriptions/plans/TENANT_MONTHLY";
  var prices=Map.of("appUsagePrice",new BigDecimal("42.50"),"pricePerSpot",new BigDecimal("1.25"));
  assertEquals(403,request("PUT",plan,prices,adminAuth.accessToken()).statusCode());
  assertEquals(400,request("PUT",plan,Map.of("appUsagePrice",0,"pricePerSpot",1),superAuth.accessToken()).statusCode());
  var saved=request("PUT",plan,prices,superAuth.accessToken());
  assertEquals(200,saved.statusCode(),saved.body());
  assertEquals(0,new BigDecimal("42.50").compareTo(jdbc.queryForObject(
   "SELECT app_usage_price FROM subscription_plans WHERE plan_code='TENANT_MONTHLY'",BigDecimal.class)));

  var estimated=request("GET",plan+"/estimate?parkingSpotCount=10",null,superAuth.accessToken());
  assertEquals(200,estimated.statusCode(),estimated.body());
  assertEquals(0,new BigDecimal("55.00").compareTo(json.readTree(estimated.body()).path("monthlyAmount").decimalValue()));
  var quoted=request("GET",plan+"/quote",null,adminAuth.accessToken());
  assertEquals(200,quoted.statusCode(),quoted.body());
  assertEquals(0,new BigDecimal("1.25").compareTo(json.readTree(quoted.body()).path("price_per_iot_device").decimalValue()));
  assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM audit_entries WHERE action='billing.tenant_plan.prices_updated'",Integer.class));
 }

 @Test void initializesDefaultCatalogWithoutOverwritingSavedPrices() {
  jdbc.update("DELETE FROM subscription_plans WHERE plan_code='TENANT_MONTHLY'");
  subscriptionCatalog.run(null);
  assertEquals(new BigDecimal("30.00"),jdbc.queryForObject(
      "SELECT app_usage_price FROM subscription_plans WHERE plan_code='TENANT_MONTHLY'",BigDecimal.class));
  assertEquals(new BigDecimal("1.00"),jdbc.queryForObject(
      "SELECT price_per_spot FROM subscription_plans WHERE plan_code='TENANT_MONTHLY'",BigDecimal.class));
  jdbc.update("UPDATE subscription_plans SET app_usage_price=45.00 WHERE plan_code='TENANT_MONTHLY'");
  subscriptionCatalog.run(null);
  assertEquals(new BigDecimal("45.00"),jdbc.queryForObject(
      "SELECT app_usage_price FROM subscription_plans WHERE plan_code='TENANT_MONTHLY'",BigDecimal.class));
 }

 @Test void driverPlanUpdatesAffectNewQuotesAndPreservePaidSubscriptions() throws Exception {
  String plans="/api/v1/subscriptions/plans";
  var catalog=request("GET",plans,null,superAuth.accessToken());
  assertEquals(200,catalog.statusCode(),catalog.body());
  assertEquals(3,json.readTree(catalog.body()).size());
  assertEquals(3,jdbc.queryForObject("SELECT count(*) FROM subscription_plans",Integer.class));

  var token=billing.registerToken(driver,"simulated-visa-4242");
  var payment=billing.subscriptionPayment(driver,"DRIVER_MONTHLY",token.getId(),"original-monthly-price");
  billing.process(driver,payment.getId(),false);
  billing.reconcile(driver,payment.getId());

  var monthly=Map.of("price",new BigDecimal("19.50"),"discountPercent",12);
  assertEquals(403,request("PUT",plans+"/DRIVER_MONTHLY",monthly,driverAuth.accessToken()).statusCode());
  assertEquals(400,request("PUT",plans+"/DRIVER_MONTHLY",Map.of("price",10,"discountPercent",12.5),superAuth.accessToken()).statusCode());
  var savedMonthly=request("PUT",plans+"/DRIVER_MONTHLY",monthly,superAuth.accessToken());
  assertEquals(200,savedMonthly.statusCode(),savedMonthly.body());
  var savedAnnual=request("PUT",plans+"/DRIVER_ANNUAL",Map.of("price",180,"discountPercent",20),superAuth.accessToken());
  assertEquals(200,savedAnnual.statusCode(),savedAnnual.body());

  var quoted=billing.subscriptionQuote(driver,"DRIVER_MONTHLY");
  assertEquals(new BigDecimal("19.50"),quoted.get("price"));
  assertEquals(12,quoted.get("discount_percent"));
  var annual=billing.subscriptionQuote(driver,"DRIVER_ANNUAL");
  assertEquals(new BigDecimal("180.00"),annual.get("price"));
  assertEquals(20,annual.get("discount_percent"));
  assertEquals(12,annual.get("billing_period_months"));

  var paid=request("GET","/api/v1/subscriptions",null,driverAuth.accessToken());
  assertEquals(200,paid.statusCode(),paid.body());
  var original=json.readTree(paid.body()).get(0).path("plan");
  assertEquals(0,new BigDecimal("15.00").compareTo(original.path("price").decimalValue()));
  assertEquals(10,original.path("discount_percent").asInt());
  assertEquals(new BigDecimal("15.00"),jdbc.queryForObject(
      "SELECT amount FROM digital_payments WHERE payment_id=?",BigDecimal.class,payment.getId()));
 }

 @Test void rucIsRegisteredBySuperAdminAndProtectedInBilling() throws Exception {
  var tenantBody=Map.of("name","RUC Example","address","Lima","coordinates",Map.of("latitude",0,"longitude",0),
      "contactData",Map.of("email","contact@example.com"),"rules",rules(),"ruc","20000000001");
  assertEquals(403,request("POST","/api/v1/tenants",tenantBody,adminAuth.accessToken()).statusCode());
  var created=request("POST","/api/v1/tenants",tenantBody,superAuth.accessToken());
  assertEquals(201,created.statusCode(),created.body());
  var createdId=UUID.fromString(json.readTree(created.body()).path("tenantId").asText());
  assertEquals("20000000001",jdbc.queryForObject("select ruc from tenants where tenant_id=?",String.class,createdId));
  var company=request("GET","/api/v1/tenants/"+createdId,null,superAuth.accessToken());
  assertEquals(200,company.statusCode(),company.body());
  assertEquals("20000000001",json.readTree(company.body()).path("ruc").asText());
  var parkingView=request("GET","/api/v1/tenants/"+createdId,null,driverAuth.accessToken());
  assertEquals(200,parkingView.statusCode(),parkingView.body());
  assertFalse(json.readTree(parkingView.body()).hasNonNull("ruc"));

  jdbc.update("update tenants set ruc=? where tenant_id=?","20000000001",tenant.getId());
  var path="/api/v1/business-billing";
  var details=Map.<String,Object>of("legalName","Empresa Demo","email","billing@example.com",
      "address","Lima","district","Lima","city","Lima");
  var updated=request("PUT",path,details,adminAuth.accessToken());
  assertEquals(200,updated.statusCode(),updated.body());
  assertEquals("20000000001",json.readTree(updated.body()).path("ruc").asText());
  var changed=new HashMap<>(details);
  changed.put("ruc","20000000002");
  assertEquals(403,request("PUT",path,changed,adminAuth.accessToken()).statusCode());
  var saved=request("GET",path,null,adminAuth.accessToken());
  assertEquals(200,saved.statusCode(),saved.body());
  assertEquals("20000000001",json.readTree(saved.body()).path("ruc").asText());
 }

 @Test void auditCapturesDriverReservationAndPersonalLanguageChange() throws Exception {
  var start=now.get().plusSeconds(60);
  var reservation=request("POST","/api/v1/reservations",Map.of("spotId",spot.getId(),"vehicleId",vehicle.getId(),
      "startAt",start.toString(),"endAt",start.plusSeconds(1800).toString()),driverAuth.accessToken());
  assertEquals(201,reservation.statusCode(),reservation.body());
  var language=request("POST","/api/v1/audit-entries/language",Map.of("before","en-US","after","es-419"),driverAuth.accessToken());
  assertEquals(204,language.statusCode(),language.body());
  assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM audit_entries WHERE action='app.language.changed' AND account_id=? AND tenant_id IS NULL",Integer.class,driver.getAccountId()));
  var history=request("GET","/api/v1/audit-entries/parking",null,adminAuth.accessToken());
  assertEquals(200,history.statusCode(),history.body());
  assertTrue(json.readTree(history.body()).path("entries").findValuesAsText("action").contains("parking.reservation.created"));
  assertFalse(history.body().contains("app.language.changed"));
  assertEquals(403,request("GET","/api/v1/audit-entries/parking",null,driverAuth.accessToken()).statusCode());
  var adminLanguage=request("POST","/api/v1/audit-entries/language",
      Map.of("before","en-US","after","es-419"),adminAuth.accessToken());
  assertEquals(204,adminLanguage.statusCode(),adminLanguage.body());
  var updatedHistory=request("GET","/api/v1/audit-entries/parking",null,adminAuth.accessToken());
  assertEquals(200,updatedHistory.statusCode(),updatedHistory.body());
  assertTrue(updatedHistory.body().contains("app.language.changed"));
  assertTrue(updatedHistory.body().contains("es-419"));
 }

 @Test void parkingAdminsShareFacilityContactDetails() throws Exception {
  var contacts=Map.of("email","info@example.test","phone","900000022",
      "web","https://parking.example.test","billing_details",Map.of("email","private@example.test"));
  var path="/api/v1/tenants/"+tenant.getId();
  var facilityRules=new HashMap<>(rules());
  facilityRules.put("district","Miraflores");
  var configured=request("PUT",path,Map.of("name","Parking Demo","address",tenant.getAddress(),
      "coordinates",Map.of("latitude",-12,"longitude",-77),"contactData",Map.of(),
      "rules",facilityRules,"status","ACTIVE"),superAuth.accessToken());
  assertEquals(200,configured.statusCode(),configured.body());
  var saved=request("PUT",path,Map.of("name","Parking Demo","address",tenant.getAddress(),
      "coordinates",Map.of("latitude",-12,"longitude",-77),"contactData",contacts,
      "rules",facilityRules,"status","ACTIVE"),adminAuth.accessToken());
  assertEquals(200,saved.statusCode(),saved.body());
  assertEquals("Miraflores",json.readTree(saved.body()).path("rules").path("district").asText());
  var role=roles.findByAccountId(otherAuth.accountId()).orElseThrow();
  role.assign(UserRole.PARKING_ADMIN,tenant.getId(),Instant.EPOCH,null,AssignmentStatus.ACTIVE);
  roles.saveAndFlush(role);
  var secondAdmin=request("GET",path,null,otherAuth.accessToken());
  assertEquals(200,secondAdmin.statusCode(),secondAdmin.body());
  var firstContact=json.readTree(saved.body()).path("contactData");
  assertEquals(firstContact,json.readTree(secondAdmin.body()).path("contactData"));
  assertEquals(3,firstContact.size());
  assertEquals("https://parking.example.test",firstContact.path("website").asText());
  assertEquals("info@example.test",firstContact.path("email").asText());
  assertEquals("900000022",firstContact.path("phone").asText());
 }

 @Test void tenantConfigurationControlsTheHoursForAllItsSpots() throws Exception {
  var updatedRules=new HashMap<>(rules());
  updatedRules.put("district","Miraflores");
  updatedRules.put("coexistence_rules",List.of("Keep emergency access clear."));
  updatedRules.put("operating_hours",Map.of("opens_at_minutes",360,"closes_at_minutes",480));
  var path="/api/v1/tenants/"+tenant.getId();
  var config=Map.of(
    "name","Parking Demo","address","Av. Larco, Miraflores","coordinates",Map.of("latitude",0,"longitude",0),
    "contactData",Map.of(),"rules",updatedRules,"status","ACTIVE");
  assertEquals(403,request("PUT",path,config,adminAuth.accessToken()).statusCode());
  var response=request("PUT",path,config,superAuth.accessToken());
  assertEquals(200,response.statusCode(),response.body());
  assertEquals(List.of("Keep emergency access clear."),queries.tenant(tenant.getId()).getRules().get("coexistence_rules"));
  var closedStart=now.get().plusSeconds(60);
  assertTrue(queries.availability(driver,zone.getId(),closedStart,closedStart.plusSeconds(1800)).stream()
      .allMatch(item->!item.bookable()&&"OUTSIDE_OPERATING_HOURS".equals(item.reason())));
  assertThrows(ParkingException.class,()->commands.reserve(driver,spot.getId(),vehicle.getId(),closedStart,closedStart.plusSeconds(1800)));
  var openStart=now.get().plusSeconds(3600);
  assertEquals(new BigDecimal("2.50"),commands.reserve(driver,spot.getId(),vehicle.getId(),openStart,openStart.plusSeconds(1800)).getAmount());
 }
}
