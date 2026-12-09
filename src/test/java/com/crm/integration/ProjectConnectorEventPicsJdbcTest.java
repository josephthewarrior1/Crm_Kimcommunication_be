package com.crm.integration;

import com.crm.domain.AppUser;
import com.crm.domain.Role;
import com.crm.tagtog.TagtogException;
import com.crm.tagtog.TagtogProperties;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ProjectConnectorEventPicsJdbcTest {
    @Test void listsOnlyCurrentIssuerActiveMappingsAssignedAsManagerInTheOwningDataset() {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:crm_pics_" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "");
        var db = new JdbcTemplate(ds);
        db.execute("CREATE SCHEMA tagtog");
        db.execute("CREATE TABLE tagtog.instance_owner(id int, application text, company_id bigint, dataset_id uuid)");
        db.execute("CREATE TABLE events(id bigint)");
        db.execute("CREATE TABLE app_users(id bigint, full_name text, username text)");
        db.execute("CREATE TABLE user_roles(user_id bigint, role text)");
        db.execute("CREATE TABLE user_allowed_events(user_id bigint, event_id bigint)");
        db.execute("CREATE TABLE tagtog_identity_links(crm_user_id bigint, issuer text, subject text, management_suspended boolean, link_version text)");
        var properties = new TagtogProperties();
        properties.companyId = 3L;
        properties.enabled = true;
        properties.issuer = "https://iam.example.test";
        UUID dataset = UUID.randomUUID();
        db.update("INSERT INTO tagtog.instance_owner VALUES (1,'CRM',3,?)", dataset);
        db.update("INSERT INTO events VALUES (18),(19)");
        for (int i = 1; i <= 6; i++) {
            db.update("INSERT INTO app_users VALUES (?,?,?)", i, i == 6 ? null : "PIC " + i, "user" + i);
            db.update("INSERT INTO user_roles VALUES (?,?)", i, i == 2 ? "USER" : "MANAGER");
            db.update("INSERT INTO user_allowed_events VALUES (?,?)", i, i == 3 ? 19 : 18);
            db.update("INSERT INTO tagtog_identity_links VALUES (?,?,?,?,?)", i,
                    i == 4 ? "https://old-issuer.example.test" : properties.issuer, String.valueOf(50 + i), i == 5, "rev-" + i);
        }
        var config = new ProjectConnectorConfig(properties, db);
        config.enabled = true;
        config.secret = "s".repeat(48);
        config.pmsDataset = UUID.randomUUID().toString();
        config.emsDataset = UUID.randomUUID().toString();
        var service = new ProjectConnectorEventService(db, config, properties);
        var admin = AppUser.builder().id(10L).roles(Set.of(Role.ADMIN)).build();
        var result = service.syncPics(18, admin);
        assertEquals(3L, result.companyId());
        assertEquals(dataset, result.datasetId());
        assertEquals(18, result.eventId());
        assertEquals(List.of(new ProjectConnectorEventService.Pic(1, "PIC 1", "51"),
                new ProjectConnectorEventService.Pic(6, "user6", "56")), result.pics());
        db.update("DELETE FROM user_allowed_events WHERE user_id=1");
        db.update("UPDATE tagtog_identity_links SET management_suspended=true WHERE crm_user_id=6");
        assertEquals(List.of(), service.syncPics(18, admin).pics());
        assertEquals(404, assertThrows(TagtogException.class, () -> service.syncPics(20, admin)).status);
        db.update("UPDATE tagtog.instance_owner SET company_id=4");
        assertEquals("CONNECTOR_OWNER_MISMATCH", assertThrows(TagtogException.class, () -> service.syncPics(18, admin)).code);
    }
}
