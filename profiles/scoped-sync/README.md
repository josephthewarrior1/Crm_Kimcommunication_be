# Manual connector window for an existing participant

An operator can enable a temporary manual sync for one existing PMS project, EMS event and CRM participant event in a dedicated TAGTOG CRM clone. The participant and all three connector records must already exist. The signed Portal request still uses the caller's ordinary CRM session. The caller must be the assigned CRM manager selected when opening the window.

## Open a window

1. Identify the CRM runtime database role, tenant marker, each partner dataset UUID, Portal issuer and subject, and the native IDs of the project, both events, the EMS registration and its existing CRM participant.
2. On the dedicated CRM database, run `open-window.sql` with psql as the operator that owns the relevant tables. Supply `runtime_role`, `company_id`, `pms_dataset_id`, `ems_dataset_id`, `crm_dataset_id`, `issuer`, `actor_subject`, `project_id`, `ems_event_id`, `crm_event_id`, `registration_id`, `participant_id`, and `expires_at` using `-v`. Include the timezone in the expiry timestamp.
3. Enable the existing native connector configuration, including its signing secret and partner datasets. Set `TAGTOG_PROJECT_CONNECTOR_SCOPED=true` on the dedicated CRM API. Keep the signing secret in protected runtime configuration shared with the Portal.
4. Open the selected CRM event through TAGTOG and review its existing link. Use the Portal manual preview and apply flow with the same actor and exact targets.

The CRM runtime keeps its existing permissions on the underlying tables. Three filtered, updatable views grant access only to the selected mapping rows and specified metadata columns. The database scope expires and becomes unavailable if the selected identity loses its manager role or event assignment. The native guard checks the actor, method, route, targets, registration and resolved CRM records. Background work, reclassification, new contacts, and additional registrations are outside this temporary window.

When closing the window, restore the prior connector settings and restart only the dedicated API. Use `close-window.sql` to remove its projections and configuration. The script uses `RESTRICT` so an unexpected dependency requires investigation. Existing links, participants, audit history, and original table privileges are retained.

## Verify the database boundary locally

Run `python profiles/scoped-sync/test_local.py` with Docker and the `postgres:17-bookworm` image. The test starts an isolated database with two synthetic projects. It checks that the selected project can update its metadata and that the second project's version stays intact. It also checks all three views after expiry, after removing the event assignment or manager role, and after suspending the identity. The test removes the container when it finishes.
