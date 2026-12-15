package com.crm.repository;

import com.crm.domain.AttendanceStatus;
import com.crm.domain.Database;
import com.crm.domain.Event;
import com.crm.domain.EventParticipant;
import com.crm.domain.ParticipantStatus;
import java.util.List;
import org.hibernate.Session;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

@DataJpaTest(showSql = false, properties = {
        "spring.liquibase.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.sql.init.mode=never"
})
class EventParticipantRepositoryTest {
    @Autowired private EventParticipantRepository participants;
    @Autowired private TestEntityManager entities;

    @Test void cardCountsMatchStatusesWithoutLoadingParticipantsOrContacts() {
        Event first = entities.persist(Event.builder().name("First").build());
        Event second = entities.persist(Event.builder().name("Second").build());
        Event outsidePage = entities.persist(Event.builder().name("Excluded").build());
        add(first, ParticipantStatus.white, AttendanceStatus.attended, "on_the_way");
        add(first, ParticipantStatus.green, null, "ON_LOCATION");
        add(first, ParticipantStatus.confirm, null, null);
        add(first, ParticipantStatus.registered, AttendanceStatus.invited, null);
        add(first, ParticipantStatus.registered, AttendanceStatus.attended, "on_location");
        add(first, null, null, null);
        add(second, null, AttendanceStatus.registered, "undefined");
        add(second, ParticipantStatus.white, AttendanceStatus.no_show, "on_location");
        add(second, ParticipantStatus.yellow, AttendanceStatus.invited, " on_location ");
        add(outsidePage, ParticipantStatus.green, AttendanceStatus.attended, null);
        entities.flush();
        entities.clear();

        var counts = participants.countForEventList(List.of(first.getId(), second.getId()));

        assertThat(counts).extracting(row -> row.getEventId(), row -> row.getRegisteredCount(),
                        row -> row.getOnLocationCount())
                .containsExactlyInAnyOrder(tuple(first.getId(), 5L, 3L), tuple(second.getId(), 1L, 1L));
        var session = entities.getEntityManager().unwrap(Session.class);
        assertThat(session.getStatistics().getEntityCount()).isZero();
    }

    @Test void tenThousandParticipantsReturnOneSummaryAndNoManagedEntities() {
        Event event = entities.persistAndFlush(Event.builder().name("Large event").build());
        var em = entities.getEntityManager();
        em.createNativeQuery("""
                insert into databases (id, database_destination, is_active, created_at, updated_at)
                select -x, 'PARTICIPANT', true, current_timestamp, current_timestamp from system_range(1, 10000)
                """).executeUpdate();
        em.createNativeQuery("""
                insert into event_participants (event_id, database_id, attendance_status, created_at, updated_at)
                select :id, -x, case when mod(x, 4) = 0 then 'attended' else 'registered' end,
                       current_timestamp, current_timestamp from system_range(1, 10000)
                """).setParameter("id", event.getId()).executeUpdate();
        entities.clear();

        assertThat(participants.countForEventList(List.of(event.getId()))).singleElement().satisfies(row -> {
            assertThat(row.getRegisteredCount()).isEqualTo(10000);
            assertThat(row.getOnLocationCount()).isEqualTo(2500);
        });
        assertThat(em.unwrap(Session.class).getStatistics().getEntityCount()).isZero();
    }

    private void add(Event event, ParticipantStatus status, AttendanceStatus attendance, String reminder) {
        Database contact = entities.persist(Database.builder().firstName("Demo").build());
        entities.persist(EventParticipant.builder().event(event).database(contact)
                .participantStatus(status).attendanceStatus(attendance).reminderHariH(reminder).build());
    }
}
