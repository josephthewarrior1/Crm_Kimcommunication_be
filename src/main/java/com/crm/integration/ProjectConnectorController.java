package com.crm.integration;

import com.crm.domain.AppUser;
import com.crm.domain.Role;
import com.crm.tagtog.TagtogException;
import com.crm.tagtog.TagtogService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.transaction.annotation.Transactional;
import java.util.Map;

@RestController
@RequestMapping("/api/integrations/tagtog/projects")
public class ProjectConnectorController {
    private final ProjectConnectorConfig config;
    private final ProjectConnectorService service;
    private final TagtogService login;
    private final ObjectMapper json;
    private final ProjectConnectorBackgroundAccess background;
    public ProjectConnectorController(ProjectConnectorConfig config,ProjectConnectorService service,TagtogService login,ObjectMapper json,ProjectConnectorBackgroundAccess background){this.config=config;this.service=service;this.login=login;this.json=json;this.background=background;}
    @PostMapping(value="/preview",consumes="application/json")
    @Transactional(readOnly=true)
    public Object preview(@RequestBody String raw,HttpServletRequest request){var body=parse(raw,request);var user=actor(request);background.check(TagtogService.bearer(request.getHeader("Authorization")),body,false);return service.preview(body,user);}
    @PostMapping(value="/apply",consumes="application/json")
    @Transactional
    public Object apply(@RequestBody String raw,HttpServletRequest request){var body=parse(raw,request);var user=actor(request);background.check(TagtogService.bearer(request.getHeader("Authorization")),body,true);return service.apply(body,user);}
    @GetMapping("/{projectId}/link")
    public Object link(@PathVariable long projectId,HttpServletRequest request){config.verify("",request.getHeader("X-Tagtog-Connector-Time"),request.getHeader("X-Tagtog-Connector-Signature"),"GET",request.getRequestURI());actor(request);background.link(TagtogService.bearer(request.getHeader("Authorization")),projectId);Object value=service.link(projectId);return value==null?com.fasterxml.jackson.databind.node.NullNode.instance:value;}
    private AppUser actor(HttpServletRequest request){
        config.scope();
        AppUser user=login.authorize(TagtogService.bearer(request.getHeader("Authorization")),request.getMethod(),request.getRequestURI());
        if(config.scoped)config.limit().principal(user);
        if(user.getRoles()==null || !(user.getRoles().contains(Role.ADMIN)||user.getRoles().contains(Role.MANAGER)))
            throw new TagtogException(403,"CONNECTOR_MANAGER_REQUIRED","A CRM administrator or manager is required");
        return user;
    }
    private ProjectConnectorRequest parse(String raw,HttpServletRequest request){
        config.verify(raw,request.getHeader("X-Tagtog-Connector-Time"),request.getHeader("X-Tagtog-Connector-Signature"),"POST",request.getRequestURI());
        try {
            JsonNode node=json.readTree(raw);
            if(!node.isObject())throw new IllegalArgumentException();
            for(String key:new String[]{"sourceProjectId","expectedVersion"})integer(node.get(key));
            for(String key:new String[]{"emsEventId","targetEventId","crmClientCompanyId"})if(node.hasNonNull(key))integer(node.get(key));
            if(!node.path("registrations").isArray() || !node.path("contactLinks").isArray())throw new IllegalArgumentException();
            for(JsonNode row:node.path("registrations")){integer(row.get("registrationId"));if(row.hasNonNull("participantId"))integer(row.get("participantId"));}
            for(JsonNode row:node.path("contactLinks"))integer(row.get("contactId"));
            return json.treeToValue(node,ProjectConnectorRequest.class);
        }catch(Exception ex){throw new TagtogException(400,"CONNECTOR_INVALID_BODY","Invalid connector snapshot or integer version/identity");}
    }
    private static void integer(JsonNode node){if(node==null || !node.isIntegralNumber() || !node.canConvertToLong())throw new IllegalArgumentException();}
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<?> constraint(DataIntegrityViolationException ex){return ResponseEntity.status(409).body(Map.of("error","CONNECTOR_CONFLICT","message","The connector mapping changed or conflicts with an existing record. Preview again."));}
}
