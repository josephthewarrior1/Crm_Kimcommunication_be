# Shared-office CRM (local Docker pilot)

This opt-in build runs one CRM JVM and one PostgreSQL database for multiple TAGTOG offices. The ordinary Maven build and Dockerfile continue to build the dedicated-office CRM.

## Build

With Python 3.10+, Git, Maven and JDK 17 installed, run from the repository root:

```sh
mvn test
python profiles/shared-office/build.py
```

The second command copies native sources into a temporary build directory, applies the reviewed CRM changes, runs the profile test and atomically replaces `target/crm-shared-office.jar`. Use `--output` for a separate new jar. The patch fails closed if a relevant native implementation changes incompatibly. For an offline Maven cache add `--offline`.

To use Docker, configure the existing service with build context `.` and Dockerfile `profiles/shared-office/Dockerfile` once. Each update uses `git pull --ff-only` followed by `docker compose up -d --build <service>`. Build without starting a service using `docker build -f profiles/shared-office/Dockerfile -t crm-shared-office .`. Both methods use the same profile build and test. The database setup below is separate from image updates.

## Local database setup

Use a separate PostgreSQL 17 cluster and create an empty database named `crm_single`. Provision `crm_single_app` and `crm_single_onboard` as separate LOGIN NOINHERIT roles without memberships, superuser, role creation, database creation or RLS bypass privileges. Provide credentials through your local secret store. The phase-2 migration creates the NOLOGIN control role.

1. Generate a trusted, plain schema-only dump of the native TAGTOG CRM version in this checkout with `pg_dump --schema-only --no-owner --no-acl`. The migration checks its native tables, keys, unique indexes and email trigger.
2. Run `python profiles/shared-office/db/render_schema.py native-schema.sql shared-schema.sql`. Apply the output as local postgres to the empty target with `psql -X -d crm_single -f shared-schema.sql`. Keys, relationships and unique indexes include the office. Access starts closed.
3. To import existing dedicated offices, run `python profiles/shared-office/db/import_office.py dedicated-data.sql --source-office SOURCE --target-office TARGET --dataset DATASET | psql -X -d crm_single` for each authorized plain PostgreSQL data-only dump. Check both process statuses or enable `pipefail`. The source marker must match the supplied office and dataset. The importer retains native record IDs, maps connector ownership, preserves sequence watermarks, skips historical sessions and locks imported password hashes. Apply datasets in sequence before phase 2. Each office import runs in one transaction.
4. Set `CRM_OFFICE_BIND_KEY` to a private random 64-character base64url key and `TAGTOG_IAM_ISSUER` to the exact IAM issuer used by the CRM backend. Apply `psql -X -d crm_single -f profiles/shared-office/db/02-session-scopes.sql`. Use the app login for the JVM. Reserve the onboarding login for provisioning. Confirm per-office source counts and dataset markers before routing users.
5. To check the schema without importing any office data, `python profiles/shared-office/db/test_local.py native-schema.sql` creates a disposable, network-isolated PostgreSQL instance from an installed `postgres:17-bookworm` image. The test generates two fixture offices that share the same native user ID and email address.

The migration preserves existing linked identities for explicit reconciliation. A first-time IAM subject whose office already contains an account with that email needs the established identity-link workflow. Registering an office with a new subject creates its office-scoped actor and dataset within one transaction.

## Runtime and manual sync

Apply `profiles/shared-office/db/06-preserve-crm-roles.sql` to existing shared CRM databases when updating the login implementation. New office staff start as PIC. Subsequent logins keep the roles assigned in CRM. An office owner who becomes staff loses an administrator grant inherited from ownership. Older managed profiles have no record of how their administrator role was granted. If a staff account in that group needs administrator access, a CRM administrator can explicitly save its Admin role in the native user management screen. Existing imported native role assignments remain in effect.

For the CRM Admin EMS picker, apply `profiles/shared-office/db/05-office-ems-source.sql` to an existing shared CRM database. Supply each office's `crmAdminReadUrl` and `crmAdminReadSecret` in its read-only sync registry alongside the CRM and EMS dataset IDs. The URL must identify the clone's `/api/integrations/tagtog/crm-admin/ems-read` endpoint. The dedicated-database profile uses `TAGTOG_CRM_ADMIN_EMS_READ_URL`, `TAGTOG_CRM_ADMIN_READ_SECRET` and `TAGTOG_SYNC_EMS_DATASET_ID`, and runs the migration through Liquibase. IAM must return CRM and EMS in the active office package's `officeApplications`. Selecting an event saves the EMS dataset and event ID. Preview and confirmation fetch the source again within the signed office scope.

Configure the normal TAGTOG SSO client, callback URI, issuer and secret. Register the client with IAM for shared offices. Set `TAGTOG_SSO_ENABLED=true`, `TAGTOG_COMPANY_ID=0`, `CRM_OFFICE_BIND_KEY`, and Spring datasource credentials for `crm_single_app`. Keep Hibernate DDL and Liquibase off for this prepared target. Match the pilot application's ORM/cache settings (second-level and query caches off). Run the optional jar. The existing Next.js CRM BFF uses the normal server-side exchange and reports the office from the verified identity.

To enable manual PMS/EMS imports in selected offices, set `TAGTOG_PROJECT_CONNECTOR_ENABLED=true` and point `TAGTOG_SHARED_SYNC_REGISTRY` at a private read-only JSON file indexed by the verified numeric office ID. Each row carries `companyId`, `crmDatasetId`, `pmsDatasetId`, `emsDatasetId` and that office's own `crmSecret`. The three UUIDs must be distinct and the CRM UUID must match the authenticated native database marker. The Portal holds corresponding server-side configuration. No credentials, customer rows or runtime registry belong in this directory.

Transactions derive tenant scope from the verified native session. Portal requests retain the native CRM role, signed preview/apply and conflict checks. The local pilot covered manual sync. Deployments that need background service actors require separate validation.

## Importing a selected PMS project

For this two-application flow the office registry needs only `companyId`, `pmsDatasetId`, `crmDatasetId` and `crmSecret`. Use the matching Portal registration. Confirming a project creates its classified CRM event or refreshes its name and dates. The event exposes its latest confirmed PMS Add-on as a read-only field. A changed Add-on appends a Package note while preserving previous notes. Events imported before this field was introduced receive it on their next confirmation. Source keys use the verified PMS dataset and project ID. Legacy unverified PMS IDs, locally edited import fields and existing full-sync links require review.

For a shared database prepared before this change, run `psql -X -d crm_single -f profiles/shared-office/db/03-project-import.sql`, followed by `psql -X -d crm_single -f profiles/shared-office/db/04-project-import-add-on.sql`, once as its local migration owner before enabling the updated CRM. New shared databases rendered from the updated native schema already contain the columns. Dedicated databases receive the same columns through Liquibase.
