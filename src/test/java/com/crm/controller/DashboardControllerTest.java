package com.crm.controller;

import com.crm.domain.*;
import com.crm.repository.*;
import com.crm.service.SecurityHelper;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.*;
import java.util.stream.IntStream;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DashboardControllerTest {
    @Test void industrySummaryRequiresAuthenticationAndDoesNotReadOnFailure() {
        DashboardController controller = new DashboardController();
        CompanyRepository companies = mock(CompanyRepository.class);
        ReflectionTestUtils.setField(controller,"companyRepository",companies);
        ReflectionTestUtils.setField(controller,"securityHelper",mock(SecurityHelper.class));
        assertEquals(401, controller.getIndustrySummary(null).getStatusCode().value());
        verifyNoInteractions(companies);
    }

    @Test void industrySummaryReturnsAllBucketsAndReconcilesTotalsIncludingInactiveContacts() {
        DashboardController controller = new DashboardController();
        CompanyRepository companies = mock(CompanyRepository.class);
        SecurityHelper security = mock(SecurityHelper.class);
        when(security.getAuthenticatedUser("test")).thenReturn(AppUser.builder().id(1L).build());
        ReflectionTestUtils.setField(controller,"companyRepository",companies);
        ReflectionTestUtils.setField(controller,"securityHelper",security);
        var rows = IntStream.rangeClosed(1,9).mapToObj(i -> industry("Industry " + i,1,3,2,1)).collect(java.util.stream.Collectors.toCollection(ArrayList::new));
        rows.add(industry("Unspecified",0,1,1,0));
        rows.add(industry("No contacts",2,0,0,0));
        when(companies.summarizeIndustries()).thenReturn(rows);
        Map<?,?> body = (Map<?,?>)controller.getIndustrySummary("test").getBody();
        assertEquals(11,((List<?>)body.get("items")).size());
        assertEquals(Map.of("industries",11,"companies",11L,"databases",28L,"activeDatabases",19L,"inactiveDatabases",9L),body.get("totals"));
        when(companies.summarizeIndustries()).thenReturn(List.of());
        body = (Map<?,?>)controller.getIndustrySummary("test").getBody();
        assertEquals(List.of(),body.get("items"));
        assertEquals(Map.of("industries",0,"companies",0L,"databases",0L,"activeDatabases",0L,"inactiveDatabases",0L),body.get("totals"));
        verify(companies,never()).findAll();
    }

    private CompanyRepository.IndustrySummary industry(String name,long companies,long total,long active,long inactive) {
        return new CompanyRepository.IndustrySummary() {
            public String getIndustry() { return name; }
            public long getCompanyCount() { return companies; }
            public long getDatabaseCount() { return total; }
            public long getActiveDatabaseCount() { return active; }
            public long getInactiveDatabaseCount() { return inactive; }
        };
    }

    @Test void allIndustriesAreReturnedNotOnlySixAndCountCompanies() {
        DashboardController controller=new DashboardController();
        CompanyRepository companies=mock(CompanyRepository.class);
        SecurityHelper security=mock(SecurityHelper.class);
        AppUser admin=AppUser.builder().id(1L).build();
        when(security.getAuthenticatedUser("test")).thenReturn(admin);
        when(security.hasRole(admin,Role.ADMIN)).thenReturn(true);
        var queries = mock(DashboardQueryRepository.class);
        List<DashboardQueryRepository.IndustryCount> rows = new ArrayList<>(
                IntStream.rangeClosed(1,9).mapToObj(i->industryCount("Industry "+i, 1L)).toList());
        rows.add(industryCount(" Industry 1 ", 1L));
        rows.add(industryCount(" ", 1L));
        when(queries.countCompaniesByIndustry()).thenReturn(rows);
        ReflectionTestUtils.setField(controller,"companyRepository",companies);
        ReflectionTestUtils.setField(controller,"securityHelper",security);
        ReflectionTestUtils.setField(controller,"groupRepository",mock(GroupRepository.class));
        ReflectionTestUtils.setField(controller,"dashboardQueries",queries);
        Map<?,?> response=(Map<?,?>)controller.getDashboardSummary("test").getBody();
        List<?> industries=(List<?>)response.get("industryDistribution");
        assertEquals(10,industries.size());
        assertEquals(Map.of("name","Industry 1","value",2L),industries.get(0));
        assertEquals(11L,industries.stream().mapToLong(item->(Long)((Map<?,?>)item).get("value")).sum());
        verify(companies,never()).findAll();
    }

    @Test void nonAdminCountsOnlyAllowedEventsAndReadsAttendanceForRecentMatches() {
        var controller = new DashboardController();
        var queries = mock(DashboardQueryRepository.class);
        var security = mock(SecurityHelper.class);
        var allowedIds = Set.of(4L, 8L, 17L);
        when(security.getAuthenticatedUser("test")).thenReturn(AppUser.builder().id(3L).allowedEventIds(allowedIds).build());
        ReflectionTestUtils.setField(controller,"dashboardQueries",queries);
        ReflectionTestUtils.setField(controller,"companyRepository",mock(CompanyRepository.class));
        ReflectionTestUtils.setField(controller,"groupRepository",mock(GroupRepository.class));
        ReflectionTestUtils.setField(controller,"securityHelper",security);

        var event = mock(DashboardQueryRepository.RecentEvent.class);
        when(event.getId()).thenReturn(8L);
        when(event.getName()).thenReturn("This event name is longer than twenty characters");
        var eventWithoutParticipants = mock(DashboardQueryRepository.RecentEvent.class);
        when(eventWithoutParticipants.getId()).thenReturn(4L);
        when(eventWithoutParticipants.getName()).thenReturn("No participants");
        var attendance = mock(DashboardQueryRepository.EventAttendance.class);
        when(attendance.getEventId()).thenReturn(8L);
        when(attendance.getInvited()).thenReturn(9L);
        when(attendance.getAttended()).thenReturn(3L);
        when(queries.countByIdIn(allowedIds)).thenReturn(2L);
        when(queries.findRecentEventsForIds(allowedIds, PageRequest.of(0, 5))).thenReturn(List.of(event, eventWithoutParticipants));
        when(queries.countEventAttendance(List.of(8L, 4L), AttendanceStatus.attended)).thenReturn(List.of(attendance));

        Map<?, ?> response = (Map<?, ?>) controller.getDashboardSummary("test").getBody();
        assertEquals(2L, ((Map<?, ?>) response.get("metrics")).get("totalEvents"));
        var items = (List<?>) response.get("eventAttendancePerformance");
        assertEquals(List.of(
                Map.of("name", "This event name is l...", "Invited", 9L, "Attended", 3L),
                Map.of("name", "No participants", "Invited", 0L, "Attended", 0L)), items);
        verify(queries, never()).count();
        verify(queries, never()).findRecentEvents(any());
    }

    private DashboardQueryRepository.IndustryCount industryCount(String name, long total) {
        return new DashboardQueryRepository.IndustryCount() {
            public String getIndustry() { return name; }
            public long getTotal() { return total; }
        };
    }
}
