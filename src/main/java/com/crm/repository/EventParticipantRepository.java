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

    List<EventParticipant> findByEventId(Long eventId);

    List<EventParticipant> findByEventIdIn(List<Long> eventIds);

    @Query(value = "SELECT id FROM event_participants WHERE id IN (:ids) AND (:allEvents OR event_id IN (:eventIds)) ORDER BY id FOR UPDATE", nativeQuery = true)
    List<Long> lockParticipantIds(@Param("ids") List<Long> ids, @Param("allEvents") boolean allEvents,
                                  @Param("eventIds") List<Long> eventIds);

    List<EventParticipant> findByDatabaseId(Long databaseId);

    void deleteByDatabaseId(Long databaseId);
}
