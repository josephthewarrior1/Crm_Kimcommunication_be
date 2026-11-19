package com.crm.integration;

import com.crm.tagtog.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ProjectConnectorBackgroundControllerTest {
 final ProjectConnectorConfig config=mock(ProjectConnectorConfig.class);
 final TagtogService login=mock(TagtogService.class);
 final ProjectConnectorBackgroundAccess access=mock(ProjectConnectorBackgroundAccess.class);
 final ProjectConnectorBackgroundController controller=new ProjectConnectorBackgroundController(config,login,access,new ObjectMapper());
 final String human="a".repeat(43),machine="b".repeat(43),path="/api/integrations/tagtog/projects/10/background-access";
 MockHttpServletRequest request(){var r=new MockHttpServletRequest("POST",path);r.addHeader("Authorization","Bearer "+human);r.addHeader("X-Tagtog-Connector-Time","123");r.addHeader("X-Tagtog-Connector-Signature","c".repeat(64));return r;}
 @Test void enrollmentRequiresSignatureThenOuterHumanAuthorizationBeforeMachineProof(){String raw="{\"serviceToken\":\""+machine+"\"}";when(access.enroll(10,human,machine)).thenReturn(Map.of("granted",true));assertEquals(Map.of("granted",true),controller.enroll(10,raw,request()));var order=inOrder(config,login,access);order.verify(config).verify(raw,"123","c".repeat(64),"POST",path);order.verify(login).authorize(human,"POST",path);order.verify(access).enroll(10,human,machine);}
 @Test void extraFieldsAndForeignTokenShapesCannotReachEnrollment(){for(String raw:new String[]{"{}","{\"serviceToken\":\""+machine+"\",\"companyId\":3}","{\"serviceToken\":123}","{\"serviceToken\":\"human-password\"}"})assertEquals(400,assertThrows(TagtogException.class,()->controller.enroll(10,raw,request())).status);verifyNoInteractions(access);}
 @Test void signatureAndOuterServiceDenialStopBeforeGrantAndDatabaseFailureKeepsRetryStatus(){String raw="{\"serviceToken\":\""+machine+"\"}";when(login.authorize(any(),any(),any())).thenThrow(new TagtogException(403,"DENIED","Denied"));assertEquals(403,assertThrows(TagtogException.class,()->controller.enroll(10,raw,request())).status);verifyNoInteractions(access);reset(login);when(access.enroll(10,human,machine)).thenThrow(new TagtogException(503,"UNAVAILABLE","Unavailable"));assertEquals(503,assertThrows(TagtogException.class,()->controller.enroll(10,raw,request())).status);}
}
