package com.crm.controller;

import com.crm.domain.Database;
import com.crm.domain.DatabaseDestination;
import com.crm.domain.DatabaseEmail;
import org.hibernate.Session;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.context.annotation.Import;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest(showSql = false, properties = {
        "spring.liquibase.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.sql.init.mode=never"
})
@Import(ExcelContactReader.class)
class ExcelContactReaderTest {
    @Autowired ExcelContactReader reader;
    @Autowired TestEntityManager entities;

    @Test void unrelatedContactsStayOutsideTheSessionAndCandidatesRetainEveryEmail() {
        var em = entities.getEntityManager();
        em.createNativeQuery("""
                insert into databases (id, database_destination, is_active, created_at, updated_at)
                select -x, 'COMPANY', true, current_timestamp, current_timestamp from system_range(1, 10000)
                """).executeUpdate();
        var owner = entities.persist(Database.builder().firstName("Owner").build());
        entities.persist(DatabaseEmail.builder().database(owner).email("a@example.org").build());
        entities.persist(DatabaseEmail.builder().database(owner).email("b@example.org").build());
        var byName = entities.persist(Database.builder().firstName("Same").build());
        entities.persist(Database.builder().firstName("Same").databaseDestination(DatabaseDestination.PARTICIPANT).build());
        entities.flush();
        entities.clear();

        var candidates = reader.read(DatabaseDestination.COMPANY,
                row -> "Same".equals(row.firstName()) || "b@example.org".equals(row.email()));

        assertThat(candidates).extracting(Database::getId).containsExactly(owner.getId(), byName.getId());
        assertThat(candidates.get(0).getEmails()).hasSize(2);
        assertThat(em.unwrap(Session.class).getStatistics().getEntityCount()).isEqualTo(4);
    }
}
