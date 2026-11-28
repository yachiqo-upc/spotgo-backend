package com.yachiqo.spotgo.iam.application;

import com.yachiqo.spotgo.iam.domain.model.aggregates.AuditEntry;
import com.yachiqo.spotgo.iam.infrastructure.persistence.jpa.repositories.AccountRepository;
import com.yachiqo.spotgo.iam.infrastructure.persistence.jpa.repositories.AuditEntryRepository;
import com.yachiqo.spotgo.iam.infrastructure.security.SpotgoUserPrincipal;
import com.yachiqo.spotgo.shared.domain.events.SpotgoDomainEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Slice;
import org.springframework.data.domain.Sort;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
public class OperationalAuditService {
    public static final String DOMAIN_EVENT_RECORDED = OperationalAuditService.class.getName() + ".domain";
    private static final Set<String> PUBLIC_EVENT_FIELDS = Set.of(
            "spot_id", "zone_id", "reservation_id", "previous_spot_id", "session_id",
            "worker_id", "assignment_id", "days", "start_minute", "end_minute",
            "start_at", "end_at", "status", "amount", "currency", "conflict_type",
            "alert_type", "payment_id", "role", "spot_code", "employee_name", "changed_fields");

    private final AuditEntryRepository entries;
    private final AccountRepository accounts;
    private final Clock clock;

    public OperationalAuditService(AuditEntryRepository entries, AccountRepository accounts, Clock clock) {
        this.entries = entries;
        this.accounts = accounts;
        this.clock = clock;
    }

    @EventListener
    @Transactional
    public void domainChange(SpotgoDomainEvent event) {
        if (event.tenantId() == null) return;
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        var actor = authentication != null && authentication.getPrincipal() instanceof SpotgoUserPrincipal principal
                ? principal : null;
        var details = new LinkedHashMap<String,String>();
        details.put("resource", event.aggregateType());
        details.put("resource_id", event.aggregateId().toString());
        event.data().forEach((key, value) -> {
            if (PUBLIC_EVENT_FIELDS.contains(key)) details.put(key, value);
        });
        save(actor, event.tenantId(), event.type(), event.sourceContext(), details);
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes request) {
            request.getRequest().setAttribute(DOMAIN_EVENT_RECORDED, true);
        }
    }

    @Transactional
    public void record(SpotgoUserPrincipal actor, String action, String source, Map<String,String> details) {
        save(actor, actor.getTenantId(), action, source, details);
    }

    private void save(SpotgoUserPrincipal actor, UUID tenantId, String action, String source, Map<String,String> details) {
        var account = actor == null ? null : accounts.getReferenceById(actor.getAccountId());
        var content = new LinkedHashMap<>(details);
        content.put("actor_role", actor == null ? "SYSTEM"
                : actor.getRole() == null ? "ACCOUNT" : actor.getRole().name());
        entries.save(new AuditEntry(account, tenantId, action, source, content, clock.instant()));
    }

    @Transactional(readOnly = true)
    public Slice<AuditEntry> parkingHistory(SpotgoUserPrincipal actor, int page, int size) {
        if (page < 0 || size < 1 || size > 100) throw new IllegalArgumentException("Invalid pagination.");
        return entries.parkingAudit(actor.getTenantId(), actor.getAccountId(),
                PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "occurredAt", "id")));
    }
}
