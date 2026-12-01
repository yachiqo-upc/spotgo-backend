package com.yachiqo.spotgo.iam.application;

import com.yachiqo.spotgo.iam.domain.model.aggregates.*;
import com.yachiqo.spotgo.iam.domain.model.valueobjects.*;
import com.yachiqo.spotgo.iam.infrastructure.persistence.jpa.repositories.*;
import com.yachiqo.spotgo.iam.infrastructure.security.SpotgoUserPrincipal;
import com.yachiqo.spotgo.iam.infrastructure.security.GoogleIdentityVerifier;
import com.yachiqo.spotgo.iam.interfaces.rest.resources.AuthenticatedUserResource;
import com.yachiqo.spotgo.profiles.application.internal.ProfilesManagementService;
import com.yachiqo.spotgo.profiles.infrastructure.persistence.jpa.repositories.ProfileRepository;
import com.yachiqo.spotgo.profiles.domain.model.valueobjects.DriverProfileType;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import java.net.URI;
import java.net.http.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties =
    "spring.datasource.url=jdbc:h2:mem:iam-integration;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;NON_KEYWORDS=VALUE,HOUR,ROWNUM,DAY")
@ActiveProfiles("test")
class AuthenticationServiceTest {
    @Autowired AuthenticationService service;
    @Autowired AccountAdministrationService administration;
    @Autowired SessionAuthenticationService authentication;
    @Autowired AccountRepository accounts;
    @Autowired CredentialRepository credentials;
    @Autowired RoleAssignmentRepository roles;
    @Autowired SessionRepository sessions;
    @Autowired AuditEntryRepository audits;
    @Autowired PasswordResetCodeRepository resets;
    @Autowired ProfileRepository profiles;
    @Autowired ProfilesManagementService profileService;
    @Autowired PasswordEncoder encoder;
    @Autowired JwtTokenService tokens;
    @Autowired JdbcTemplate jdbc;
    @Autowired Clock clock;
    @MockitoBean PasswordResetNotificationService notifications;
    @MockitoBean GoogleIdentityVerifier googleIdentityVerifier;
    @Value("${local.server.port}") int port;
    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach void clean() {
        for (String table : List.of("capacity_alerts","occupancy_alerts","occupancy_reports","capacity_snapshots","occupancy_conflicts","sensor_health_events","occupancy_readings","occupancy_sensors","billing_documents", "refunds","reservation_changes", "outstanding_balances", "additional_charges", "subscriptions", "payment_attempts", "parking_sessions", "guest_parking_sessions", "reservations", "digital_parking_maps", "floor_plans", "parking_spots", "parking_zones", "driver_classifications", "digital_payments", "audit_entries", "sessions",
                "credentials", "role_assignments", "passwordResetCodes", "tenants", "payment_tokens", "vehicles", "profiles", "accounts"))
            jdbc.update("DELETE FROM " + table);
        reset(notifications, googleIdentityVerifier);
    }
    private AuthenticatedUserResource register(String name) { return service.signUp(name + "@example.com", "Password123!", "TEST"); }
    private SpotgoUserPrincipal principal(AuthenticatedUserResource auth) { return authentication.authenticate(tokens.parseAccessToken(auth.accessToken())); }
    private HttpResponse<String> request(String method, String path, String body, String access) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).header("Content-Type", "application/json");
        if (access != null) builder.header("Authorization", "Bearer " + access);
        builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        try (var client = HttpClient.newHttpClient()) { return client.send(builder.build(), HttpResponse.BodyHandlers.ofString()); }
    }
    private AuthenticatedUserResource superUser() {
        var auth = register("super");
        var role = roles.findByAccountId(auth.accountId()).orElseThrow();
        role.assign(UserRole.SUPER_ADMIN, null, Instant.EPOCH, null, AssignmentStatus.ACTIVE);
        roles.saveAndFlush(role);
        return auth;
    }
    private UUID parking(UUID adminId) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO tenants(tenant_id,name,status,address,coordinates,contact_data,rules,created_at,updated_at) VALUES (?,?,'ACTIVE',?,'{}','{}','{}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)", id, "Demo", "Av Demo");
        return id;
    }

    @Autowired org.springframework.context.ApplicationContext context;

    @Test void onlyTheConfiguredAccountAndSessionAuthenticationIsAvailable() {
        assertTrue(context.getBeansOfType(org.springframework.security.core.userdetails.UserDetailsService.class).isEmpty());
        assertNotNull(context.getBean(AuthenticationService.class));
        assertNotNull(context.getBean(SessionAuthenticationService.class));
    }
    @Test void registrationSeparatesAccountPasswordRoleAndSessionWithNativeUuids() {
        var auth = register("juan");
        assertEquals(UserRole.DRIVER, auth.role());
        assertNotNull(auth.accountId()); assertNotNull(auth.sessionId());
        assertEquals("juan@example.com", accounts.findById(auth.accountId()).orElseThrow().getEmail());
        assertFalse(profiles.existsByAccountId(auth.accountId()));
        var credential = credentials.findAllByAccountId(auth.accountId()).get(0);
        assertTrue(encoder.matches("Password123!", credential.getSecretHash()));
        assertNotEquals("Password123!", credential.getSecretHash());
        var session = sessions.findById(auth.sessionId()).orElseThrow();
        assertEquals(AuthenticationService.hashRefreshToken(auth.refreshToken()), session.getRefreshTokenHash());
        assertNotEquals(auth.refreshToken(), session.getRefreshTokenHash());
        assertNull(session.getRevokedAt());
        assertNull(roles.findByAccountId(auth.accountId()).orElseThrow().getTenantId());
        assertEquals(1, audits.count());
    }

    @Test void signInNormalizesEmailAndUpdatesCredentialLastUse() {
        register("juan");
        var auth = service.signIn(" JUAN@EXAMPLE.COM ", "Password123!", "TEST");
        assertEquals(UserRole.DRIVER, auth.role());
        assertNotNull(credentials.findAllByAccountId(auth.accountId()).get(0).getLastUsedAt());
        assertEquals(2, sessions.count());
    }

    @Test void routineSessionActionsDoNotCreateAuditEntries() {
        var registered = register("juan");
        var auth = service.signIn(registered.email(), "Password123!", "TEST");
        assertEquals(401, assertThrows(IamException.class,
                () -> service.signIn("unknown@example.com", "Wrong123!", "TEST")).getStatusCode().value());
        var refreshed = service.refresh(auth.refreshToken(), "TEST");
        assertThrows(IamException.class, () -> service.refresh(auth.refreshToken(), "TEST"));
        service.signOut(principal(refreshed), "TEST");
        assertEquals(List.of("SIGN_UP"), audits.findAll().stream().map(AuditEntry::getAction).toList());
    }

    @Test void duplicateEmailIs409() {
        register("juan");
        assertEquals(409, assertThrows(IamException.class, () -> register("juan")).getStatusCode().value());
        assertEquals(1, accounts.count()); assertEquals(1, credentials.count());
    }

    @Test void refreshRotatesTokenKeepsSessionAndRejectsReusingOldToken() {
        var first = register("juan");
        var next = service.refresh(first.refreshToken(), "TEST");
        assertEquals(first.sessionId(), next.sessionId());
        assertEquals(first.refreshExpiresAt(), next.refreshExpiresAt());
        assertNotEquals(first.refreshToken(), next.refreshToken());
        assertEquals(1, sessions.count());
        assertEquals(401, assertThrows(IamException.class, () -> service.refresh(first.refreshToken(), "TEST")).getStatusCode().value());
        assertEquals(UserRole.DRIVER, principal(next).getRole());
    }

    @Test void concurrentRefreshOnlyAcceptsOneUseOfTheToken() throws Exception {
        var auth = register("juan");
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            Callable<Boolean> renewal = () -> {
                start.await();
                try { service.refresh(auth.refreshToken(), "TEST"); return true; }
                catch (IamException rejected) { return false; }
            };
            var one = executor.submit(renewal); var two = executor.submit(renewal); start.countDown();
            assertNotEquals(one.get(15, TimeUnit.SECONDS), two.get(15, TimeUnit.SECONDS));
        }
    }

    @Test void signOutRejectsBothExistingAccessAndRefreshTokens() throws Exception {
        var auth = register("juan");
        service.signOut(principal(auth), "TEST");
        assertEquals(401, request("GET", "/api/v1/accounts/me", null, auth.accessToken()).statusCode());
        assertThrows(IamException.class, () -> service.refresh(auth.refreshToken(), "TEST"));
        assertNotNull(sessions.findById(auth.sessionId()).orElseThrow().getRevokedAt());
    }

    @Test void expiredSessionRejectsAccessAndRefreshEvenWithSignedJwt() throws Exception {
        var auth = register("juan");
        jdbc.update("UPDATE sessions SET created_at=?, expires_at=? WHERE session_id=?",
            Timestamp.from(clock.instant().minusSeconds(172800)), Timestamp.from(clock.instant().minusSeconds(86400)), auth.sessionId());
        assertEquals(401, request("GET", "/api/v1/accounts/me", null, auth.accessToken()).statusCode());
        assertThrows(IamException.class, () -> service.refresh(auth.refreshToken(), "TEST"));
    }

    @Test void driverCannotListAccountsOrGrantTheirOwnPrivilegedRole() throws Exception {
        var auth = register("juan");
        assertEquals(403, request("GET", "/api/v1/accounts", null, auth.accessToken()).statusCode());
        assertEquals(403, request("PUT", "/api/v1/accounts/" + auth.accountId() + "/role",
            "{\"roleType\":\"SUPER_ADMIN\"}", auth.accessToken()).statusCode());
        assertEquals(UserRole.DRIVER, roles.findByAccountId(auth.accountId()).orElseThrow().getRoleType());
    }

    @Test void roleChangesAreReadFromDatabaseRatherThanTrustingOldJwtClaims() throws Exception {
        var admin = superUser();
        var driver = register("juan");
        assertEquals(200, request("GET", "/api/v1/accounts", null, admin.accessToken()).statusCode());
        UUID tenant = parking(driver.accountId());
        administration.assign(principal(admin), driver.accountId(), UserRole.PARKING_ADMIN, tenant, null, null, null, "TEST");
        assertEquals(UserRole.PARKING_ADMIN, principal(driver).getRole());
        assertEquals(tenant, principal(driver).getTenantId());
        assertEquals(403, request("GET", "/api/v1/vehicles", null, driver.accessToken()).statusCode());
        assertEquals(1, roles.findAll().stream().filter(r -> r.getAccountId().equals(driver.accountId())).count());
    }

    @Test void expiredOrDisabledRoleDoesNotGrantPermissions() throws Exception {
        var auth = register("juan");
        var role = roles.findByAccountId(auth.accountId()).orElseThrow();
        role.assign(UserRole.DRIVER, null, clock.instant().minusSeconds(100), clock.instant().minusSeconds(1), AssignmentStatus.ACTIVE);
        roles.saveAndFlush(role);
        assertNull(principal(auth).getRole());
        assertEquals(403, request("GET", "/api/v1/vehicles", null, auth.accessToken()).statusCode());
        assertEquals(200, request("GET", "/api/v1/accounts/me", null, auth.accessToken()).statusCode());
    }

    @Test void suspendedAccountCannotUseItsTokensOrLogin() throws Exception {
        var admin = superUser(); var user = register("juan");
        administration.status(principal(admin), user.accountId(), AccountStatus.SUSPENDED, "TEST");
        assertEquals(401, request("GET", "/api/v1/accounts/me", null, user.accessToken()).statusCode());
        assertThrows(IamException.class, () -> service.signIn(user.email(), "Password123!", "TEST"));
        assertThrows(IamException.class, () -> service.refresh(user.refreshToken(), "TEST"));
    }

    @Test void changingPasswordRevokesEverySessionAndInvalidatesOldPassword() throws Exception {
        var first = register("juan"); var second = service.signIn(first.email(), "Password123!", "TEST");
        service.updatePassword(principal(first), "Password123!", "NewPassword123!", "TEST");
        assertEquals(401, request("GET", "/api/v1/accounts/me", null, second.accessToken()).statusCode());
        assertThrows(IamException.class, () -> service.signIn(first.email(), "Password123!", "TEST"));
        assertNotNull(service.signIn(first.email(), "NewPassword123!", "TEST").accessToken());
        assertTrue(sessions.findAll().stream().filter(s -> s.getStatus() == SessionStatus.REVOKED).count() >= 2);
    }

    @Test void resetCodeIsHashedFailedAttemptsPersistAndSuccessfulCodeIsSingleUse() {
        var auth = register("juan");
        service.requestPasswordReset(auth.email(), "TEST");
        var captor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(notifications).sendPasswordResetCode(eq(auth.email()), captor.capture());
        String code = captor.getValue();
        assertNotEquals(code, resets.findByEmail(auth.email()).orElseThrow().getCodeHash());
        assertThrows(IamException.class, () -> service.confirmPasswordReset(auth.email(), "wrong-code", "NewPassword123!", "TEST"));
        assertEquals(1, resets.findByEmail(auth.email()).orElseThrow().getAttempts());
        service.confirmPasswordReset(auth.email(), code, "NewPassword123!", "TEST");
        assertNotNull(resets.findByEmail(auth.email()).orElseThrow().getUsedAt());
        assertThrows(IamException.class, () -> service.confirmPasswordReset(auth.email(), code, "OtherPassword123!", "TEST"));
        assertThrows(IamException.class, () -> service.refresh(auth.refreshToken(), "TEST"));
        assertNotNull(service.signIn(auth.email(), "NewPassword123!", "TEST").accessToken());
    }

    @Test void unknownResetRequestDoesNotDiscloseAccountOrSendMail() {
        assertDoesNotThrow(() -> service.requestPasswordReset("missing@example.com", "TEST"));
        verifyNoInteractions(notifications);
        assertNull(audits.findAll().get(0).getAccountId());
    }

    @Test void sessionsCannotBeRevokedByAnotherAccountAndDoNotExposeTokenHashes() throws Exception {
        var one = register("juan"); var other = register("ana");
        assertEquals(403, request("DELETE", "/api/v1/sessions/" + other.sessionId(), null, one.accessToken()).statusCode());
        var response = request("GET", "/api/v1/sessions/me", null, one.accessToken());
        assertEquals(200, response.statusCode());
        assertFalse(response.body().contains("refreshTokenHash"));
        assertFalse(response.body().contains(one.refreshToken()));
        assertEquals(one.sessionId().toString(), json.readTree(response.body()).get(0).path("id").asText());
    }

    @Test void accountAndProfileAreLinkedByAForeignKeyAndClassificationUsesCurrentRoleScope() {
        var driver = register("juan"); var admin = superUser(); var parkingAdmin = register("ana");
        UUID tenant = parking(parkingAdmin.accountId());
        administration.assign(principal(admin), parkingAdmin.accountId(), UserRole.PARKING_ADMIN, tenant, null, null, null, "TEST");
        var driverProfile = profileService.create(principal(driver), "Juan", "Demo", "999");
        var adminProfile = profileService.create(principal(parkingAdmin), "Ana", "Demo", "888");
        var classification = profileService.assign(principal(parkingAdmin), tenant, driverProfile.getId(), null);
        assertEquals(DriverProfileType.PRIVATE, classification.getProfileType());
        assertEquals(adminProfile.getId(), classification.getAssignedById());
    }

    @Test void databaseEnforcesUniqueAccountRoleAndCredentialMethodRequirements() {
        var auth = register("juan");
        var account = accounts.findById(auth.accountId()).orElseThrow();
        assertThrows(DataIntegrityViolationException.class, () -> roles.saveAndFlush(
            new RoleAssignment(account, UserRole.SUPER_ADMIN, null, Instant.EPOCH, null, AssignmentStatus.ACTIVE)));
        var google = credentials.saveAndFlush(Credential.google(account, "verified-google-subject-demo"));
        assertNull(google.getSecretHash()); assertNotNull(google.getExternalSubject());
        var invalid = Credential.password(account, encoder.encode("Password123!"));
        ReflectionTestUtils.setField(invalid, "secretHash", null);
        assertThrows(DataIntegrityViolationException.class, () -> credentials.saveAndFlush(invalid));
    }

    @Test void googleIdTokenCreatesDriverAndRepeatedSignInUsesTheVerifiedSubject() throws Exception {
        when(googleIdentityVerifier.verify("verified-token"))
                .thenReturn(new GoogleIdentity("google-subject-1", "google@example.com"));
        String body = json.writeValueAsString(Map.of("idToken", "verified-token"));

        var first = request("POST", "/api/v1/authentication/google", body, null);
        assertEquals(200, first.statusCode());
        var firstUser = json.readTree(first.body());
        UUID accountId = UUID.fromString(firstUser.path("accountId").asText());
        assertEquals("google@example.com", accounts.findById(accountId).orElseThrow().getEmail());
        assertEquals(UserRole.DRIVER, roles.findByAccountId(accountId).orElseThrow().getRoleType());
        var credential = credentials.findGoogleByExternalSubject("google-subject-1").orElseThrow();
        assertEquals(accountId, credential.getAccountId());
        assertNull(credential.getSecretHash());

        var second = request("POST", "/api/v1/authentication/google", body, null);
        assertEquals(200, second.statusCode());
        assertEquals(accountId.toString(), json.readTree(second.body()).path("accountId").asText());
        assertNotEquals(firstUser.path("sessionId").asText(), json.readTree(second.body()).path("sessionId").asText());
        assertEquals(1, accounts.count());
    }

    @Test void googleEmailCollisionRequiresLinkingFromTheAuthenticatedAccount() throws Exception {
        var existing = register("existing");
        when(googleIdentityVerifier.verify("verified-token"))
                .thenReturn(new GoogleIdentity("different-google-subject", "existing@example.com"));
        String body = json.writeValueAsString(Map.of("idToken", "verified-token"));

        var response = request("POST", "/api/v1/authentication/google", body, null);
        assertEquals(409, response.statusCode());
        assertTrue(credentials.findAllByAccountId(existing.accountId()).stream()
                .noneMatch(c -> c.getAuthenticationMethod() == AuthenticationMethod.GOOGLE));
        assertEquals(1, accounts.count());
    }

    @Test void authenticatedAccountCanLinkGoogleWithoutEmailBasedMerging() throws Exception {
        var existing = register("link");
        when(googleIdentityVerifier.verify("verified-token"))
                .thenReturn(new GoogleIdentity("link-google-subject", "link@example.com"));
        String body = json.writeValueAsString(Map.of("idToken", "verified-token"));

        var linked = request("POST", "/api/v1/authentication/google/link", body, existing.accessToken());
        assertEquals(204, linked.statusCode());
        assertEquals(existing.accountId(), credentials.findGoogleByExternalSubject("link-google-subject").orElseThrow().getAccountId());

        var signedIn = request("POST", "/api/v1/authentication/google", body, null);
        assertEquals(200, signedIn.statusCode());
        assertEquals(existing.accountId().toString(), json.readTree(signedIn.body()).path("accountId").asText());
        assertEquals(1, accounts.count());
    }

    @Test void superAdminCanOnboardTenantAndProvisionMoreAdminAccountsWithInvitations() throws Exception {
        var superAdmin = superUser();
        var tenantBody = Map.of(
                "tenant", Map.of("name", "North Parking", "address", "Av. Demo 100",
                        "coordinates", Map.of("latitude", -12.0464, "longitude", -77.0428),
                        "ruc", "20000000001",
                        "contactData", Map.of("email", "parking@example.com", "website", "parking.example.test"),
                        "rules", Map.of("tariff_rules", Map.of("period_minutes", 60, "price_per_period", 5),
                                "lock_duration_minutes", 10, "overstay_tolerance_minutes", 5)),
                "parkingAdmin", Map.of("email", "admin.one@example.com", "firstName", "Ana",
                        "lastName", "Admin", "phone", "900000001"));
        var onboarded = request("POST", "/api/v1/tenants/onboard", json.writeValueAsString(tenantBody), superAdmin.accessToken());
        assertEquals(201, onboarded.statusCode(), onboarded.body());
        var response = json.readTree(onboarded.body());
        UUID tenantId = UUID.fromString(response.path("tenant").path("tenantId").asText());
        assertEquals("20000000001", jdbc.queryForObject("SELECT ruc FROM tenants WHERE tenant_id = ?", String.class, tenantId));
        assertEquals("parking.example.test", response.path("tenant").path("contactData").path("website").asText());
        UUID adminAccountId = UUID.fromString(response.path("parkingAdmin").path("id").asText());
        assertEquals(UserRole.PARKING_ADMIN, roles.findByAccountId(adminAccountId).orElseThrow().getRoleType());
        assertEquals(tenantId, roles.findByAccountId(adminAccountId).orElseThrow().getTenantId());
        assertTrue(profiles.existsByAccountId(adminAccountId));
        assertEquals(adminAccountId.toString(), response.path("profile").path("accountId").asText());

        var setupCode = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(notifications).sendAccountInvitationCode(eq("admin.one@example.com"), setupCode.capture());
        var passwordSet = request("POST", "/api/v1/authentication/password-reset/confirm",
                json.writeValueAsString(Map.of("email", "admin.one@example.com", "code", setupCode.getValue(),
                        "newPassword", "ParkingAdmin123!")), null);
        assertEquals(204, passwordSet.statusCode(), passwordSet.body());
        assertEquals(UserRole.PARKING_ADMIN,
                service.signIn("admin.one@example.com", "ParkingAdmin123!", "TEST").role());

        var secondAdmin = request("POST", "/api/v1/accounts/parking-admin",
                json.writeValueAsString(Map.of("tenantId", tenantId, "email", "admin.two@example.com",
                        "firstName", "Luis", "lastName", "Admin", "phone", "900000002")), superAdmin.accessToken());
        assertEquals(201, secondAdmin.statusCode(), secondAdmin.body());
        var second = json.readTree(secondAdmin.body());
        UUID secondAccountId = UUID.fromString(second.path("account").path("id").asText());
        assertEquals(tenantId, roles.findByAccountId(secondAccountId).orElseThrow().getTenantId());
        assertTrue(profiles.existsByAccountId(secondAccountId));
        verify(notifications).sendAccountInvitationCode(eq("admin.two@example.com"), anyString());
        assertEquals(3, accounts.count());
    }

    @Test void onlySuperAdminCanInviteAnotherSuperAdminAndTheCodeIsSingleUse() throws Exception {
        var driver = register("driver");
        var administrator = superUser();
        var email = "new.super@example.com";
        var body = json.writeValueAsString(Map.of("email", email));
        var path = "/api/v1/accounts/super-admin";

        assertEquals(401, request("POST", path, body, null).statusCode());
        assertEquals(403, request("POST", path, body, driver.accessToken()).statusCode());
        var created = request("POST", path, body, administrator.accessToken());
        assertEquals(201, created.statusCode(), created.body());
        var id = UUID.fromString(json.readTree(created.body()).path("id").asText());
        var role = roles.findByAccountId(id).orElseThrow();
        assertEquals(UserRole.SUPER_ADMIN, role.getRoleType());
        assertNull(role.getTenantId());
        assertEquals(409, request("POST", path, body, administrator.accessToken()).statusCode());

        var code = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(notifications).sendAccountInvitationCode(eq(email), code.capture());
        var password = "NewSuperAdmin123!";
        var setup = json.writeValueAsString(Map.of("email", email, "code", code.getValue(),
                "newPassword", password));
        var confirm = "/api/v1/authentication/password-reset/confirm";
        assertEquals(204, request("POST", confirm, setup, null).statusCode());
        assertEquals(UserRole.SUPER_ADMIN, service.signIn(email, password, "TEST").role());
        assertEquals(400, request("POST", confirm, setup, null).statusCode());
    }

    @Test void superAdminInvitationRollsBackWhenEmailCannotBeSent() throws Exception {
        var administrator = superUser();
        var email = "failed.super@example.com";
        doThrow(new IllegalStateException("Resend unavailable"))
                .when(notifications).sendAccountInvitationCode(eq(email), anyString());

        var response = request("POST", "/api/v1/accounts/super-admin",
                json.writeValueAsString(Map.of("email", email)), administrator.accessToken());

        assertEquals(503, response.statusCode(), response.body());
        assertFalse(accounts.existsByEmail(email));
        assertEquals(1, roles.count());
        assertEquals(0, resets.count());
    }

    @Test void tenantOnboardingRollsBackWhenInvitationCannotBeSent() throws Exception {
        var superAdmin = superUser();
        doThrow(new IllegalStateException("Resend unavailable"))
                .when(notifications).sendAccountInvitationCode(eq("admin.fail@example.com"), anyString());
        var tenantBody = Map.of(
                "tenant", Map.of("name", "Rollback Parking", "address", "Av. Demo 200",
                        "coordinates", Map.of("latitude", -12.0464, "longitude", -77.0428),
                        "ruc", "20000000019",
                        "contactData", Map.of("email", "rollback@example.com"),
                        "rules", Map.of("tariff_rules", Map.of("period_minutes", 60, "price_per_period", 5))),
                "parkingAdmin", Map.of("email", "admin.fail@example.com", "firstName", "Eva",
                        "lastName", "Admin", "phone", "900000003"));

        var response = request("POST", "/api/v1/tenants/onboard", json.writeValueAsString(tenantBody), superAdmin.accessToken());
        assertEquals(503, response.statusCode(), response.body());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM tenants", Integer.class));
        assertEquals(1, accounts.count());
        assertEquals(1, roles.count());
        assertEquals(0, profiles.count());
        assertEquals(0, resets.count());
    }

    @Test void auditIsRestrictedToSuperAdminAndContainsSecurityEventsWithoutPasswords() throws Exception {
        var driver = register("juan"); var admin = superUser();
        assertEquals(403, request("GET", "/api/v1/audit-entries", null, driver.accessToken()).statusCode());
        var response = request("GET", "/api/v1/audit-entries", null, admin.accessToken());
        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("SIGN_UP"));
        assertFalse(response.body().contains("Password123!"));
        assertFalse(response.body().contains(driver.refreshToken()));
    }

    @Test void filteredAuditPagesStartWithNewestMatchingEntries() throws Exception {
        var administrator = superUser();
        var account = accounts.findById(administrator.accountId()).orElseThrow();
        String action = "QA_ACCOUNT_REVIEW";
        var last = Instant.parse("2026-11-30T18:12:00Z");
        audits.save(new AuditEntry(account, action, "SUCCESS", "TEST", last));
        audits.save(new AuditEntry(account, action, "SUCCESS", "TEST", last.minusSeconds(60)));

        audits.save(new AuditEntry(account, action, "FAILURE", "TEST", last.plusSeconds(60)));
        for (String sessionAction : List.of("SIGN_IN", "GOOGLE_SIGN_IN", "SIGN_OUT", "TOKEN_REFRESH")) {
            audits.save(new AuditEntry(account, sessionAction, "FAILURE", "TEST", last.plusSeconds(120)));
        }
        var failures = request("GET", "/api/v1/audit-entries?result=FAILURE&size=1", null, administrator.accessToken());
        assertEquals(200, failures.statusCode(), failures.body());
        var failurePage = json.readTree(failures.body());
        assertEquals(1, failurePage.path("totalElements").asInt());
        assertEquals(action, failurePage.path("content").get(0).path("action").asText());

        String path = "/api/v1/audit-entries?action=" + action + "&result=SUCCESS&size=1";
        var first = request("GET", path, null, administrator.accessToken());
        assertEquals(200, first.statusCode(), first.body());
        assertEquals(last.toString(), json.readTree(first.body()).path("content").get(0).path("occurredAt").asText());
        var second = request("GET", path + "&page=1", null, administrator.accessToken());
        assertEquals(200, second.statusCode(), second.body());
        assertEquals(last.minusSeconds(60).toString(),
                json.readTree(second.body()).path("content").get(0).path("occurredAt").asText());
    }

    @Test void seederUsesTheRealIamTablesAndDemoRolesCanSignIn() throws Exception {
        new com.yachiqo.spotgo.shared.infrastructure.persistence.jpa.seeder.DbSeeder(jdbc, encoder).run();
        assertEquals(UserRole.PARKING_ADMIN, service.signIn("ana.admin@example.com", "Password123!", "TEST").role());
        var driver = service.signIn("juan.driver@example.com", "Password123!", "TEST");
        assertEquals(UserRole.DRIVER, driver.role());
        assertEquals("Juan", profileService.current(principal(driver)).getFirstName());
        var mirafloresAdmin = service.signIn("miraflores.admin@example.com", "Password123!", "TEST");
        assertEquals(UserRole.PARKING_ADMIN, mirafloresAdmin.role());
        assertEquals(UUID.fromString("00000000-0000-4000-8000-000000000022"), principal(mirafloresAdmin).getTenantId());
        assertEquals(4, accounts.count());
        assertEquals(4, roles.count());
    }

    @Test void swaggerDocumentsIamRolesRefreshAndRevocationWithoutTheOldUsersController() throws Exception {
        var response = request("GET", "/v3/api-docs/02-identity-access", null, null);
        assertEquals(200, response.statusCode());
        var document = json.readTree(response.body());
        var paths = document.path("paths");
        assertTrue(paths.has("/api/v1/authentication/refresh"));
        assertTrue(paths.has("/api/v1/accounts/{accountId}/role"));
        assertTrue(paths.has("/api/v1/sessions/me"));
        assertTrue(paths.has("/api/v1/audit-entries"));
        assertFalse(paths.has("/api/v1/users"));
        var signup = document.path("components").path("schemas").path("SignUpResource").path("properties");
        assertTrue(signup.has("email")); assertTrue(signup.has("password")); assertFalse(signup.has("role"));
    }
}
