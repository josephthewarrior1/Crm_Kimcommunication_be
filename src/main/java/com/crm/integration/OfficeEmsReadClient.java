package com.crm.integration;

import com.crm.domain.AppUser;
import com.crm.domain.Role;
import com.crm.tagtog.TagtogException;
import com.crm.tagtog.TagtogService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;

@Component
public class OfficeEmsReadClient {
    private static final String PATH = "/api/integrations/tagtog/crm-admin/ems-read";
    private final TagtogService login;
    private final ProjectConnectorConfig config;
    private final ObjectMapper json;
    private final JdbcTemplate jdbc;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    @Value("${TAGTOG_CRM_ADMIN_EMS_READ_URL:}") String readUrl;
    @Value("${TAGTOG_CRM_ADMIN_READ_SECRET:}") String secret;
    @Value("${TAGTOG_SHARED_SYNC_REGISTRY:}") String sharedRegistry;

    public OfficeEmsReadClient(TagtogService login, ProjectConnectorConfig config, ObjectMapper json, JdbcTemplate jdbc) {
        this.login = login; this.config = config; this.json = json; this.jdbc = jdbc;
    }

    public record Office(long companyId, UUID datasetId, UUID emsDatasetId) {}
    public record Access(Office office, long actorId) {}
    public record Source(long id, String name) {}

    public Access authorize(String auth) {
        var identity = login.identity(TagtogService.bearer(auth));
        var access = identity.access();
        if (identity.scope() != null || !"HUMAN".equals(access.path("actorType").asText())
                || !access.path("active").asBoolean() || !access.path("hasSystemAccess").asBoolean()
                || !identity.subject().equals(access.path("user").path("id").asText())) throw denied();
        if (!admin(identity.user()))
            throw new TagtogException(403, "CRM_ADMIN_REQUIRED", "Pilihan sumber EMS tersedia untuk Admin CRM kantor ini.");
        Set<String> apps = new HashSet<>();
        access.path("officeApplications").forEach(app -> { if (app.isTextual()) apps.add(app.textValue()); });
        if (!apps.contains("CRM")) throw unavailable();
        if (!apps.contains("EMS"))
            throw new TagtogException(403, "EMS_PACKAGE_REQUIRED", "Paket kantor harus mencakup CRM dan EMS yang aktif.");
        return new Access(office(id(access.path("companyId"))), identity.user().getId());
    }

    private Office office(long companyId) {
        boolean shared = !sharedRegistry.isBlank();
        String query = "SELECT id,application,company_id,dataset_id" + (shared ? ",tagtog.office_id() AS bound_id" : "")
                + " FROM tagtog.instance_owner";
        var rows = jdbc.queryForList(query);
        if (rows.size() != 1 || config.scoped) throw denied();
        var row = rows.get(0);
        if (!(row.get("id") instanceof Number marker) || marker.longValue() != 1 || !"CRM".equals(row.get("application"))
                || !(row.get("company_id") instanceof Number owner) || companyId != owner.longValue()
                || !(row.get("dataset_id") instanceof UUID dataset) || dataset.equals(new UUID(0,0))
                || shared && (!(row.get("bound_id") instanceof Number bound) || bound.longValue() != companyId)) throw denied();
        try {
            String emsDataset = config.emsDataset;
            if (shared) {
                var registry = registry(companyId);
                if (!dataset.toString().equals(registry.path("crmDatasetId").textValue())) throw denied();
                emsDataset = registry.path("emsDatasetId").textValue();
            }
            UUID emsId = UUID.fromString(emsDataset);
            if (emsId.equals(dataset) || emsId.equals(new UUID(0, 0))) throw denied();
            return new Office(companyId, dataset, emsId);
        } catch (TagtogException error) { throw error; }
        catch (Exception error) { throw unavailable(); }
    }

    private JsonNode registry(long companyId) throws java.io.IOException {
        var row = json.readTree(Path.of(sharedRegistry).toFile()).path(Long.toString(companyId));
        if (row.path("companyId").asLong(-1) != companyId) throw unavailable();
        return row;
    }

