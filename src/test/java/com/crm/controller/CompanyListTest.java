package com.crm.controller;

import com.crm.domain.AppUser;
import com.crm.domain.Company;
import com.crm.domain.Database;
import com.crm.domain.DatabaseEmail;
import com.crm.domain.Group;
import com.crm.service.SecurityHelper;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@DataJpaTest(showSql = false, properties = {
        "spring.liquibase.enabled=false", "spring.sql.init.mode=never",
        "spring.jpa.hibernate.ddl-auto=create-drop", "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
        "spring.jpa.properties.hibernate.generate_statistics=true"
})
@Import(CompanyController.class)
class CompanyListTest {
    @Autowired private TestEntityManager em;
    @Autowired private CompanyController controller;
    @MockBean private SecurityHelper security;

    @Test void listsOnePageWithoutLoadingContactsOrTheirEmails() {
        when(security.getAuthenticatedUser("test")).thenReturn(new AppUser());
        var group = em.persist(Group.builder().name("Fixture Group").build());
        var first = em.persist(Company.builder().name("Alpha").group(group).industry("Tech").build());
        var second = em.persist(Company.builder().name("Beta").group(group).industry("Tech").build());
        em.persist(Company.builder().name("Other").industry(" ").build());
        var contact = em.persist(Database.builder().firstName("Example").company(second).build());
        for (int i = 0; i < 2; i++) {
            em.persist(DatabaseEmail.builder().database(contact).email("test" + i + "@example.test").build());
        }
        em.persist(Database.builder().firstName("Inactive").company(first).isActive(false).build());
        em.flush();
        em.clear();
        var stats = em.getEntityManager().getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        stats.clear();

        var page = (Map<?, ?>) controller.getCompaniesList(" fixture ", group.getId(), "tech", "contacts",
                "desc", 1, 1, "test").getBody();
        assertThat(page.get("total")).isEqualTo(2);
        assertThat(page.get("totalPages")).isEqualTo(2);
        var row = (Map<?, ?>) ((List<?>) page.get("items")).get(0);
        assertThat(row.get("id")).isEqualTo(second.getId());
        assertThat(row.get("contactCount")).isEqualTo(1L);
        assertThat(((Group) row.get("group")).getName()).isEqualTo("Fixture Group");
        assertThat(stats.getPrepareStatementCount()).isEqualTo(2);
        assertThat(stats.getEntityLoadCount()).isEqualTo(2); // one company and one group

        var next = (Map<?, ?>) controller.getCompaniesList(null, null, null, "contacts", "desc", 2, 1, "test").getBody();
        var inactive = (Map<?, ?>) ((List<?>) next.get("items")).get(0);
        assertThat(inactive.get("id")).isEqualTo(first.getId());
        assertThat(inactive.get("contactCount")).isEqualTo(0L);
        stats.clear();
        var filters = (Map<?, ?>) controller.getCompanyFilterOptions("test").getBody();
        assertThat(filters.get("industries")).isEqualTo(List.of("Tech"));
        assertThat(stats.getPrepareStatementCount()).isEqualTo(2);
        assertThat(stats.getEntityStatistics(Company.class.getName()).getLoadCount()).isZero();
    }
}
