package com.example.moviereservation.seatreservation;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;

/**
 * Module-internal persistence for {@link SeatReservation}; other modules go through
 * {@link SeatReservationService}.
 *
 * <p>The finders deliberately filter by status only and never by {@code expiresAt}: whether a HELD
 * row still occupies its seat is decided in Java by {@link SeatReservation#isActiveAt}, so the
 * "expired holds are free" rule lives in exactly one place. The bulk updates below are the eager
 * half of the same rule (the sweeper and the pre-insert cleanup).
 */
interface SeatReservationRepository extends JpaRepository<SeatReservation, Long> {

    /** Every non-released row of a schedule (seat map, usage policies). */
    List<SeatReservation> findByScheduleIdAndStatusIn(Long scheduleId, Collection<ReservationStatus> statuses);

    /** Non-released rows of a schedule restricted to the requested seats (hold pre-check). */
    List<SeatReservation> findByScheduleIdAndSeatIdInAndStatusIn(
            Long scheduleId, Collection<Long> seatIds, Collection<ReservationStatus> statuses);

    /** Non-released rows of one user, oldest first. */
    List<SeatReservation> findByUserIdAndStatusInOrderByIdAsc(Long userId, Collection<ReservationStatus> statuses);

    /** Non-released rows of one user inside one schedule, oldest first. */
    List<SeatReservation> findByUserIdAndScheduleIdAndStatusInOrderByIdAsc(
            Long userId, Long scheduleId, Collection<ReservationStatus> statuses);

    /** Reservations that belong to one ticket (phase 7). */
    List<SeatReservation> findByTicketIdOrderByIdAsc(Long ticketId);

    List<SeatReservation> findByTicketIdInOrderByIdAsc(Collection<Long> ticketIds);

    /** Non-released rows on any of these seats, across all schedules (seat regeneration seam). */
    List<SeatReservation> findBySeatIdInAndStatusIn(
            Collection<Long> seatIds, Collection<ReservationStatus> statuses);

    /** Rows on those seats that already belong to a ticket; their history must never be discarded. */
    long countBySeatIdInAndTicketIdIsNotNull(Collection<Long> seatIds);

    /** Rows of that schedule that already belong to a ticket. */
    long countByScheduleIdAndTicketIdIsNotNull(Long scheduleId);

    /**
     * Same as {@link #deleteReleasedWithoutTicketForSeats} for one schedule: {@code schedule_id} is
     * {@code ON DELETE RESTRICT} too, so a released hold would otherwise make a schedule that nobody
     * booked undeletable.
     *
     * @return how many rows were deleted
     */
    @Modifying(flushAutomatically = true)
    @Query("""
            delete from SeatReservation r
             where r.scheduleId = :scheduleId
               and r.status = :released
               and r.ticketId is null
            """)
    int deleteReleasedWithoutTicketForSchedule(@Param("scheduleId") Long scheduleId,
                                               @Param("released") ReservationStatus released);

    /**
     * Deletes the module's own finished history for those seats: RELEASED rows that were never paid.
     * Regenerating a seat grid deletes the {@code seats} rows these reservations point at, and
     * {@code seat_reservations.seat_id} is {@code ON DELETE RESTRICT}, so without this the first
     * released hold would block every later grid change.
     *
     * @return how many rows were deleted
     */
    @Modifying(flushAutomatically = true)
    @Query("""
            delete from SeatReservation r
             where r.seatId in :seatIds
               and r.status = :released
               and r.ticketId is null
            """)
    int deleteReleasedWithoutTicketForSeats(@Param("seatIds") Collection<Long> seatIds,
                                           @Param("released") ReservationStatus released);

    /**
     * Lists {@code [scheduleId, seatId]} pairs of expired holds so the sweeper can publish
     * post-commit SSE notifications per affected schedule.
     */
    @Query("""
            select r.scheduleId, r.seatId
              from SeatReservation r
             where r.status = :held
               and r.expiresAt is not null
               and r.expiresAt <= :now
            """)
    List<Object[]> findExpiredHoldTargets(@Param("held") ReservationStatus held,
                                          @Param("now") OffsetDateTime now);

    /**
     * Flips every HELD row whose {@code expiresAt} has passed to RELEASED (the scheduled sweeper).
     *
     * @return how many holds were released
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update SeatReservation r
               set r.status = :released, r.expiresAt = null
             where r.status = :held
               and r.expiresAt is not null
               and r.expiresAt <= :now
            """)
    int releaseExpiredHolds(@Param("held") ReservationStatus held,
                            @Param("released") ReservationStatus released,
                            @Param("now") OffsetDateTime now);

    /**
     * Acquires a PostgreSQL transaction-scoped advisory lock keyed on (userId, scheduleId). Two
     * concurrent hold requests from the <em>same</em> user for the <em>same</em> schedule will
     * serialise here, so the active-seat count that follows cannot be stale. The lock is released
     * automatically when the transaction commits or rolls back.
     *
     * <p>The key space is shared with all advisory locks of this database, so the constants use the
     * table OID convention: {@code userId} in the first slot and {@code scheduleId} in the second.
     * Both are narrowed to {@code int} (the PostgreSQL signature), which is safe because the
     * identity columns will not reach 2³¹ in any practical deployment.
     */
    @Query(value = "SELECT pg_advisory_xact_lock(CAST(:userId AS int), CAST(:scheduleId AS int))",
            nativeQuery = true)
    void lockUserSchedule(@Param("userId") Long userId, @Param("scheduleId") Long scheduleId);

    /**
     * Same as {@link #releaseExpiredHolds} but limited to the seats a hold request is about. It runs
     * inside the hold transaction, because the partial unique index does not know about expiry: an
     * expired HELD row would otherwise block the re-booking of its seat.
     *
     * @return how many holds were released
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update SeatReservation r
               set r.status = :released, r.expiresAt = null
             where r.status = :held
               and r.scheduleId = :scheduleId
               and r.seatId in :seatIds
               and r.expiresAt is not null
               and r.expiresAt <= :now
            """)
    int releaseExpiredHoldsForSeats(@Param("scheduleId") Long scheduleId,
                                    @Param("seatIds") Collection<Long> seatIds,
                                    @Param("held") ReservationStatus held,
                                    @Param("released") ReservationStatus released,
                                    @Param("now") OffsetDateTime now);
}
