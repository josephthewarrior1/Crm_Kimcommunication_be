package com.crm.service;

import com.crm.domain.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.hibernate.Session;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.context.annotation.Import;

import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest(showSql = false, properties = {
        "spring.liquibase.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.sql.init.mode=never"
})
@Import(EmsContactReader.class)
class EmsContactReaderTest {
    @Autowired EmsContactReader reader;
    @Autowired TestEntityManager entities;
    private final Event event = Event.builder().id(7L).emsEventId(99L).emsSource(EmsSource.TAGTOG)
            .tagtogEmsDatasetId(new UUID(0, 1)).syncDestination(DatabaseDestination.COMPANY).build();

    @Test void onlyCandidatesAndRetainedPhoneAliasesAreManaged() {
        var em = entities.getEntityManager();
        em.createNativeQuery("""
                insert into databases (id, database_destination, is_active, created_at, updated_at)
                select -x, 'COMPANY', true, current_timestamp, current_timestamp from system_range(1, 10000)
                """).executeUpdate();
        var company = entities.persist(Company.builder().name("Test").build());
        var alias = entities.persist(Database.builder().mobilePhone("081234567890").isActive(false).build());
        var owner = entities.persist(Database.builder().company(company).firstName("Owner")
                .normalizedPhone("6281234567890").positionLevel(PositionLevel.STAFF).build());
        entities.persist(DatabaseEmail.builder().database(owner).email("other@example.org").build());
        entities.persist(DatabaseEmail.builder().database(owner).email(" TEST@example.org ").emailType("company").build());
        var excluded = entities.persist(Database.builder().databaseDestination(DatabaseDestination.PARTICIPANT)
                .mobilePhone("081234567890").build());
        entities.persist(DatabaseEmail.builder().database(excluded).email("test@example.org").build());
        entities.flush();
        entities.clear();

        var digest = new EmsPreviewDigest(event, List.of());
        var index = reader.read(DatabaseDestination.COMPANY, Set.of("test@example.org"), Set.of(), digest);
        var token = digest.finish(event, List.of(), Map.of(), Map.of(), Map.of());
        assertThat(index.candidates("test@example.org", Set.of())).extracting(Database::getId).containsExactly(owner.getId());
        assertThat(index.candidates("", Set.of("6281234567890"))).extracting(Database::getId)
                .containsExactly(alias.getId(), owner.getId());
        // Two contacts, their two addresses and their company. No unrelated ORM entities.
        assertThat(em.unwrap(Session.class).getStatistics().getEntityCount()).isEqualTo(5);

        em.createNativeQuery("update databases set first_name = 'changed' where id = -1").executeUpdate();
        var changed = new EmsPreviewDigest(event, List.of());
        reader.read(DatabaseDestination.COMPANY, Set.of("test@example.org"), Set.of(), changed);
        assertThat(changed.finish(event, List.of(), Map.of(), Map.of(), Map.of())).isNotEqualTo(token);
    }

    @Test void streamedFingerprintMatchesPreviousCanonicalArray() throws Exception {
        var registrations = List.of(Map.of("z", "é", "a", "first"));
        var digest = new EmsPreviewDigest(event, registrations);
        digest.contact(Arrays.asList(1L, LocalDateTime.of(2026, 9, 7, 6, 5), DatabaseDestination.COMPANY, null,
                PositionLevel.MANAGERIAL_HEAD, List.of(List.of("a@example.org", true))));
        digest.contact(List.of(2L, false));
        var token = digest.finish(event, List.of(List.of(31L)), Map.of("A", 1L), Map.of(), Map.of());
        var prior = List.of(7L, 99L, "TAGTOG", "COMPANY", List.of(new TreeMap<>(registrations.get(0))),
                List.of(Arrays.asList(1L, "2026-09-07T06:05", "COMPANY", null, "MANAGERIAL_HEAD",
                                List.of(List.of("a@example.org", true))), List.of(2L, false)),
                List.of(List.of(31L)), Map.of("A", 1L), Map.of(), Map.of(), event.getTagtogEmsDatasetId());
        byte[] bytes = new ObjectMapper().writeValueAsBytes(prior);
        assertThat(token).isEqualTo(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
    }
}
