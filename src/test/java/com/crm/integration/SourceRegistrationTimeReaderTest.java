package com.crm.integration;

import com.crm.domain.EventParticipant;
import com.crm.tagtog.TagtogException;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import java.sql.ResultSet;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SourceRegistrationTimeReaderTest {
    @Test void sourceReadIsScopedBoundedAndUsesTypedOffsetClockWithoutMutatingNativeDates()throws Exception{
        var jdbc=mock(JdbcTemplate.class);var config=mock(ProjectConnectorConfig.class);config.enabled=true;
        var scope=new ProjectConnectorConfig.Scope(3,UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID());when(config.scope()).thenReturn(scope);
        var clock=OffsetDateTime.parse("2026-11-16T11:04:04.123456+07:00");
        doAnswer(call->{String sql=call.getArgument(0);assertTrue(sql.contains("ep.event_id=p.event_id"));assertTrue(sql.contains("p.crm_dataset_id=? AND p.ems_dataset_id=?"));Object[] args=Arrays.copyOfRange(call.getArguments(),2,call.getArguments().length);assertEquals(scope.companyId(),args[0]);assertEquals(scope.pmsDatasetId(),args[1]);assertEquals(scope.datasetId(),args[2]);assertEquals(scope.emsDatasetId(),args[3]);var rs=mock(ResultSet.class);when(rs.getLong("participant_id")).thenReturn(1355L);when(rs.getObject("source_registered_at",OffsetDateTime.class)).thenReturn(clock);((RowCallbackHandler)call.getArgument(1)).processRow(rs);return null;}).when(jdbc).query(anyString(),any(RowCallbackHandler.class),any(Object[].class));
        var nativeTime=LocalDateTime.parse("2026-11-16T18:04:04");var imported=EventParticipant.builder().id(1355L).requestedAt(nativeTime).createdAt(nativeTime).build();var manual=EventParticipant.builder().id(1356L).requestedAt(nativeTime).createdAt(nativeTime).build();
        var result=new SourceRegistrationTimeReader(jdbc,config).enrich(List.of(imported,manual));assertSame(imported,result.get(0));assertEquals("2026-11-16T04:04:04.123456Z",imported.getSourceRegisteredAt());assertNull(manual.getSourceRegisteredAt());assertEquals(nativeTime,imported.getRequestedAt());assertEquals(nativeTime,imported.getCreatedAt());verify(jdbc,never()).update(anyString(),any(Object[].class));
    }
    @Test void disabledConnectorAndEmptyListsNeverReadSourceTables(){var jdbc=mock(JdbcTemplate.class);var config=mock(ProjectConnectorConfig.class);var reader=new SourceRegistrationTimeReader(jdbc,config);assertTrue(reader.enrich(List.of()).isEmpty());reader.enrich(List.of(EventParticipant.builder().id(1L).build()));verifyNoInteractions(jdbc);verifyNoInteractions(config);}
    @Test void largeReadUsesBoundedBatchesRatherThanPerParticipantQueries(){var jdbc=mock(JdbcTemplate.class);var config=mock(ProjectConnectorConfig.class);config.enabled=true;when(config.scope()).thenReturn(new ProjectConnectorConfig.Scope(3,UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID()));var rows=new ArrayList<EventParticipant>();for(long id=1;id<=1001;id++)rows.add(EventParticipant.builder().id(id).build());new SourceRegistrationTimeReader(jdbc,config).enrich(rows);verify(jdbc,times(3)).query(anyString(),any(RowCallbackHandler.class),any(Object[].class));verify(jdbc,never()).update(anyString(),any(Object[].class));}
}
