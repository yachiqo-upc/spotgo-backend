package com.yachiqo.spotgo.iam.application;

import com.yachiqo.spotgo.iam.domain.model.aggregates.*;
import com.yachiqo.spotgo.iam.domain.model.valueobjects.*;
import com.yachiqo.spotgo.iam.infrastructure.persistence.jpa.repositories.*;
import com.yachiqo.spotgo.iam.infrastructure.security.SpotgoUserPrincipal;
import com.yachiqo.spotgo.shared.application.events.SpotgoDomainEventPublisher;
import com.yachiqo.spotgo.iam.interfaces.rest.resources.AuthenticatedUserResource;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
@Transactional(noRollbackFor = IamException.class)
public class AuthenticationService {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final AccountRepository accounts;
    private final CredentialRepository credentials;
    private final RoleAssignmentRepository roles;
    private final SessionRepository sessions;
    private final AuditEntryRepository audits;
    private final PasswordResetCodeRepository resets;
    private final PasswordEncoder encoder;
    private final JwtTokenService tokens;
    private final PasswordResetNotificationService notifications;
    private final SessionAuthenticationService authentication;
    private final Clock clock;
    private final SpotgoDomainEventPublisher domainEvents;
    private final int resetMinutes;
    private final int maxResetAttempts;
    private final int refreshDays;

    public AuthenticationService(AccountRepository accounts, CredentialRepository credentials, RoleAssignmentRepository roles,
            SessionRepository sessions, AuditEntryRepository audits, PasswordResetCodeRepository resets,
            PasswordEncoder encoder, JwtTokenService tokens, PasswordResetNotificationService notifications,
            SessionAuthenticationService authentication, Clock clock, SpotgoDomainEventPublisher domainEvents,
            @Value("${app.password-reset.code-expiration-minutes:15}") int resetMinutes,
            @Value("${app.password-reset.max-attempts:5}") int maxResetAttempts,
            @Value("${authorization.jwt.refresh-expiration-days:7}") int refreshDays) {
        if (resetMinutes <= 0 || maxResetAttempts <= 0 || refreshDays <= 0) throw new IllegalArgumentException("Invalid IAM token durations.");
        this.accounts = accounts; this.credentials = credentials; this.roles = roles; this.sessions = sessions;
        this.audits = audits; this.resets = resets; this.encoder = encoder; this.tokens = tokens;
        this.notifications = notifications; this.authentication = authentication; this.clock = clock; this.domainEvents = domainEvents;
        this.resetMinutes = resetMinutes; this.maxResetAttempts = maxResetAttempts; this.refreshDays = refreshDays;
    }

    public AuthenticatedUserResource signUp(String email, String password, String source) {
        String normalized = Account.normalizeEmail(email);
        PasswordPolicy.validate(password);
        if (accounts.existsByEmail(normalized)) {
            audit(null, "SIGN_UP", "FAILURE", source);
            throw new IamException(HttpStatus.CONFLICT, "Email is already registered.");
        }
        var account = accounts.saveAndFlush(new Account(normalized));
        credentials.save(Credential.password(account, encoder.encode(password)));
        roles.save(new RoleAssignment(account, UserRole.DRIVER, null, clock.instant(), null, AssignmentStatus.ACTIVE));
        domainEvents.publish("identity.account.registered", "Identity & Access Management", "Account", account.getId(),
                null, List.of(), Map.of("account_id", account.getId().toString()));
        var result = issueSession(account);
        audit(account, "SIGN_UP", "SUCCESS", source);
        return result;
    }

    public AuthenticatedUserResource signIn(String email, String password, String source) {
        var account = accounts.findByEmail(Account.normalizeEmail(email)).orElse(null);
        if (account == null || !account.isActive()) {
            throw invalidCredentials();
        }
        var credential = passwordCredentials(account.getId()).stream()
            .filter(c -> encoder.matches(password, c.getSecretHash())).findFirst().orElse(null);
        if (credential == null) throw invalidCredentials();
        credential.usedAt(clock.instant());
        credentials.save(credential);
        var result = issueSession(account);
        return result;
    }

    public Account provisionParkingAdminAccount(String email, UUID tenantId, String source) {
        return provisionInvitedAccount(email, UserRole.PARKING_ADMIN, tenantId, source);
    }

    Account provisionSuperAdminAccount(String email, String source) {
        return provisionInvitedAccount(email, UserRole.SUPER_ADMIN, null, source);
    }

