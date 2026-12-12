package com.crm.service;

import com.crm.controller.AuditLogController;
import com.crm.domain.AppUser;
import com.crm.domain.AuditLog;
import com.crm.repository.AuditLogRepository;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SyncHistoryTest {
    @Test void activityRequestsCannotSupplySystemSummariesOrReplaceARecord() {
        var browser = new AuditLogController();
        assertEquals(400, browser.recordLog(AuditLog.builder().module("TAGTOG_SYNC").build(), null, null)
                .getStatusCode().value());
        assertEquals(400, browser.recordLog(AuditLog.builder().id(10L).module("EVENT").build(), null, null)
                .getStatusCode().value());
    }

    @Test @SuppressWarnings("unchecked")
    void entriesAreBoundedRedactedAndDistinguishAReplayFromAFailure() {
        var service = new AuditLogService();
        var repo = mock(AuditLogRepository.class);
        ReflectionTestUtils.setField(service, "auditLogRepository", repo);
        var rows = new ArrayList<AuditLog>();
        when(repo.save(any())).thenAnswer(call -> {
            AuditLog row = call.getArgument(0);
            rows.add(row);
            return row;
        });
        var actor = AppUser.builder().id(7L).username("demo@example.test").build();
        service.recordSync(actor,42L,AuditLogService.SyncSource.PMS,0,0,1,0,0);
        service.recordSync(actor,42L,AuditLogService.SyncSource.EMS,1,2,3,4,5);
        service.recordSyncFailure(actor,42L,AuditLogService.SyncSource.EMS);
        when(repo.findAll(any(Specification.class),any(Pageable.class))).thenReturn(new PageImpl<>(rows));
        var history = service.syncHistory(42L,7L);
        verify(repo).findAll(any(Specification.class),argThat((Pageable p) -> p.getPageSize() == 20
                && p.getSort().getOrderFor("createdAt").isDescending()));
        assertTrue(rows.stream().allMatch(row -> row.getTargetId() == 42L && row.getUserId() == 7L
                && row.getCreatedAt() != null && row.getUsername().equals("Staf CRM")));
        assertEquals("PMS",history.get(0).source());
        assertEquals("Event · 0 baru · 0 diperbarui · 1 dilewati",history.get(0).summary());
        assertEquals("Peserta event · 1 baru · 2 diperbarui · 3 dilewati · 4 ditautkan · 5 registrasi ditolak",
                history.get(1).summary());
        assertFalse(history.get(1).failed());
        assertTrue(history.get(2).failed());
        assertFalse(history.get(2).summary().contains("baru"));
        assertFalse(history.toString().contains("@"));
    }
}
