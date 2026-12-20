package com.crm.repository;

import com.crm.domain.Database;
import com.crm.domain.DatabaseDestination;
import com.crm.domain.DatabaseEmail;
import org.hibernate.Session;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest(showSql = false, properties = {
        "spring.liquibase.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.url=jdbc:h2:mem:flag_match;MODE=PostgreSQL",
        "spring.sql.init.mode=never"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class FlagProfileMatchTest {
    @Autowired private DatabaseRepository contacts;
    @Autowired private TestEntityManager entities;

    @Test void matchesOnlyWithinTheSelectedDirectoryWithoutMaterializingContacts() {
        Database participant = contact(DatabaseDestination.PARTICIPANT, "0812-345", "test@example.invalid");
        Database company = contact(DatabaseDestination.COMPANY, "(+62) 812 345", " Test@EXAMPLE.invalid ");
        contact(DatabaseDestination.COMPANY, "0812345", "another@example.invalid");
        contact(DatabaseDestination.BOTH, "08999", "unresolved@example.invalid");
        entities.flush();
        entities.clear();

        assertThat(contacts.firstFlagMatchId("COMPANY", "812345", "")).contains(company.getId());
        assertThat(contacts.firstFlagMatchId("PARTICIPANT", "812345", "")).contains(participant.getId());
        assertThat(contacts.firstFlagMatchId("COMPANY", "", "test@example.invalid")).contains(company.getId());
        assertThat(contacts.firstFlagMatchId("COMPANY", "", "unresolved@example.invalid")).isEmpty();
        assertThat(contacts.firstFlagMatchId("BOTH", "8999", "unresolved@example.invalid")).isEmpty();
        assertThat(contacts.firstFlagMatchId("PARTICIPANT", "", "another@example.invalid")).isEmpty();
        assertThat(contacts.firstFlagMatchId("COMPANY", "", "")).isEmpty();
        assertThat(entities.getEntityManager().unwrap(Session.class).getStatistics().getEntityCount()).isZero();
    }

    private Database contact(DatabaseDestination scope, String phone, String email) {
        Database row = entities.persist(Database.builder().firstName("QA").mobilePhone(phone)
                .databaseDestination(scope).build());
        entities.persist(DatabaseEmail.builder().database(row).email(email).build());
        return row;
    }
}
