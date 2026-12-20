package com.crm.repository;

import com.crm.domain.FlaggedIdentity;
import com.crm.domain.FlagReason;
import com.crm.domain.FlagStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.util.List;

@Repository
public interface FlaggedIdentityRepository extends JpaRepository<FlaggedIdentity, Long> {
    @Query("""
            select f.id from FlaggedIdentity f
            where (:query = '' or locate(:query, lower(f.nameUsed)) > 0
                or locate(:query, lower(f.emailUsed)) > 0 or locate(:query, f.phoneUsed) > 0
                or locate(:query, lower(cast(f.flagReason as string))) > 0
                or locate(:query, lower(f.evidenceNotes)) > 0)
            and (:status = '' or lower(cast(f.status as string)) = :status)
            and (:reason = '' or lower(cast(f.flagReason as string)) = :reason)
            order by f.id desc
            """)
    Page<Long> pageIds(@Param("query") String query, @Param("status") String status,
                       @Param("reason") String reason, Pageable pageable);

    @Query("""
            select f from FlaggedIdentity f
            left join fetch f.database d left join fetch d.emails
            left join fetch d.company c left join fetch c.group
            left join fetch d.branch left join fetch f.event
            where f.id in :ids order by f.id desc
            """)
    List<FlaggedIdentity> pageDetails(@Param("ids") List<Long> ids);

    record StatusCount(FlagStatus status, long amount) {}

    @Query("select new com.crm.repository.FlaggedIdentityRepository$StatusCount(f.status, count(f)) from FlaggedIdentity f group by f.status")
    List<StatusCount> statusCounts();

    // The Database page renders these associations for every flag in the snapshot.
    @org.springframework.data.jpa.repository.Query("""
            select f from FlaggedIdentity f
            left join fetch f.database d
            left join fetch d.emails
            left join fetch d.company c
            left join fetch c.group
            left join fetch d.branch
            left join fetch f.event
            order by f.id
            """)
    java.util.List<FlaggedIdentity> findSnapshot();

    java.util.List<FlaggedIdentity> findByDatabaseIsNull();
    boolean existsByDatabaseIdAndFlagReasonAndStatusNot(Long databaseId, FlagReason flagReason, FlagStatus status);
    void deleteByDatabaseId(Long databaseId);
}

