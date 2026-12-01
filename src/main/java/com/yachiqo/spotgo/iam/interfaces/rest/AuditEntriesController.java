package com.yachiqo.spotgo.iam.interfaces.rest;
import com.yachiqo.spotgo.iam.application.AccountAdministrationService;
import com.yachiqo.spotgo.iam.application.OperationalAuditService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Pattern;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import com.yachiqo.spotgo.iam.infrastructure.security.SpotgoUserPrincipal;
import com.yachiqo.spotgo.iam.interfaces.rest.resources.AuditEntryResource;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import io.swagger.v3.oas.annotations.responses.*;
import io.swagger.v3.oas.annotations.media.Content;
import org.springframework.data.domain.Page;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import java.util.UUID;
@RestController
@RequestMapping(value = "/api/v1/audit-entries", produces = "application/json")
@Tag(name = "Audit entries", description = "Identity and security events, not a log of every business action. Passwords, codes, and tokens are never stored.")
public class AuditEntriesController {
    private final AccountAdministrationService service;
    private final OperationalAuditService operational;
    public AuditEntriesController(AccountAdministrationService service, OperationalAuditService operational) {
        this.service = service;
        this.operational = operational;
    }

    public record ParkingEntry(UUID id, UUID accountId, String action, String result, String source,
                               Instant occurredAt, Map<String,String> details) {}
    public record ParkingHistory(List<ParkingEntry> entries, boolean hasMore) {}
    public record LocaleChange(@Pattern(regexp="en-US|es-419") String before,
                               @Pattern(regexp="en-US|es-419") String after) {}

    @GetMapping("/parking")
    @Operation(summary = "View my parking activity", description = "Returns a page of operational and authentication events for the assigned parking tenant.")
    @PreAuthorize("hasRole('PARKING_ADMIN')")
    public ParkingHistory parking(@AuthenticationPrincipal SpotgoUserPrincipal actor,
                                  @RequestParam(defaultValue="0") int page,
                                  @RequestParam(defaultValue="30") int size) {
        var result = operational.parkingHistory(actor, page, size);
        return new ParkingHistory(result.stream().map(a -> new ParkingEntry(a.getId(), a.getAccountId(),
                a.getAction(), a.getResult(), a.getDetails()==null?"Authentication":a.getSource(), a.getOccurredAt(),
                a.getDetails()==null?Map.of():a.getDetails())).toList(), result.hasNext());
    }

    @PostMapping("/language")
    @Operation(summary = "Record an application language change", description = "Records a change between supported application locales for the authenticated account.")
    @PreAuthorize("isAuthenticated()")
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    public void language(@AuthenticationPrincipal SpotgoUserPrincipal actor, @Valid @RequestBody LocaleChange change) {
        if (change.before()==null || change.after()==null) throw new IllegalArgumentException("Both languages are required.");
        if (!change.before().equals(change.after()))
            operational.record(actor, "app.language.changed",
                    actor.getTenantId()==null ? "Driver" : "Parking Admin",
                    Map.of("before",change.before(),"after",change.after()));
    }
    @GetMapping("/actions")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    @Operation(summary = "List audit action filters",
            description = "Returns distinct action codes for the administration panel, excluding routine session actions and appended target IDs.")
    public List<String> actions(@AuthenticationPrincipal SpotgoUserPrincipal actor) {
        return service.auditActions(actor);
    }

    @GetMapping
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    @Operation(summary = "View audit events", description = "Available to SUPER_ADMIN only. accountId, action, and result are optional filters. Routine session actions are omitted. A NULL accountId means the event could not be associated with an account. page must be at least 0 and size must be between 1 and 100.")
    @ApiResponses({
        @ApiResponse(responseCode = "200", description = "Paginated security events."),
        @ApiResponse(responseCode = "400", description = "Invalid UUID or pagination parameters.", content = @Content),
        @ApiResponse(responseCode = "401", description = "The access token is missing or invalid.", content = @Content),
        @ApiResponse(responseCode = "403", description = "SUPER_ADMIN is required.", content = @Content)
    })
    public Page<AuditEntryResource> list(@AuthenticationPrincipal SpotgoUserPrincipal actor,
            @RequestParam(required = false) UUID accountId,
            @RequestParam(required = false) String action,
            @RequestParam(required = false) String result,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return service.audit(actor, accountId, action, result, page, size).map(AuditEntryResource::from);
    }
}
