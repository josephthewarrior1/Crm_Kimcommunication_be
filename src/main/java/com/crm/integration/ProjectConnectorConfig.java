package com.crm.integration;

import com.crm.tagtog.TagtogException;
import com.crm.tagtog.TagtogProperties;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Connector scope comes only from trusted configuration and the database ownership marker. */
@Component
public class ProjectConnectorConfig {
    @Value("${TAGTOG_PROJECT_CONNECTOR_ENABLED:false}") boolean enabled;
    @Value("${TAGTOG_PROJECT_CONNECTOR_SECRET:}") String secret;
    @Value("${TAGTOG_SYNC_PMS_DATASET_ID:}") String pmsDataset;
    @Value("${TAGTOG_SYNC_EMS_DATASET_ID:}") String emsDataset;
    private final TagtogProperties login;
    private final JdbcTemplate jdbc;
    Clock clock = Clock.systemUTC();
    public ProjectConnectorConfig(TagtogProperties login, JdbcTemplate jdbc) { this.login=login; this.jdbc=jdbc; }
    public record Scope(long companyId, UUID datasetId, UUID pmsDatasetId, UUID emsDatasetId) {}
    @Value("${TAGTOG_PROJECT_CONNECTOR_SCOPED:false}") boolean scoped;
    ScopedSync limit(){return scoped ? ScopedSync.read(jdbc) : null;}
    String updateMapping(String sql) {
        if (!sql.startsWith("UPDATE public.tagtog_crm_")) throw new IllegalArgumentException("Unexpected mapping table");
        return scoped ? sql.replace("UPDATE public.tagtog_crm_", "UPDATE tagtog_scoped_sync.tagtog_crm_") : sql;
    }
    boolean tagtogEnabled(){return login.enabled;}
    public Scope scope() {
        if (!enabled) throw new TagtogException(404,"CONNECTOR_DISABLED","Project connector is disabled");
        if (!login.enabled || login.companyId==null || login.companyId<=0 || secret==null || secret.length()<32)
            throw new TagtogException(503,"CONNECTOR_UNAVAILABLE","Project connector configuration is incomplete");
        UUID pms=uuid(pmsDataset), ems=uuid(emsDataset);
        List<Map<String,Object>> rows=jdbc.queryForList("SELECT id,application,company_id,dataset_id FROM tagtog.instance_owner");
        if (rows.size()!=1 || !(rows.get(0).get("id") instanceof Number id) || id.longValue()!=1
                || !"CRM".equals(rows.get(0).get("application"))
                || !(rows.get(0).get("company_id") instanceof Number company) || company.longValue()!=login.companyId
                || !(rows.get(0).get("dataset_id") instanceof UUID dataset) || dataset.equals(new UUID(0,0)))
            throw new TagtogException(503,"CONNECTOR_OWNER_MISMATCH","CRM database ownership differs");
        if(dataset.equals(pms)||dataset.equals(ems)||pms.equals(ems))throw new TagtogException(503,"CONNECTOR_UNAVAILABLE","Connector datasets must be distinct");
        return new Scope(login.companyId,dataset,pms,ems);
    }
    public void verify(String raw, String time, String signature, String method, String uri) {
        scope();
        if (scoped) limit().route(method,uri);
        if (raw==null || raw.getBytes(StandardCharsets.UTF_8).length>2_000_000)
            throw new TagtogException(413,"CONNECTOR_TOO_LARGE","Connector snapshot is too large");
        long seconds;
        try { if (time==null || !time.matches("[0-9]{1,12}")) throw new IllegalArgumentException(); seconds=Long.parseLong(time); }
        catch (RuntimeException ex) { throw denied(); }
        if (Math.abs(clock.instant().getEpochSecond()-seconds)>300 || signature==null || !signature.matches("[0-9a-f]{64}")) throw denied();
        if (!("POST".equals(method) || "GET".equals(method) && raw.isEmpty())) throw denied();
        String message=time+"\n"+method+"\n"+uri+"\n"+sha(raw);
        try {
            Mac mac=Mac.getInstance("HmacSHA256");mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8),"HmacSHA256"));
            if (!MessageDigest.isEqual(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)),HexFormat.of().parseHex(signature))) throw denied();
        } catch (TagtogException ex) { throw ex; } catch (Exception ex) { throw new IllegalStateException("Connector signature verification unavailable"); }
    }
    static String sha(String text) { try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8))); } catch(Exception ex){throw new IllegalStateException(ex);} }
    private static UUID uuid(String value) {
        try { UUID result=UUID.fromString(value);if (!result.toString().equals(value) || result.equals(new UUID(0,0))) throw new IllegalArgumentException();return result; }
        catch(RuntimeException ex){throw new TagtogException(503,"CONNECTOR_UNAVAILABLE","Connector source dataset is not configured");}
    }
    private static TagtogException denied(){return new TagtogException(403,"CONNECTOR_SIGNATURE_INVALID","Connector signature is invalid or expired");}
}
