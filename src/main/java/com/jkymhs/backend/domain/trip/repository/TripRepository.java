package com.jkymhs.backend.domain.trip.repository;

import com.jkymhs.backend.domain.trip.entity.Trip;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface TripRepository extends JpaRepository<Trip, Long> {
    // 여행 단위 쓰기는 여행 행을 먼저 잠근다
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from Trip t where t.id = :id")
    Optional<Trip> findByIdForUpdate(Long id);

    @Query("""
            select t from Trip t
            where t.userId = :userId and t.endDate >= :today
              and (:unconfirmedOnly = false or t.confirmedPlanId is null)
              and (:afterDate is null or t.startDate > :afterDate or (t.startDate = :afterDate and t.id > :afterId))
            order by t.startDate asc, t.id asc
            """)
    List<Trip> findUpcomingPage(Long userId, LocalDate today, boolean unconfirmedOnly, LocalDate afterDate,
                                Long afterId, Pageable pageable);

    @Query("""
            select t from Trip t
            where t.userId = :userId and t.endDate < :today
              and (:unconfirmedOnly = false or t.confirmedPlanId is null)
              and (:afterDate is null or t.startDate < :afterDate or (t.startDate = :afterDate and t.id < :afterId))
            order by t.startDate desc, t.id desc
            """)
    List<Trip> findPastPage(Long userId, LocalDate today, boolean unconfirmedOnly, LocalDate afterDate,
                            Long afterId, Pageable pageable);

    long countByUserId(Long userId);

    long countByUserIdAndEndDateGreaterThanEqual(Long userId, LocalDate today);

    long countByUserIdAndEndDateBefore(Long userId, LocalDate today);

    long countByUserIdAndConfirmedPlanIdIsNull(Long userId);

    List<Trip> findAllByUserIdAndEndDateGreaterThanEqualOrderByStartDateAscIdAsc(Long userId, LocalDate today);

    @Query("""
            select t from Trip t
            where t.userId = :userId and t.endDate < :today and t.confirmedPlanId is not null
              and (t.visitCheckStatus is null
                   or t.visitCheckStatus = com.jkymhs.backend.domain.trip.entity.VisitCheckStatus.PENDING)
              and (t.visitCheckNextAt is null or t.visitCheckNextAt <= :today)
            order by t.endDate desc, t.id desc
            """)
    List<Trip> findVisitCheckCandidates(Long userId, LocalDate today);

    @Query("""
            select t from Trip t
            where t.endDate < :today and t.confirmedPlanId is not null
              and t.visitEmailSentAt is null
              and (t.endDate >= :since or t.visitEmailClaimedAt is not null)
              and (t.visitCheckStatus is null
                   or t.visitCheckStatus = com.jkymhs.backend.domain.trip.entity.VisitCheckStatus.PENDING)
              and (t.visitCheckNextAt is null or t.visitCheckNextAt <= :today)
            order by t.id asc
            """)
    List<Trip> findVisitMailCandidates(LocalDate today, LocalDate since);

    // 방문 확인 메일 선점: 아직 안 보냈고, 아무도 발송 중이 아니거나 발송 중 표시가 staleBefore보다 오래된 여행만
    // "발송 중" 시각을 찍는다. 1이면 이 실행이 보낼 차례다. 오래된 표시는 발송 도중 서버가 죽은 경우라 다시 가져간다
    @Modifying
    @Query("""
            update Trip t set t.visitEmailClaimedAt = :now
            where t.id = :id and t.visitEmailSentAt is null
              and (t.visitEmailClaimedAt is null or t.visitEmailClaimedAt < :staleBefore)
            """)
    int claimVisitEmail(Long id, LocalDateTime now, LocalDateTime staleBefore);

    // 발송 성공: 내가 선점한 표시일 때만 보낸 시각을 남기고 발송 중 표시를 지운다
    @Modifying
    @Query("""
            update Trip t set t.visitEmailSentAt = :sentAt, t.visitEmailClaimedAt = null
            where t.id = :id and t.visitEmailClaimedAt = :claimedAt
            """)
    int markVisitEmailSent(Long id, LocalDateTime claimedAt, LocalDateTime sentAt);

    // 발송 실패 시 선점을 되돌린다. 내가 찍은 시각일 때만 지운다
    @Modifying
    @Query("update Trip t set t.visitEmailClaimedAt = null where t.id = :id and t.visitEmailClaimedAt = :claimedAt")
    int releaseVisitEmail(Long id, LocalDateTime claimedAt);

    @Query("select t.id from Trip t where t.userId = :userId")
    List<Long> findIdsByUserId(Long userId);

    @Modifying(flushAutomatically = true)
    @Query("delete from Trip t where t.id = :id")
    int deleteByIdInBulk(Long id);

    @Modifying(flushAutomatically = true)
    @Query("delete from Trip t where t.userId = :userId")
    int deleteAllByUserId(Long userId);
}
