package com.crm.repository;

import com.crm.domain.AttendanceStatus;
import com.crm.domain.Company;
import com.crm.domain.Database;
import com.crm.domain.Event;
import com.crm.domain.EventParticipant;
import com.crm.domain.FlagStatus;
import com.crm.domain.FlaggedIdentity;
import com.crm.domain.PositionLevel;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.data.domain.PageRequest;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest(showSql = false, properties = {
        "spring.liquibase.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.sql.init.mode=never"
})
class DashboardQueryRepositoryTest {
    @Autowired private DashboardQueryRepository dashboard;
    @Autowired private TestEntityManager entities;

    @Test void countsContactsByActivePositionAndCompaniesByRawIndustry() {
        entities.persist(Company.builder().name("Demo A").industry("Technology").build());
        entities.persist(Company.builder().name("Demo B").industry("Technology").build());
        entities.persist(Company.builder().name("Demo C").industry(" ").build());
        entities.persist(contact("Staff", PositionLevel.STAFF, true));
        entities.persist(contact("Inactive staff", PositionLevel.STAFF, false));
        entities.persist(contact("No rank", null, true));
        entities.flush();
        entities.clear();

        var positions = dashboard.countActiveContactsByPosition();
        assertThat(positions).hasSize(2).allMatch(row -> row.getTotal() == 1);
        assertThat(positions).extracting(DashboardQueryRepository.PositionCount::getPositionLevel)
                .containsExactlyInAnyOrder(PositionLevel.STAFF, null);
        assertThat(dashboard.countCompaniesByIndustry())
                .anyMatch(row -> "Technology".equals(row.getIndustry()) && row.getTotal() == 2)
                .anyMatch(row -> " ".equals(row.getIndustry()) && row.getTotal() == 1);
    }

    @Test void returnsOnlyRecentAllowedEventsAndCountsTheirAttendanceAndOpenFlags() {
        LocalDate date = LocalDate.of(2026, 12, 7);
        Event older = entities.persist(Event.builder().name("Older").dateStart(date.minusDays(1)).build());
        Event undated = entities.persist(Event.builder().name("Undated").build());
        Event first = entities.persist(Event.builder().name("First on date").dateStart(date).build());
        Event newest = entities.persist(Event.builder().name("Later on date").dateStart(date).build());
        Database attendee = entities.persist(contact("Attendee", null, true));
        Database invitee = entities.persist(contact("Invitee", null, true));
        entities.persist(EventParticipant.builder().event(first).database(attendee).attendanceStatus(AttendanceStatus.attended).build());
        entities.persist(EventParticipant.builder().event(first).database(invitee).build());
        entities.persist(EventParticipant.builder().event(newest).database(attendee).attendanceStatus(AttendanceStatus.attended).build());
        entities.persist(FlaggedIdentity.builder().nameUsed("Open").status(FlagStatus.confirmed).build());
        entities.persist(FlaggedIdentity.builder().nameUsed("Closed").status(FlagStatus.cleared).build());
        entities.flush();
        entities.clear();

        assertThat(dashboard.findRecentEvents(PageRequest.of(0, 2)))
                .extracting(DashboardQueryRepository.RecentEvent::getId).containsExactly(newest.getId(), first.getId());
        var allowedIds = List.of(first.getId(), undated.getId(), older.getId(), Long.MAX_VALUE);
        assertThat(dashboard.countByIdIn(allowedIds)).isEqualTo(3);
        assertThat(dashboard.findRecentEventsForIds(allowedIds, PageRequest.of(0, 4)))
                .extracting(DashboardQueryRepository.RecentEvent::getId).containsExactly(first.getId(), older.getId(), undated.getId());
        assertThat(dashboard.countEventAttendance(List.of(first.getId(), older.getId()), AttendanceStatus.attended))
                .singleElement().satisfies(row -> {
                    assertThat(row.getEventId()).isEqualTo(first.getId());
                    assertThat(row.getInvited()).isEqualTo(2);
                    assertThat(row.getAttended()).isEqualTo(1);
                });
        assertThat(dashboard.findRecentFlags(List.of(FlagStatus.suspected, FlagStatus.confirmed), PageRequest.of(0, 20)))
                .extracting(DashboardQueryRepository.FlagAlert::getNameUsed).containsExactly("Open");
    }

    private static Database contact(String name, PositionLevel position, boolean active) {
        return Database.builder().firstName(name).positionLevel(position).isActive(active).build();
    }
}
