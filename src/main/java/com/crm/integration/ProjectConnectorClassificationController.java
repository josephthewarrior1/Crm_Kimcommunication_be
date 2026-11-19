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
import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping("/api/integrations/tagtog/projects/{projectId}/classification")
public class ProjectConnectorClassificationController {
    private final ProjectConnectorConfig config;
    private final ProjectConnectorClassificationService service;
    private final TagtogService login;
    private final ObjectMapper json;
    public ProjectConnectorClassificationController(ProjectConnectorConfig config,ProjectConnectorClassificationService service,TagtogService login,ObjectMapper json){this.config=config;this.service=service;this.login=login;this.json=json;}
    @PostMapping(value="/preview",consumes="application/json")
    public Object preview(@PathVariable long projectId,@RequestBody String raw,HttpServletRequest request){
        JsonNode body=parse(raw,request,Set.of("destination"));return service.preview(projectId,body.path("destination").asText(),actor(request));
    }
    @PostMapping(value="/apply",consumes="application/json")
    public Object apply(@PathVariable long projectId,@RequestBody String raw,HttpServletRequest request){
        JsonNode body=parse(raw,request,Set.of("destination","expectedVersion","reviewHash","expiresAt"));
        if(!body.path("expectedVersion").isIntegralNumber()||!body.path("expectedVersion").canConvertToLong()
                ||!body.path("reviewHash").isTextual()||!body.path("expiresAt").isTextual())throw invalid();
        return service.apply(projectId,new ProjectConnectorClassificationService.Resolution(body.path("destination").asText(),body.path("expectedVersion").longValue(),body.path("reviewHash").textValue(),body.path("expiresAt").textValue()),actor(request));
    }
    private JsonNode parse(String raw,HttpServletRequest request,Set<String> allowed){
        config.verify(raw,request.getHeader("X-Tagtog-Connector-Time"),request.getHeader("X-Tagtog-Connector-Signature"),"POST",request.getRequestURI());
        try{JsonNode body=json.readTree(raw);if(!body.isObject()||body.size()!=allowed.size()||!body.path("destination").isTextual()||ProjectConnectorService.exactDestination(body.path("destination").textValue())==null)throw invalid();
            var names=body.fieldNames();while(names.hasNext())if(!allowed.contains(names.next()))throw invalid();return body;
        }catch(TagtogException ex){throw ex;}catch(Exception ex){throw invalid();}
    }
    private AppUser actor(HttpServletRequest request){
        String token=TagtogService.bearer(request.getHeader("Authorization"));
        AppUser actor=login.authorize(token,request.getMethod(),request.getRequestURI());
        if(login.identity(token).scope()!=null||actor.getRoles()==null||!actor.getRoles().contains(Role.ADMIN))
            throw new TagtogException(403,"CONNECTOR_CLASSIFICATION_ADMIN_REQUIRED","An administrator must review the first classification");
        return actor;
    }
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<?> conflict(DataIntegrityViolationException ignored){return ResponseEntity.status(409).body(Map.of("error","CONNECTOR_CLASSIFICATION_CHANGED","message","A destination profile or mapping changed. Review the exact identities before trying again."));}
    private static TagtogException invalid(){return new TagtogException(400,"CONNECTOR_CLASSIFICATION_INVALID","Use the current classification review and choose COMPANY or PARTICIPANT");}
}
