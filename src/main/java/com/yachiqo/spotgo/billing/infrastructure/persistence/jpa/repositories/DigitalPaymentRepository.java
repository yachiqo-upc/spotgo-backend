package com.yachiqo.spotgo.billing.infrastructure.persistence.jpa.repositories;
import com.yachiqo.spotgo.billing.domain.model.aggregates.DigitalPayment;
import com.yachiqo.spotgo.billing.domain.model.valueobjects.PaymentOperationType;
import com.yachiqo.spotgo.billing.domain.model.valueobjects.PaymentStatus;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import jakarta.persistence.LockModeType;
import java.math.BigDecimal;
import java.util.*;
public interface DigitalPaymentRepository extends JpaRepository<DigitalPayment,UUID> {
 @Query("select sum(p.amount) from DigitalPayment p where p.status = :status and p.currency = :currency")
 Optional<BigDecimal> totalByStatusAndCurrency(PaymentStatus status, String currency);
 Optional<DigitalPayment> findByIdempotencyKey(String key);
@Query("select p from DigitalPayment p where p.profile.id=:id order by p.createdAt desc") List<DigitalPayment> byProfile(@Param("id") UUID id);
@Query("select p from DigitalPayment p where p.operationType=:type and p.status in :statuses and p.resultReference like :tenantPattern")
List<DigitalPayment> tenantSubscriptionRequests(@Param("type") PaymentOperationType type,@Param("statuses") Collection<PaymentStatus> statuses,@Param("tenantPattern") String tenantPattern);
@Lock(LockModeType.PESSIMISTIC_WRITE) @Query("select p from DigitalPayment p where p.id=:id") Optional<DigitalPayment> lock(@Param("id") UUID id);
}
