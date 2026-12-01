package com.yachiqo.spotgo.parking.infrastructure.persistence.jpa.repositories;
import com.yachiqo.spotgo.parking.domain.model.aggregates.ParkingSpot;
import com.yachiqo.spotgo.parking.application.EmployeeSchedule;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import jakarta.persistence.LockModeType;
import java.util.*;
import java.time.Instant;
public interface ParkingSpotRepository extends JpaRepository<ParkingSpot,UUID> { @Query("select s from ParkingSpot s where s.zone.id=:id") List<ParkingSpot> byZone(@Param("id") UUID id);
@Query("select s from ParkingSpot s where s.zone.tenant.id=:id") List<ParkingSpot> byTenant(@Param("id") UUID id);
@Query("select count(s) from ParkingSpot s where s.zone.tenant.id=:id") long countByTenant(@Param("id") UUID id);
@Query("select (count(r) > 0) from ParkingSpotReport r where r.spot.id=:id and r.kind=PROBLEM and r.reservation is null and r.closedAt is null")
boolean hasOpenOperatorProblem(@Param("id") UUID id);
@Query("select distinct r.spot.id from ParkingSpotReport r where r.spot.zone.id=:zone and r.kind=PROBLEM and r.reservation is null and r.closedAt is null")
Set<UUID> spotsWithOpenOperatorProblems(@Param("zone") UUID zone);
@Query("select (count(r) > 0) from ParkingSpotReport r where r.spot.zone.id=:zone and r.closedAt is null")
boolean zoneHasOpenReports(@Param("zone") UUID zone);
@Query("select (count(a) > 0) from OccupancyAlert a where a.spot.zone.id=:zone and a.closedAt is null")
boolean zoneHasOpenOccupancyAlerts(@Param("zone") UUID zone);
@Query("select (count(a) > 0) from CapacityAlert a where a.zone.id=:zone and a.resolvedAt is null")
boolean zoneHasOpenCapacityAlerts(@Param("zone") UUID zone);
@Query("select new com.yachiqo.spotgo.parking.application.EmployeeSchedule(a.spot.id,a.weekdays,a.startMinute,a.endMinute) from ParkingStaffSpotAssignment a where a.spot.id=:spot")
List<EmployeeSchedule> employeeSchedules(@Param("spot") UUID spot);
@Query("select new com.yachiqo.spotgo.parking.application.EmployeeSchedule(a.spot.id,a.weekdays,a.startMinute,a.endMinute) from ParkingStaffSpotAssignment a where a.spot.zone.id=:zone")
List<EmployeeSchedule> zoneEmployeeSchedules(@Param("zone") UUID zone);
@Lock(LockModeType.PESSIMISTIC_WRITE) @Query("select s from ParkingSpot s where s.id=:id") Optional<ParkingSpot> lock(@Param("id") UUID id); }
