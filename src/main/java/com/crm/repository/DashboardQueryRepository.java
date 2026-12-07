package com.crm.repository;

import com.crm.domain.AttendanceStatus;
import com.crm.domain.Event;
import com.crm.domain.FlagReason;
import com.crm.domain.FlagStatus;
import com.crm.domain.PositionLevel;
import java.util.Collection;
import java.util.List;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

public interface DashboardQueryRepository extends Repository<Event, Long> {
    interface IndustryCount {
        String getIndustry();
        long getTotal();
    }

    @Query("select c.industry as industry, count(c) as total from Company c group by c.industry")
    List<IndustryCount> countCompaniesByIndustry();

    interface PositionCount {
        PositionLevel getPositionLevel();
        long getTotal();
    }

    @Query("""
            select d.positionLevel as positionLevel, count(d) as total
            from Database d
            where d.isActive is null or d.isActive = true
            group by d.positionLevel
            """)
    List<PositionCount> countActiveContactsByPosition();

    interface RecentEvent {
        Long getId();
        String getName();
    }

    long count();

    long countByIdIn(Collection<Long> eventIds);

    @Query("""
            select e.id as id, e.name as name from Event e
            order by e.dateStart desc nulls last, e.id desc
            """)
    List<RecentEvent> findRecentEvents(Pageable page);

    @Query("""
            select e.id as id, e.name as name from Event e
            where e.id in :eventIds
            order by e.dateStart desc nulls last, e.id desc
            """)
    List<RecentEvent> findRecentEventsForIds(@Param("eventIds") Collection<Long> eventIds, Pageable page);

    interface EventAttendance {
        Long getEventId();
        long getInvited();
        long getAttended();
    }

    @Query("""
            select p.event.id as eventId, count(p) as invited,
                sum(case when p.attendanceStatus = :attended then 1 else 0 end) as attended
            from EventParticipant p
            where p.event.id in :eventIds
            group by p.event.id
            """)
    List<EventAttendance> countEventAttendance(
            @Param("eventIds") Collection<Long> eventIds, @Param("attended") AttendanceStatus attended);

    interface FlagAlert {
        Long getId();
        String getNameUsed();
        String getEmailUsed();
        String getPhoneUsed();
        FlagReason getFlagReason();
        String getEvidenceNotes();
        FlagStatus getStatus();
    }

    @Query("""
            select f.id as id, f.nameUsed as nameUsed, f.emailUsed as emailUsed, f.phoneUsed as phoneUsed,
                f.flagReason as flagReason, f.evidenceNotes as evidenceNotes, f.status as status
            from FlaggedIdentity f where f.status in :statuses
            order by f.createdAt desc nulls last, f.id asc
            """)
    List<FlagAlert> findRecentFlags(@Param("statuses") Collection<FlagStatus> statuses, Pageable page);
}
