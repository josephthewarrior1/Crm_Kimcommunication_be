package com.crm.integration;

import com.crm.domain.AppUser;
import com.crm.tagtog.TagtogException;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.Objects;

/** Optional access boundary for a single existing participant link. All IDs come from the local database. */
record ScopedSync(long actor, long project, long emsEvent, long crmEvent, long registration,
                  long participant, long contact, String personKey) {
    static ScopedSync read(JdbcTemplate jdbc) {
        var rows=jdbc.query("SELECT actor_id, project_id, ems_event_id, crm_event_id, registration_id, participant_id, contact_id, person_key FROM tagtog_scoped_sync.fixture WHERE expires_at > CURRENT_TIMESTAMP",
            (r,n)->new ScopedSync(r.getLong(1),r.getLong(2),r.getLong(3),r.getLong(4),r.getLong(5),
                                  r.getLong(6),r.getLong(7),r.getString(8)));
        if (rows.size()!=1) throw denied();
        return rows.get(0);
    }
    static TagtogException denied() { return new TagtogException(403,"CONNECTOR_SCOPE_DENIED","This request is outside the enabled sync scope."); }
    void principal(AppUser user) { if (user==null || !Objects.equals(user.getId(),actor)) throw denied(); }
    void route(String method,String path) {
        String projects="/api/integrations/tagtog/projects/";
        boolean allowed="POST".equals(method) && (path.equals(projects+"preview") || path.equals(projects+"apply"))
            || "GET".equals(method) && path.equals(projects+project+"/link");
        if (!allowed) throw denied();
    }
    void event(long requested,AppUser user) { principal(user); if(requested!=crmEvent) throw denied(); }
    void payload(ProjectConnectorRequest r, AppUser user) {
        principal(user);
        if (r==null || !Objects.equals(r.sourceProjectId(),project) || !Objects.equals(r.emsEventId(),emsEvent)
            || !Objects.equals(r.targetEventId(),crmEvent) || r.crmClientCompanyId()!=null
            || r.contactLinks()==null || !r.contactLinks().isEmpty()
            || r.destination()!=null && !"PARTICIPANT".equals(r.destination())
            || r.registrations()==null || r.registrations().size()!=1 || r.registrations().get(0)==null
            || !Objects.equals(r.registrations().get(0).registrationId(),registration)) throw denied();
    }
}