    private Account provisionInvitedAccount(String email, UserRole role, UUID tenantId, String source) {
        String normalized = Account.normalizeEmail(email);
        if (normalized == null || normalized.isBlank())
            throw new IamException(HttpStatus.BAD_REQUEST, "Email is required.");
        if (accounts.existsByEmail(normalized))
            throw new IamException(HttpStatus.CONFLICT, "Email is already registered.");

        var account = accounts.saveAndFlush(new Account(normalized));
        byte[] temporarySecret = new byte[48];
        RANDOM.nextBytes(temporarySecret);
        String unusableTemporaryPassword = "Aa1!" + Base64.getUrlEncoder().withoutPadding().encodeToString(temporarySecret);
        credentials.saveAndFlush(Credential.password(account, encoder.encode(unusableTemporaryPassword)));
        var assignment = roles.saveAndFlush(new RoleAssignment(account, role, tenantId,
                clock.instant(), null, AssignmentStatus.ACTIVE));

        domainEvents.publish("identity.account.registered", "Identity & Access Management", "Account", account.getId(),
                tenantId, List.of(account.getId()), Map.of("account_id", account.getId().toString(),
                        "authentication_method", "PASSWORD", "role", role.name()));
        domainEvents.publish("identity.role.assigned", "Identity & Access Management", "RoleAssignment", assignment.getId(),
                tenantId, List.of(account.getId()), Map.of("account_id", account.getId().toString(),
                        "role", role.name()));

        issueAccountInvitation(account);
        audit(account, role.name() + "_INVITATION", "SUCCESS", source);
        return account;
    }

    public AuthenticatedUserResource signInWithGoogle(GoogleIdentity identity, String source) {
        var credential = credentials.findGoogleByExternalSubject(identity.subject()).orElse(null);
        if (credential != null) {
            var account = credential.getAccount();
            if (credential.getStatus() != CredentialStatus.ACTIVE || !account.isActive()) {
                throw invalidCredentials();
            }
            credential.usedAt(clock.instant());
            credentials.save(credential);
            var result = issueSession(account);
            return result;
        }

        String email = Account.normalizeEmail(identity.email());
        var existing = accounts.findByEmail(email).orElse(null);
        if (existing != null) {
            audit(existing, "GOOGLE_SIGN_UP", "FAILURE", source);
            throw new IamException(HttpStatus.CONFLICT,
                    "An account already uses this email. Sign in to that account and link Google from its authenticated session.");
        }

        var account = accounts.saveAndFlush(new Account(email));
        credentials.saveAndFlush(Credential.google(account, identity.subject()));
        roles.saveAndFlush(new RoleAssignment(account, UserRole.DRIVER, null, clock.instant(), null, AssignmentStatus.ACTIVE));
        domainEvents.publish("identity.account.registered", "Identity & Access Management", "Account", account.getId(),
                null, List.of(), Map.of("account_id", account.getId().toString(), "authentication_method", "GOOGLE"));
        var result = issueSession(account);
        audit(account, "GOOGLE_SIGN_UP", "SUCCESS", source);
        return result;
    }

    public void linkGoogle(SpotgoUserPrincipal actor, GoogleIdentity identity, String source) {
        if (actor == null) throw new IamException(HttpStatus.UNAUTHORIZED, "A valid SpotGo session is required to link Google.");
        var account = accounts.findByIdForUpdate(actor.getAccountId())
                .orElseThrow(() -> new IamException(HttpStatus.UNAUTHORIZED, "The account is no longer available."));
        if (!account.isActive()) throw new IamException(HttpStatus.UNAUTHORIZED, "The account is disabled.");

        var owner = accounts.findByEmail(Account.normalizeEmail(identity.email())).orElse(null);
        if (owner != null && !owner.getId().equals(account.getId())) {
            audit(account, "GOOGLE_LINK", "FAILURE", source);
            throw new IamException(HttpStatus.CONFLICT, "The verified Google email belongs to another SpotGo account.");
        }

        var existing = credentials.findGoogleByExternalSubject(identity.subject()).orElse(null);
        if (existing != null) {
            if (!existing.getAccountId().equals(account.getId())) {
                audit(account, "GOOGLE_LINK", "FAILURE", source);
                throw new IamException(HttpStatus.CONFLICT, "This Google identity is linked to another SpotGo account.");
            }
            if (existing.getStatus() == CredentialStatus.ACTIVE) return;
            audit(account, "GOOGLE_LINK", "FAILURE", source);
            throw new IamException(HttpStatus.CONFLICT, "This Google credential was revoked and cannot be linked again.");
        }

        credentials.saveAndFlush(Credential.google(account, identity.subject()));
        domainEvents.publish("identity.google.linked", "Identity & Access Management", "Account", account.getId(),
                null, List.of(account.getId()), Map.of("account_id", account.getId().toString()));
        audit(account, "GOOGLE_LINK", "SUCCESS", source);
    }

