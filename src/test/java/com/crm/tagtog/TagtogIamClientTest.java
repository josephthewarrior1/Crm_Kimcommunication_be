package com.crm.tagtog;

import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

class TagtogIamClientTest {
    private HttpServer server;
    private TagtogProperties config;
    private TagtogIamClient client;
    private final AtomicReference<JsonNode> request=new AtomicReference<>();
    private String response="{\"data\":{\"companyId\":null,\"platformAdmin\":true,\"active\":true,\"hasSystemAccess\":true,\"user\":{\"roles\":[\"SUPER_ADMIN\"]}}}";
    private int status=200;
    private String profileApplications;
    private final List<String> profileRequests = new CopyOnWriteArrayList<>();
    @BeforeEach void setup() throws Exception {
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",exchange->{
            byte[] body=exchange.getRequestBody().readAllBytes();
            if(body.length>0)request.set(new ObjectMapper().readTree(body));
            String path = exchange.getRequestURI().getPath();
            if (path.startsWith("/api/me")) {
                profileRequests.add(path + " " + exchange.getRequestMethod() + " " + exchange.getRequestHeaders().getFirst("Authorization"));
            }
            String payload = path.equals("/api/me/applications") ? profileApplications : response;
            byte[] result=payload.getBytes(StandardCharsets.UTF_8);exchange.getResponseHeaders().set("Content-Type","application/json");
            exchange.sendResponseHeaders(status,result.length);exchange.getResponseBody().write(result);exchange.close();
        });server.start();
        config=new TagtogProperties();config.enabled=true;config.companyId=7L;config.clientId="crm-local";config.clientSecret="local-fixture-secret-value-".repeat(2);
        config.issuer="http://127.0.0.1:8181";config.iamBaseUrl="http://127.0.0.1:"+server.getAddress().getPort();client=new TagtogIamClient(config);
    }
    @AfterEach void cleanup(){server.stop(0);}

    @Test void exchangeAndChecksSendOnlyCrmClientCredentialsToPinnedIam() {
        client.exchange("code","verifier","http://127.0.0.1:8188/api/tagtog/callback");
        assertEquals("crm-local",request.get().path("clientId").asText());assertEquals(config.clientSecret,request.get().path("clientSecret").asText());
        client.check("41","session");assertEquals("41",request.get().path("subject").asText());assertEquals("session",request.get().path("ssoSessionId").asText());
    }
    @Test void adminRequiresLiveIdentityCrmAccessAndCentralSuperAdmin() {
        client.requireSuperAdmin("Bearer central-fixture");assertEquals("central-fixture",request.get().path("token").asText());
        for(String data:new String[]{"{\"active\":false,\"hasSystemAccess\":true,\"user\":{\"roles\":[\"SUPER_ADMIN\"]}}",
                "{\"active\":true,\"hasSystemAccess\":false,\"user\":{\"roles\":[\"SUPER_ADMIN\"]}}",
                "{\"active\":true,\"hasSystemAccess\":true,\"user\":{\"roles\":[\"USER\"]}}"}) {
            response="{\"data\":"+data+"}";assertEquals(403,assertThrows(TagtogException.class,()->client.requireSuperAdmin("Bearer central-fixture")).status);
        }
    }
    @Test void upstreamFailureAndMalformedPayloadFailClosedWithoutLeakingBody() {
        status=500;response="private upstream detail";var unavailable=assertThrows(TagtogException.class,()->client.check("41","session"));
        assertEquals(503,unavailable.status);assertFalse(unavailable.getMessage().contains(response));
        status=200;response="{}";assertEquals(503,assertThrows(TagtogException.class,()->client.check("41","session")).status);
        status=401;assertEquals(401,assertThrows(TagtogException.class,()->client.check("41","session")).status);
    }
    @Test void companySuperAdminOrMissingPlatformFlagCannotUseCentralMappingControlPlane() {
        for(String data:new String[]{
                "{\"active\":true,\"hasSystemAccess\":true,\"companyId\":7,\"platformAdmin\":true,\"user\":{\"roles\":[\"SUPER_ADMIN\"]}}",
                "{\"active\":true,\"hasSystemAccess\":true,\"companyId\":null,\"user\":{\"roles\":[\"SUPER_ADMIN\"]}}"}) {
            response="{\"data\":"+data+"}";
            assertEquals(403,assertThrows(TagtogException.class,()->client.requireSuperAdmin("Bearer central-fixture")).status);
        }
    }
    @Test void mappingTargetMustBelongToThisExactCompany() {
        response="{\"data\":{\"id\":41,\"status\":\"ACTIVE\",\"company\":{\"id\":7}}}";
        client.requireActiveIdentity("Bearer central-fixture","41");
        for(String company: new String[]{"null","{\"id\":8}","{\"id\":\"7\"}"}) {
            response="{\"data\":{\"id\":41,\"status\":\"ACTIVE\",\"company\":"+company+"}}";
            assertEquals(403,assertThrows(TagtogException.class,()->client.requireActiveIdentity("Bearer central-fixture","41")).status);
        }
    }
    @Test void portalProfileUsesSelfIdentityAndExactCrmAppEntitlement() {
        response = """
                {"data":{"id":41,"status":"ACTIVE","company":{"id":7}}}
                """;
        config.redirectUri = "https://crm.example.test/api/tagtog/callback";
        String app = """
                {"id":"crm","companyId":7,"clientId":"crm-local","redirectUri":"https://crm.example.test/api/tagtog/callback"}
                """;
        profileApplications = "{\"data\":[" + app + "]}";
        assertEquals("41", client.profileSubject("Bearer central-fixture"));
        assertEquals(List.of("/api/me GET Bearer central-fixture","/api/me/applications GET Bearer central-fixture"),
                profileRequests);
        response = response.replace("\"status\":\"ACTIVE\"", "\"status\":\"ACTIVE\",\"actorType\":\"HUMAN\"");
        assertEquals("41", client.profileSubject("Bearer central-fixture"));
        for (String apps : List.of("[]", "[" + app.replace("\"companyId\":7","\"companyId\":8") + "]",
                "[" + app.replace("crm-local","crm-other") + "]",
                "[" + app.replace("crm.example.test","wrong.example.test") + "]", "[" + app + "," + app + "]")) {
            profileApplications = "{\"data\":" + apps + "}";
            assertEquals(403, assertThrows(TagtogException.class, () -> client.profileSubject("Bearer central-fixture")).status);
        }
    }

    @Test void portalProfileRejectsInactiveServiceAndForeignAccountsBeforeCheckingEntitlement() {
        for (String user : List.of(
                "{\"id\":41,\"status\":\"INACTIVE\",\"actorType\":\"HUMAN\",\"company\":{\"id\":7}}",
                "{\"id\":41,\"status\":\"ACTIVE\",\"actorType\":\"SERVICE\",\"company\":{\"id\":7}}",
                "{\"id\":41,\"status\":\"ACTIVE\",\"actorType\":\"HUMAN\",\"company\":{\"id\":8}}")) {
            response = "{\"data\":" + user + "}";
            assertThrows(TagtogException.class, () -> client.profileSubject("Bearer central-fixture"));
        }
        assertEquals(3, profileRequests.size());
        assertTrue(profileRequests.stream().allMatch(path -> path.startsWith("/api/me ")));
    }

    @Test void insecureRemoteIamAndMissingClientSecretAreRejected() {
        config.iamBaseUrl="http://remote.example.test";assertEquals(503,assertThrows(TagtogException.class,()->client.check("41","session")).status);
        config.clientSecret="";assertEquals(503,assertThrows(TagtogException.class,()->client.check("41","session")).status);
    }
}
