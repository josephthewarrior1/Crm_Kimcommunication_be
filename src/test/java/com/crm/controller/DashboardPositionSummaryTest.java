package com.crm.controller;

import com.crm.domain.*;
import com.crm.repository.*;
import com.crm.service.SecurityHelper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DashboardPositionSummaryTest {
    private final DashboardController controller = new DashboardController();
    private final DashboardQueryRepository queries = mock(DashboardQueryRepository.class);
    private final CompanyRepository companies = mock(CompanyRepository.class);
    private final GroupRepository groups = mock(GroupRepository.class);

    @BeforeEach void setup() {
        var security = mock(SecurityHelper.class);
        when(security.getAuthenticatedUser("test")).thenReturn(AppUser.builder().id(1L).build());
        ReflectionTestUtils.setField(controller, "securityHelper", security);
        ReflectionTestUtils.setField(controller, "dashboardQueries", queries);
        ReflectionTestUtils.setField(controller, "companyRepository", companies);
        ReflectionTestUtils.setField(controller, "groupRepository", groups);
    }

    @Test void positionBucketsClassifyExactEnums() {
        record Example(PositionLevel position, String category) {}
        var examples = List.of(
                new Example(PositionLevel.C_LEVEL_GM_DIRECTOR, "cLevel"),
                new Example(PositionLevel.MANAGERIAL_HEAD, "managerial"),
                new Example(PositionLevel.STAFF, "staff"),
                new Example(PositionLevel.UNKNOWN, "other"),
                new Example(null, "other"));
        for (Example example : examples) {
            when(queries.countActiveContactsByPosition()).thenReturn(List.of(count(example.position(), 1)));
            Map<?, ?> response = response();
            Map<?, ?> summary = (Map<?, ?>) response.get("positionSummary");
            assertEquals(1L, number(summary, example.category()), example.toString());
            assertSummary(response, 1, example.category().equals("cLevel") ? 1 : 0,
                    example.category().equals("managerial") ? 1 : 0,
                    example.category().equals("staff") ? 1 : 0,
                    example.category().equals("other") ? 1 : 0);
            if (example.category().equals("other")) {
                assertEquals(1, otherPositions(response).size());
                assertEquals(example.position() == null ? null : example.position().getValue(),
                        otherPositions(response).get(0).get("position"));
            }
        }
        verify(queries, times(examples.size())).countActiveContactsByPosition();
    }

    @Test void otherPositionsKeepUnknownAndNullSeparateAndRankByCountThenNullLast() {
        for (int[] counts : new int[][]{{3, 2}, {2, 2}, {2, 3}}) {
            long total = counts[0] + counts[1];
            when(queries.countActiveContactsByPosition())
                    .thenReturn(List.of(count(null, counts[1]), count(PositionLevel.UNKNOWN, counts[0])));
            Map<?, ?> response = response();
            assertSummary(response, total, 0, 0, 0, total);
            List<Map<?, ?>> details = otherPositions(response);
            assertEquals(2, details.size());
            boolean nullFirst = counts[1] > counts[0];
            assertEquals(nullFirst ? null : "unknown", details.get(0).get("position"));
            assertEquals(nullFirst ? "unknown" : null, details.get(1).get("position"));
            assertEquals(Math.max(counts[0], counts[1]), number(details.get(0), "count"));
            assertEquals(Math.min(counts[0], counts[1]), number(details.get(1), "count"));
        }
        verify(queries, times(3)).countActiveContactsByPosition();
    }

    @Test void confirmedFlagsAppearWithoutChangingActivePositionTotals() {
        when(queries.countActiveContactsByPosition()).thenReturn(List.of(
                count(PositionLevel.C_LEVEL_GM_DIRECTOR, 1),
                count(PositionLevel.MANAGERIAL_HEAD, 1),
                count(PositionLevel.STAFF, 2)));
        var flag = mock(DashboardQueryRepository.FlagAlert.class);
        when(flag.getId()).thenReturn(77L);
        when(flag.getStatus()).thenReturn(FlagStatus.confirmed);
        when(queries.findRecentFlags(List.of(FlagStatus.suspected, FlagStatus.confirmed), PageRequest.of(0, 20)))
                .thenReturn(List.of(flag));

        Map<?, ?> response = response();

        assertSummary(response, 4, 1, 1, 2, 0);
        assertEquals(1, ((List<?>) response.get("flaggedAlerts")).size());
        verify(queries).countActiveContactsByPosition();
    }

    @Test void unauthenticatedRequestsDoNotReadAndEmptyDashboardHasZeroPositionCounts() {
        assertEquals(401, controller.getDashboardSummary(null).getStatusCode().value());
        verifyNoInteractions(queries, companies, groups);
        when(queries.countActiveContactsByPosition()).thenReturn(List.of());
        assertSummary(response(), 0, 0, 0, 0, 0);
        verify(queries).countActiveContactsByPosition();
        verify(queries, never()).countEventAttendance(any(), any());
    }

    private Map<?, ?> response() {
        var response = controller.getDashboardSummary("test");
        assertEquals(200, response.getStatusCode().value());
        return (Map<?, ?>) response.getBody();
    }

    private static void assertSummary(Map<?, ?> response, long total, long cLevel, long managerial, long staff, long other) {
        Map<?, ?> summary = (Map<?, ?>) response.get("positionSummary");
        assertNotNull(summary);
        assertEquals(total, number(summary, "total"));
        assertEquals(cLevel, number(summary, "cLevel"));
        assertEquals(managerial, number(summary, "managerial"));
        assertEquals(staff, number(summary, "staff"));
        assertEquals(other, number(summary, "other"));
        List<Map<?, ?>> details = otherPositions(response);
        assertNotNull(details);
        details.forEach(detail -> assertTrue(detail.containsKey("position")));
        assertEquals(other, details.stream().mapToLong(detail -> number(detail, "count")).sum());
        if (other == 0) assertEquals(List.of(), details);
        assertEquals(total, number(summary, "cLevel") + number(summary, "managerial")
                + number(summary, "staff") + number(summary, "other"));
        assertEquals(total, number((Map<?, ?>) response.get("metrics"), "totalDatabase"));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<?, ?>> otherPositions(Map<?, ?> response) {
        return (List<Map<?, ?>>) ((Map<?, ?>) response.get("positionSummary")).get("otherPositions");
    }

    private static long number(Map<?, ?> values, String key) {
        return ((Number) values.get(key)).longValue();
    }

    private static DashboardQueryRepository.PositionCount count(PositionLevel position, long total) {
        return new DashboardQueryRepository.PositionCount() {
            public PositionLevel getPositionLevel() { return position; }
            public long getTotal() { return total; }
        };
    }
}
