package com.crm.repository;

import com.crm.domain.FlaggedIdentity;
import com.crm.domain.FlagReason;
import com.crm.domain.FlagStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface FlaggedIdentityRepository extends JpaRepository<FlaggedIdentity, Long> {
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