    public AuthenticatedUserResource refresh(String refreshToken, String source) {
        String presentedHash = hashRefreshToken(refreshToken);
        var session = sessions.findByRefreshTokenHash(presentedHash).orElse(null);
        if (session == null || !session.getRefreshTokenHash().equals(presentedHash) || !session.isUsableAt(clock.instant()) || !session.getAccount().isActive()) {
            throw new IamException(HttpStatus.UNAUTHORIZED, "Refresh token is invalid, already used, revoked, or expired.");
        }
        String replacement = newRefreshToken();
        session.rotate(hashRefreshToken(replacement), clock.instant());
        sessions.saveAndFlush(session);
        return response(session.getAccount(), session, replacement);
    }

    public void signOut(SpotgoUserPrincipal actor, String source) {
        revokeOwnedSession(actor, actor.getSessionId());
    }

    public void revokeSession(SpotgoUserPrincipal actor, UUID sessionId, String source) {
        var session = revokeOwnedSession(actor, sessionId);
        audit(session.getAccount(), "SESSION_REVOKED", "SUCCESS", source);
    }

    private Session revokeOwnedSession(SpotgoUserPrincipal actor, UUID sessionId) {
        var session = sessions.findById(sessionId)
            .orElseThrow(() -> new IamException(HttpStatus.NOT_FOUND, "Session not found."));
        if (!session.getAccountId().equals(actor.getAccountId()))
            throw new IamException(HttpStatus.FORBIDDEN, "You can revoke only your own sessions.");
        session.revoke(clock.instant());
        sessions.save(session);
        return session;
    }

    @Transactional(readOnly = true)
    public List<Session> ownSessions(SpotgoUserPrincipal actor) {
        return sessions.findAllByAccountIdOrderByCreatedAtDesc(actor.getAccountId());
    }

    public void updatePassword(SpotgoUserPrincipal actor, String currentPassword, String newPassword, String source) {
        var account = lockedAccount(actor.getAccountId());
        var local = passwordCredentials(account.getId());
        if (local.stream().noneMatch(c -> encoder.matches(currentPassword, c.getSecretHash()))) {
            audit(account, "PASSWORD_CHANGE", "FAILURE", source);
            throw new IamException(HttpStatus.BAD_REQUEST, "Current password is incorrect.");
        }
        rotatePassword(account, local, newPassword);
        resets.findByEmail(account.getEmail()).ifPresent(reset -> {
            reset.markUsed(clock.instant()); resets.save(reset);
        });
        audit(account, "PASSWORD_CHANGE", "SUCCESS", source);
    }

