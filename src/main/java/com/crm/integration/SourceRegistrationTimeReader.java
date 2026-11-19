package com.crm.integration;

import com.crm.domain.EventParticipant;
import com.crm.tagtog.TagtogException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.OffsetDateTime;
import java.util.*;

/** Bounded scoped lookup; it never writes a native entity or synthesizes an import timestamp. */
@Service
public class SourceRegistrationTimeReader {
    private final JdbcTemplate jdbc;
    private final ProjectConnectorConfig config;
    public SourceRegistrationTimeReader(JdbcTemplate jdbc,ProjectConnectorConfig config){this.jdbc=jdbc;this.config=config;}
    @Transactional(readOnly=true)
    public List<EventParticipant> enrich(List<EventParticipant> participants){
        participants.forEach(p->p.setSourceRegisteredAt(null));
        if(participants.isEmpty()||!config.enabled)return participants;
        var scope=config.scope();var ids=participants.stream().map(EventParticipant::getId).filter(Objects::nonNull).filter(id->id>0).distinct().toList();
        Map<Long,String> values=new HashMap<>();
        for(int start=0;start<ids.size();start+=500){var batch=ids.subList(start,Math.min(start+500,ids.size()));var args=new ArrayList<Object>(List.of(scope.companyId(),scope.pmsDatasetId(),scope.datasetId(),scope.emsDatasetId()));args.addAll(batch);
            jdbc.query("SELECT r.participant_id,r.source_registered_at FROM public.tagtog_crm_registration_links r JOIN public.tagtog_crm_project_links p ON p.company_id=r.company_id AND p.pms_dataset_id=r.pms_dataset_id AND p.pms_project_id=r.pms_project_id JOIN public.event_participants ep ON ep.id=r.participant_id AND ep.event_id=p.event_id WHERE r.company_id=? AND r.pms_dataset_id=? AND p.crm_dataset_id=? AND p.ems_dataset_id=? AND r.source_registered_at IS NOT NULL AND r.participant_id IN ("+String.join(",",Collections.nCopies(batch.size(),"?"))+")",rs->{long id=rs.getLong("participant_id");OffsetDateTime clock=rs.getObject("source_registered_at",OffsetDateTime.class);if(clock!=null&&values.putIfAbsent(id,clock.toInstant().toString())!=null)throw new TagtogException(503,"SOURCE_TIME_AMBIGUOUS","Registration source mapping is ambiguous");},args.toArray());
        }
        participants.forEach(p->p.setSourceRegisteredAt(values.get(p.getId())));return participants;
    }
}
