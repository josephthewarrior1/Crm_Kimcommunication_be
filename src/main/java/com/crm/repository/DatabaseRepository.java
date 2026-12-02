package com.crm.repository;

import com.crm.domain.Database;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Repository
public interface DatabaseRepository extends JpaRepository<Database, Long> {
    @org.springframework.data.jpa.repository.Query(value = "SELECT pg_try_advisory_xact_lock(1129467209, :destinationKey)", nativeQuery = true)
    boolean tryLockImportDestination(@org.springframework.data.repository.query.Param("destinationKey") int destinationKey);

    @org.springframework.data.jpa.repository.Query("select distinct d from Database d left join fetch d.emails where d.databaseDestination = :destination order by d.id")
    List<Database> findForExcelImport(@org.springframework.data.repository.query.Param("destination") com.crm.domain.DatabaseDestination destination);

    boolean existsByBranchId(Long branchId);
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

    @Query("""
            select new com.crm.repository.InstitutionParticipant(
                d.id, d.firstName, d.lastName, d.institutionName, d.jobTitle, d.positionLevel)
            from Database d
            where d.institutionCompanyId = :companyId
              and d.databaseDestination = com.crm.domain.DatabaseDestination.PARTICIPANT
              and (d.isActive is null or d.isActive = true)
              and not exists (
                select 1 from FlaggedIdentity f
                where f.database = d and f.status = com.crm.domain.FlagStatus.confirmed
              )
            order by d.id
            """)
    Page<InstitutionParticipant> findVisibleInstitutionParticipants(@Param("companyId") Long companyId, Pageable pageable);

    boolean existsByInstitutionCompanyId(Long companyId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select d from Database d where d.id = :id")
    Optional<Database> findByIdForInstitutionUpdate(@Param("id") Long id);

    @Modifying
    @Query(value = """
            update databases set institution_company_id = :companyId, institution_name = :name, updated_at = :updatedAt,
              institution_import_names = case when cast(:previousName as text) is null then institution_import_names
                                              else array[cast(:previousName as text)] end
            where id = :id
            """, nativeQuery = true)
    void updateInstitution(@Param("id") Long id, @Param("companyId") Long companyId,
                           @Param("name") String name, @Param("previousName") String previousName,
                           @Param("updatedAt") LocalDateTime updatedAt);
}
