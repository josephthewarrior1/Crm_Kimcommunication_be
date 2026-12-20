package com.crm.repository;

import com.crm.domain.EventParticipant;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import java.util.List;
import java.util.Optional;

@Repository
public interface EventParticipantRepository extends JpaRepository<EventParticipant, Long> {
    Optional<EventParticipant> findByEventIdAndDatabaseId(Long eventId, Long databaseId);

    @Query("select p.database.id from EventParticipant p where p.event.id = :eventId and p.database.id in :ids")
    List<Long> findExistingContactIds(@Param("eventId") Long eventId, @Param("ids") List<Long> ids);

    List<EventParticipant> findByEventId(Long eventId);

    interface ImportLink {
        Long getDatabaseId();
        Long getParticipantId();
    }

    @Query("select p.database.id as databaseId, p.id as participantId from EventParticipant p where p.event.id = :eventId order by p.id")
    List<ImportLink> findImportLinks(@Param("eventId") Long eventId);

    interface EventCounts {
        Long getEventId();
        long getRegisteredCount();
        long getOnLocationCount();
    }

    // Event cards use the registration rules for all sources, including legacy "confirmed".
    // An attended participant counts on location even when a reminder says otherwise.
    @Query("""
            select p.event.id as eventId,
                   sum(case when cast(p.participantStatus as string) in ('registered', 'green', 'confirm', 'confirmed')
                              or p.attendanceStatus in (registered, attended) then 1 else 0 end) as registeredCount,
                   sum(case when lower(p.reminderHariH) = 'on_location'
                              or p.attendanceStatus = attended then 1 else 0 end) as onLocationCount
            from EventParticipant p
            where p.event.id in :eventIds
            group by p.event.id
            """)
    List<EventCounts> countForEventList(@Param("eventIds") List<Long> eventIds);

    @Query(value = "SELECT id FROM event_participants WHERE id IN (:ids) AND (:allEvents OR event_id IN (:eventIds)) ORDER BY id FOR UPDATE", nativeQuery = true)
    List<Long> lockParticipantIds(@Param("ids") List<Long> ids, @Param("allEvents") boolean allEvents,
                                  @Param("eventIds") List<Long> eventIds);

    List<EventParticipant> findByDatabaseId(Long databaseId);

    void deleteByDatabaseId(Long databaseId);
}
