package com.crm.integration;
import com.crm.tagtog.TagtogException;
import com.crm.tagtog.TagtogService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

/** A human SSO request and its separate machine proof must both authorize enrollment. */
@RestController
@RequestMapping("/api/integrations/tagtog/projects")
public class ProjectConnectorBackgroundController {
 private final ProjectConnectorConfig config;private final TagtogService login;private final ProjectConnectorBackgroundAccess access;private final ObjectMapper json;
 public ProjectConnectorBackgroundController(ProjectConnectorConfig config,TagtogService login,ProjectConnectorBackgroundAccess access,ObjectMapper json){this.config=config;this.login=login;this.access=access;this.json=json;}
 @PostMapping(value="/{projectId}/background-access",consumes="application/json")
 public Object enroll(@PathVariable long projectId,@RequestBody String raw,HttpServletRequest request){
  config.verify(raw,request.getHeader("X-Tagtog-Connector-Time"),request.getHeader("X-Tagtog-Connector-Signature"),"POST",request.getRequestURI());
  String token=TagtogService.bearer(request.getHeader("Authorization"));login.authorize(token,request.getMethod(),request.getRequestURI());
  String serviceToken;try{var body=json.readTree(raw);if(!body.isObject()||body.size()!=1||!body.has("serviceToken")||!body.path("serviceToken").isTextual()||!body.path("serviceToken").asText().matches("[A-Za-z0-9_-]{43}")||projectId<=0)throw new IllegalArgumentException();serviceToken=body.path("serviceToken").asText();}
  catch(Exception ex){throw new TagtogException(400,"CONNECTOR_INVALID_BODY","Use one dedicated service token to enroll this project");}
  return access.enroll(projectId,token,serviceToken);
 }
}
