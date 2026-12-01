package com.yachiqo.spotgo.iam.infrastructure.persistence.jpa.repositories;
import com.yachiqo.spotgo.iam.domain.model.aggregates.AuditEntry;
import org.springframework.data.domain.*;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.util.List;
import java.util.UUID;
public interface AuditEntryRepository extends JpaRepository<AuditEntry, UUID> {
    String AUDITABLE_ACTION = "a.action not in ('SIGN_IN', 'GOOGLE_SIGN_IN', 'SIGN_OUT', 'TOKEN_REFRESH')";
    // Administrative actions may append a target ID after the action code.
    String ACTION_CODE = "cast(function('regexp_replace', a.action, " +
            "' [0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$', '') as String)";

    @Query("select a from AuditEntry a left join a.account account where " +
            "(:accountId is null or account.id = :accountId) " +
            "and (:action is null or " + ACTION_CODE + " = :action) " +
            "and (:result is null or a.result = :result) and " + AUDITABLE_ACTION)
    Page<AuditEntry> filter(@Param("accountId") UUID accountId, @Param("action") String action,
            @Param("result") String result, Pageable pageable);

    @Query("select distinct " + ACTION_CODE + " from AuditEntry a " +
            "where " + AUDITABLE_ACTION + " order by 1")
    List<String> filterActions();

    @Query("select a from AuditEntry a left join fetch a.account where (a.tenantId=:tenant or a.account.id=:account) and " + AUDITABLE_ACTION)
    Slice<AuditEntry> parkingAudit(@Param("tenant") UUID tenantId, @Param("account") UUID accountId, Pageable pageable);
}