    public void requestPasswordReset(String email, String source) {
        var found = accounts.findByEmail(Account.normalizeEmail(email)).filter(Account::isActive).orElse(null);
        if (found == null) { audit(null, "PASSWORD_RESET_REQUEST", "SUCCESS", source); return; }
        var account = lockedAccount(found.getId());
        if (passwordCredentials(account.getId()).isEmpty()) { audit(null, "PASSWORD_RESET_REQUEST", "SUCCESS", source); return; }
        String code = "%06d".formatted(RANDOM.nextInt(1_000_000));
        Instant now = clock.instant();
        String hash = encoder.encode(code);
        var reset = resets.findByEmail(account.getEmail()).orElseGet(() ->
            new PasswordResetCode(account.getEmail(), hash, now.plusSeconds(resetMinutes * 60L), now));
        reset.renew(hash, now.plusSeconds(resetMinutes * 60L), now);
        resets.saveAndFlush(reset);
        try { notifications.sendPasswordResetCode(account.getEmail(), code); }
        catch (RuntimeException ex) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Email service is unavailable. Check the Resend configuration.", ex);
        }
        audit(account, "PASSWORD_RESET_REQUEST", "SUCCESS", source);
    }

    private void issueAccountInvitation(Account account) {
        String code = "%06d".formatted(RANDOM.nextInt(1_000_000));
        Instant now = clock.instant();
        String codeHash = encoder.encode(code);
        var reset = resets.findByEmail(account.getEmail()).orElseGet(() ->
                new PasswordResetCode(account.getEmail(), codeHash, now.plusSeconds(resetMinutes * 60L), now));
        reset.renew(codeHash, now.plusSeconds(resetMinutes * 60L), now);
        resets.saveAndFlush(reset);
        try {
            notifications.sendAccountInvitationCode(account.getEmail(), code);
        } catch (RuntimeException ex) {
            throw new IamException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Account invitation could not be sent. Check the Resend configuration.");
        }
    }

    public void confirmPasswordReset(String email, String code, String newPassword, String source) {
        PasswordPolicy.validate(newPassword);
        var found = accounts.findByEmail(Account.normalizeEmail(email)).orElse(null);
        if (found == null) { audit(null, "PASSWORD_RESET", "FAILURE", source); throw invalidReset(); }
        var account = lockedAccount(found.getId());
        var reset = resets.findByEmail(account.getEmail()).orElse(null);
        if (reset == null || reset.isUsed() || reset.isExpiredAt(clock.instant()) || reset.getAttempts() >= maxResetAttempts) {
            audit(account, "PASSWORD_RESET", "FAILURE", source); throw invalidReset();
        }
        if (!encoder.matches(code, reset.getCodeHash())) {
            reset.registerFailedAttempt(); resets.save(reset);
            audit(account, "PASSWORD_RESET", "FAILURE", source); throw invalidReset();
        }
        rotatePassword(account, passwordCredentials(account.getId()), newPassword);
        reset.markUsed(clock.instant()); resets.save(reset);
        audit(account, "PASSWORD_RESET", "SUCCESS", source);
    }

    private void rotatePassword(Account account, List<Credential> local, String password) {
        PasswordPolicy.validate(password);
        if (local.isEmpty()) throw new IamException(HttpStatus.BAD_REQUEST, "The account does not have a local password.");
        if (local.stream().anyMatch(c -> encoder.matches(password, c.getSecretHash())))
            throw new IamException(HttpStatus.BAD_REQUEST, "The new password must be different.");
        local.get(0).rotate(encoder.encode(password));
        for (int i = 1; i < local.size(); i++) local.get(i).revoke();
        credentials.saveAll(local);
        sessions.revokeAll(account.getId(), clock.instant(), SessionStatus.ACTIVE, SessionStatus.REVOKED);
    }

    private List<Credential> passwordCredentials(UUID accountId) {
        return credentials.findAllByAccountIdAndAuthenticationMethodAndStatus(accountId, AuthenticationMethod.PASSWORD, CredentialStatus.ACTIVE);
    }
    private Account lockedAccount(UUID id) {
        return accounts.findByIdForUpdate(id).orElseThrow(() -> new IamException(HttpStatus.NOT_FOUND, "Account not found."));
    }
    private AuthenticatedUserResource issueSession(Account account) {
        String refresh = newRefreshToken();
        var session = sessions.saveAndFlush(new Session(account, hashRefreshToken(refresh),
            clock.instant(), clock.instant().plusSeconds(refreshDays * 86400L)));
        return response(account, session, refresh);
    }
    private AuthenticatedUserResource response(Account account, Session session, String refresh) {
        var principal = authentication.principal(account, session.getId());
        String access = tokens.generateToken(account, principal.getRole(), session);
        return new AuthenticatedUserResource(account.getId(), account.getEmail(), principal.getRole(), principal.getTenantId(),
            session.getId(), access, refresh, "Bearer", tokens.parseAccessToken(access).expiresAt(), session.getExpiresAt());
    }
    private void audit(Account account, String action, String result, String source) {
        audits.save(new AuditEntry(account, action, result, source, clock.instant()));
    }
    private static String newRefreshToken() {
        byte[] random = new byte[32]; RANDOM.nextBytes(random);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(random);
    }
    public static String hashRefreshToken(String raw) {
        if (raw == null || raw.isBlank()) throw new IamException(HttpStatus.UNAUTHORIZED, "Refresh token is required.");
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
    }
    private static IamException invalidCredentials() {
        return new IamException(HttpStatus.UNAUTHORIZED, "Email or password is incorrect, or the account is disabled.");
    }
    private static IamException invalidReset() {
        return new IamException(HttpStatus.BAD_REQUEST, "Password recovery code is invalid, already used, expired, or locked.");
    }
}
