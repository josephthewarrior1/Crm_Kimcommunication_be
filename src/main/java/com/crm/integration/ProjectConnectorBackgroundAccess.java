package com.crm.integration;

import com.crm.domain.Role;
import com.crm.domain.AppUser;
import com.crm.tagtog.TagtogException;
import com.crm.tagtog.TagtogService;
import com.crm.tagtog.TagtogServiceScope;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.Map;

/** Resource checks run before the existing connector can create or update anything. */
@Service
public class ProjectConnectorBackgroundAccess {
    private final TagtogService login;
    private final ProjectConnectorConfig config;
    private final JdbcTemplate db;
    public ProjectConnectorBackgroundAccess(TagtogService login,ProjectConnectorConfig config,JdbcTemplate db){this.login=login;this.config=config;this.db=db;}
    public void check(String token,ProjectConnectorRequest request,boolean write){
        var identity=login.identity(token);var scope=identity.scope();if(scope==null)return;
        scope.requireSync();var nativeScope=trusted(scope);
        if(request.sourceProjectId()==null||request.sourceProjectId()!=scope.sourceProjectId()||request.targetEventId()==null||request.targetEventId()!=scope.crmEventId()
                ||request.emsEventId()==null||request.emsEventId()!=scope.emsEventId())throw TagtogServiceScope.denied();
        if(!allowed(identity.user(),scope.crmEventId()))throw TagtogServiceScope.denied();
        if(write)lockCompany(nativeScope.companyId());
        requireMapping(scope,write);
    }
    public void link(String token,long projectId){
        var identity=login.identity(token);var scope=identity.scope();if(scope==null)return;
        scope.requireSync();trusted(scope);if(projectId!=scope.sourceProjectId()||!allowed(identity.user(),scope.crmEventId()))throw TagtogServiceScope.denied();requireMapping(scope,false);
    }
    @Transactional
    public Map<String,Object> enroll(long projectId,String humanToken,String serviceToken){
        var human=login.identity(humanToken);if(human.scope()!=null)throw TagtogServiceScope.denied();
        var roles=human.user().getRoles();if(roles==null||!(roles.contains(Role.ADMIN)||roles.contains(Role.MANAGER)))throw TagtogServiceScope.denied();
        var service=login.identity(serviceToken);var scope=service.scope();if(scope==null||scope.sourceProjectId()!=projectId)throw TagtogServiceScope.denied();
        var nativeScope=trusted(scope);lockCompany(nativeScope.companyId());requireMapping(scope,true);
        if(!roles.contains(Role.ADMIN)&&!allowed(human.user(),scope.crmEventId()))throw TagtogServiceScope.denied();
        if(db.queryForList("SELECT id FROM public.events WHERE id=?",scope.crmEventId()).size()!=1)throw conflict();
        if(db.queryForList("SELECT id FROM public.app_users WHERE id=? FOR UPDATE",service.user().getId()).size()!=1)throw conflict();
        var existing=db.queryForList("SELECT event_id FROM public.user_allowed_events WHERE user_id=? AND event_id=?",service.user().getId(),scope.crmEventId());
        if(existing.size()>1)throw conflict();
        if(existing.isEmpty())db.update("INSERT INTO public.user_allowed_events(user_id,event_id) VALUES (?,?)",service.user().getId(),scope.crmEventId());
        return Map.of("companyId",nativeScope.companyId(),"datasetId",nativeScope.datasetId(),"sourceProjectId",projectId,"serviceUserId",service.user().getId(),"granted",true);
    }
    private ProjectConnectorConfig.Scope trusted(TagtogServiceScope scope){var nativeScope=config.scope();scope.requireDatasets(nativeScope.companyId(),nativeScope.pmsDatasetId(),nativeScope.emsDatasetId(),nativeScope.datasetId());return nativeScope;}
    private void requireMapping(TagtogServiceScope scope,boolean lock){
        var rows=db.queryForList("SELECT l.crm_dataset_id,l.ems_dataset_id,l.ems_event_id,l.event_id,l.destination,e.sync_destination AS event_destination FROM public.tagtog_crm_project_links l JOIN public.events e ON e.id=l.event_id WHERE l.company_id=? AND l.pms_dataset_id=? AND l.pms_project_id=?"+(lock?" FOR UPDATE OF l":""),scope.companyId(),scope.pmsDatasetId(),scope.sourceProjectId());
        if(rows.size()!=1)throw conflict();var r=rows.get(0);
        if(!scope.crmDatasetId().equals(r.get("crm_dataset_id"))||!scope.emsDatasetId().equals(r.get("ems_dataset_id"))
                ||!(r.get("ems_event_id") instanceof Number ems)||ems.longValue()!=scope.emsEventId()
                ||!(r.get("event_id") instanceof Number crm)||crm.longValue()!=scope.crmEventId())throw TagtogServiceScope.denied();
        if(ProjectConnectorService.exactDestination((String)r.get("destination"))==null||!r.get("destination").equals(r.get("event_destination")))throw conflict();
    }
    private void lockCompany(long company){db.execute("SELECT pg_advisory_xact_lock(18447,"+(int)(company^(company>>>32))+")");}
    private static boolean allowed(AppUser user,long id){return user.getAllowedEventIds()!=null&&user.getAllowedEventIds().contains(id);}
    private static TagtogException conflict(){return new TagtogException(409,"CONNECTOR_BACKGROUND_BINDING_REQUIRED","Background access requires the existing matching connector relationship");}
}
