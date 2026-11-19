package com.crm.tagtog;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Set;
import java.util.UUID;

/** A machine scope is accepted only from the live authenticated IAM response. */
public record TagtogServiceScope(UUID serviceAccountId,long serviceVersion,UUID workflowId,long workflowVersion,
 String mode,long companyId,long sourceProjectId,UUID pmsDatasetId,UUID emsDatasetId,UUID crmDatasetId,
 long emsEventId,long crmEventId,long emsAccountId) {
 public static TagtogServiceScope parse(JsonNode access,long expectedCompany){
  String kind=access.path("actorType").asText("HUMAN");JsonNode s=access.path("serviceScope");
  if("HUMAN".equals(kind)){if(!s.isMissingNode()&&!s.isNull())throw denied();return null;}
  if(!"SERVICE".equals(kind)||!s.isObject())throw denied();
  var result=new TagtogServiceScope(uuid(s,"serviceAccountId"),number(s,"serviceVersion"),uuid(s,"workflowId"),number(s,"workflowVersion"),
   s.path("mode").asText(),number(s,"companyId"),number(s,"sourceProjectId"),uuid(s,"pmsDatasetId"),uuid(s,"emsDatasetId"),uuid(s,"crmDatasetId"),number(s,"emsEventId"),number(s,"crmEventId"),number(s,"emsAccountId"));
  if(result.companyId!=expectedCompany||!Set.of("SETUP","SYNC").contains(result.mode)||new java.util.HashSet<>(java.util.List.of(result.pmsDatasetId,result.emsDatasetId,result.crmDatasetId)).size()!=3)throw denied();return result;
 }
 public void requireSync(){if(!"SYNC".equals(mode))throw denied();}
 public void requirePmsRoute(String method,String path){requireSync();String base="/api/integrations/tagtog/projects/"+sourceProjectId;if(!("GET".equals(method)&&path.equals(base)||"POST".equals(method)&&path.equals(base+"/links")))throw denied();}
 public void requireCrmRoute(String method,String path){requireSync();if(!("GET".equals(method)&&path.equals("/api/integrations/tagtog/projects/"+sourceProjectId+"/link")||"POST".equals(method)&&Set.of("/api/integrations/tagtog/projects/preview","/api/integrations/tagtog/projects/apply").contains(path)))throw denied();}
 public void requireDatasets(long company,UUID pms,UUID ems,UUID crm){if(companyId!=company||!pmsDatasetId.equals(pms)||!emsDatasetId.equals(ems)||!crmDatasetId.equals(crm))throw denied();}
 private static long number(JsonNode n,String key){var v=n.path(key);if(!v.isIntegralNumber()||!v.canConvertToLong()||v.asLong()<=0)throw denied();return v.asLong();}
 private static UUID uuid(JsonNode n,String key){try{String value=n.path(key).asText();UUID id=UUID.fromString(value);if(!id.toString().equals(value)||id.equals(new UUID(0,0)))throw new IllegalArgumentException();return id;}catch(RuntimeException ex){throw denied();}}
 public static TagtogException denied(){return new TagtogException(403,"CONNECTOR_SERVICE_SCOPE_DENIED","Service identity is not authorized for this connector resource");}
}
