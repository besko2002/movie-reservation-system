package com.example.moviereservation.tickets;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

/** Package-private: checkout attempts are an implementation detail of the tickets module. */
interface CheckoutAttemptRepository extends JpaRepository<CheckoutAttempt, Long> {

    /** The latest persisted provider request for a ticket, reused by every checkout retry. */
    Optional<CheckoutAttempt> findFirstByTicketIdOrderByIdDesc(Long ticketId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from CheckoutAttempt a where a.id = :id")
    Optional<CheckoutAttempt> findByIdForUpdate(@Param("id") Long id);
}
