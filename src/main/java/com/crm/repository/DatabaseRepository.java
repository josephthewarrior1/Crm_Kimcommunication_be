package com.crm.repository;

import com.crm.domain.Database;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import java.util.List;

@Repository
public interface DatabaseRepository extends JpaRepository<Database, Long> {
    @org.springframework.data.jpa.repository.Query(value = "SELECT pg_try_advisory_xact_lock(1129467209, :destinationKey)", nativeQuery = true)
    boolean tryLockImportDestination(@org.springframework.data.repository.query.Param("destinationKey") int destinationKey);

    // Serialize changes to a contact's email collection, including concurrent promotions.
    @Query(value = "select id from databases where id = :id for update", nativeQuery = true)
    Long lockContact(@Param("id") Long id);

    boolean existsByBranchId(Long branchId);

    // Only load the winning profile. Hydrating every contact also fetches every email.
    // Keep the same subscriber digits as SuspiciousIdentityService.extractSubscriberDigits.
    @Query(value = """
            select d.id from databases d
            where :scope in ('COMPANY', 'PARTICIPANT')
              and coalesce(d.database_destination, 'COMPANY') = :scope
              and ((:phone <> '' and regexp_replace(
                    regexp_replace(d.mobile_phone, '[^0-9]', '', 'g'), '^(62|0)', '') = :phone)
                or (:email <> '' and d.id in (
                    select e.database_id from database_emails e where lower(trim(e.email)) = :email)))
            order by d.id
            limit 1
            """, nativeQuery = true)
    java.util.Optional<Long> firstFlagMatchId(@Param("scope") String scope,
            @Param("phone") String subscriberDigits, @Param("email") String email);

    // Managers may also need to identify a restricted profile that the ordinary directory omits.
    @Query("""
            select d.id from Database d left join d.company c
            where (d.databaseDestination is null or d.databaseDestination <> com.crm.domain.DatabaseDestination.BOTH)
            and (:query = '' or locate(:query, lower(concat(coalesce(d.firstName, ''), ' ', coalesce(d.lastName, '')))) > 0
                or locate(:query, lower(c.name)) > 0 or locate(:query, lower(d.institutionName)) > 0
                or locate(:query, d.mobilePhone) > 0
                or exists (select 1 from DatabaseEmail e where e.database = d and locate(:query, lower(e.email)) > 0))
            order by lower(d.firstName), lower(d.lastName), d.id
            """)
    Page<Long> searchFlagProfileIds(@Param("query") String query, Pageable pageable);

    @Query("""
        select count(d) > 0 from Database d where d.id = :id and (
          exists (select 1 from FlaggedIdentity f where f.database = d and f.status = com.crm.domain.FlagStatus.confirmed)
          or exists (select 1 from RemovalRequest r where r.database = d and r.status <> com.crm.domain.RemovalStatus.rejected)
        )
        """)
    boolean hasContactRestriction(@Param("id") Long id);
    interface UploadCount {
        Long getUserId();
        String getMethod();
        long getTotal();
    }

    @org.springframework.data.jpa.repository.Query("""
            select d.createdByUserId as userId, d.entryMethod as method, count(d) as total
            from Database d
            where d.createdByUserId in :userIds and d.createdAt >= :start and d.createdAt < :end
              and d.entryMethod in ('manual', 'excel_import')
            group by d.createdByUserId, d.entryMethod
            """)
    List<UploadCount> countUploads(java.util.Collection<Long> userIds,
                                  java.time.LocalDateTime start, java.time.LocalDateTime end);

    List<Database> findByFirstNameIgnoreCaseAndLastNameIgnoreCase(String firstName, String lastName);
    List<Database> findByFirstNameIgnoreCase(String firstName);
    List<Database> findByMobilePhone(String mobilePhone);
    List<Database> findByNormalizedPhone(String normalizedPhone);

    @Query("""
            select d from Database d
            left join fetch d.emails
            left join fetch d.company company
            left join fetch company.group
            left join fetch d.branch
            where d.isActive is null or d.isActive = true
            """)
    List<Database> findAllWithSearchDetails();

    @Query("""
            select new com.crm.repository.DatabaseSearchRow(
                d.id, d.databaseDestination, d.salutation, d.firstName, d.lastName, d.jobTitle,
                d.positionLevel, d.specialityDivision, d.mobilePhone, d.normalizedPhone, d.source,
                d.institutionName, d.participantCategory, d.organizationGroupName, d.organizationBrandName,
                d.organizationAddress, d.organizationOfficePhone, d.organizationIndustry, d.organizationSizeRevenue,
                d.organizationSizeEmployee, d.organizationBranchName, d.organizationPostalCode, d.organizationWebsite,
                company.id, company.name, company.brandName, company.industry, company.website, company.city,
                company.address, company.officePhone, companyGroup.id, companyGroup.name,
                branch.id, branch.companyId, branch.name, branch.city, branch.address, branch.officePhone,
                email.email, email.emailType, email.isCorporate)
            from Database d
            left join d.company company
            left join company.group companyGroup
            left join d.branch branch
            left join d.emails email
            where (d.isActive is null or d.isActive = true)
              and (d.databaseDestination is null or d.databaseDestination <> com.crm.domain.DatabaseDestination.BOTH)
              and not exists (
                select 1 from FlaggedIdentity f
                where f.database = d and f.status = com.crm.domain.FlagStatus.confirmed
              )
            order by d.id
            """)
    List<DatabaseSearchRow> findVisibleSearchRows();

    @Query("""
            select d from Database d
            left join fetch d.emails
            left join fetch d.company company
            left join fetch company.group
            left join fetch d.branch
            where d.id in :ids
            """)
    List<Database> findSearchDetailsByIdIn(@Param("ids") List<Long> ids);
}