    private static boolean admin(AppUser user) {
        return user != null && user.getId() != null && user.getRoles() != null && user.getRoles().contains(Role.ADMIN);
    }
    public List<Source> sources(Access access) {
        JsonNode list = read(access, null).path("events");
        if (!list.isArray()) throw unavailable();
        var rows = new ArrayList<Source>();
        var ids = new HashSet<Long>();
        for (JsonNode item : list) {
            long id = id(item.path("id"));
            String name = item.path("name").asText("");
            if (!ids.add(id) || name.isBlank()) throw unavailable();
            rows.add(new Source(id, name));
        }
        return rows;
    }
    public List<Map<String,Object>> registrations(Access access, UUID expectedDataset, long eventId) {
        if (!access.office().emsDatasetId().equals(expectedDataset))
            throw new TagtogException(409, "EMS_SOURCE_CHANGED", "Sumber EMS berubah. Pilih kembali event dari kantor ini.");
        JsonNode data = read(access, eventId);
        if (id(data.path("event").path("id")) != eventId || !data.path("registrations").isArray()) throw unavailable();
        var rows = new ArrayList<Map<String,Object>>();
        var ids = new HashSet<Long>();
        for (var item : data.get("registrations")) {
            long id = id(item.path("registrationId"));
            String status = item.path("status").asText("");
            if (!ids.add(id) || !Set.of("ACCEPTED", "DECLINED", "PENDING").contains(status)) throw unavailable();
            var profile = new LinkedHashMap<String,Object>();
            for (var field : Map.of("fullName","registered_name","email","registered_email","phone","phone",
                    "company","company","jobTitle","job_title","industry","industry").entrySet())
                if (item.path(field.getKey()).isTextual()) profile.put(field.getValue(), item.get(field.getKey()).textValue());
            var row = new LinkedHashMap<String,Object>();
            row.put("id", id); row.put("status", status); row.put("user_profile", profile);
            if (item.path("registeredAt").isTextual()) row.put("created_at", item.get("registeredAt").textValue());
            rows.add(row);
        }
        return rows;
    }
    private static long id(JsonNode value) {
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 1) throw unavailable();
        return value.longValue();
    }
    private JsonNode read(Access access, Long eventId) {
        var office = access.office();
        try {
            String url = readUrl, key = secret;
            if (!sharedRegistry.isBlank()) {
                var row = registry(office.companyId());
                if (!office.datasetId().toString().equals(row.path("crmDatasetId").textValue())
                        || !office.emsDatasetId().toString().equals(row.path("emsDatasetId").textValue())) throw unavailable();
                key = row.path("crmAdminReadSecret").asText("");
                url = row.path("crmAdminReadUrl").asText(readUrl);
            }
            URI uri = URI.create(url);
            boolean allowedHttp = uri.getHost() != null && "http".equals(uri.getScheme()) && Set.of("127.0.0.1","localhost","[::1]").contains(uri.getHost());
            if (key.length() < 32 || uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null
                    || uri.getFragment() != null || !PATH.equals(uri.getRawPath()) || (!allowedHttp && !"https".equals(uri.getScheme())))
                throw unavailable();
            var body = new LinkedHashMap<String,Object>();
            body.put("companyId", office.companyId()); body.put("datasetId", office.emsDatasetId());
            body.put("crmDatasetId", office.datasetId()); body.put("actorId", access.actorId());
            if (eventId != null) body.put("eventId", eventId);
            String raw = json.writeValueAsString(body);
            String time = Long.toString(config.clock.instant().getEpochSecond());
            String message = time + "\nPOST\n" + PATH + "\n" + ProjectConnectorConfig.sha(raw);
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(15))
                    .header("Content-Type","application/json").header("X-Tagtog-Connector-Time",time)
                    .header("X-Tagtog-Connector-Signature",HexFormat.of().formatHex(mac.doFinal(message.getBytes(StandardCharsets.UTF_8))))
                    .POST(HttpRequest.BodyPublishers.ofString(raw)).build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (var stream = response.body()) {
                if (response.statusCode() == 403 || response.statusCode() == 404)
                    throw new TagtogException(response.statusCode(),"EMS_SOURCE_UNAVAILABLE","Sumber event EMS tidak tersedia untuk kantor ini.");
                if (response.statusCode() != 200) throw unavailable();
                byte[] bytes = stream.readNBytes(8_388_609);
                if (bytes.length > 8_388_608) throw unavailable();
                var data = json.readTree(bytes).path("data");
                if (id(data.path("companyId")) != office.companyId() || !office.emsDatasetId().toString().equals(data.path("datasetId").textValue())) throw unavailable();
                return data;
            }
        } catch (TagtogException e) { throw e; }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw unavailable(); }
        catch (Exception e) { throw unavailable(); }
    }
    private static TagtogException denied() { return new TagtogException(403,"CRM_OFFICE_ACCESS_DENIED","Akses integrasi untuk kantor ini belum dapat diverifikasi."); }
    private static TagtogException unavailable() { return new TagtogException(503,"EMS_READ_UNAVAILABLE","Daftar atau peserta event EMS belum tersedia. Coba lagi."); }
}
