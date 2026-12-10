ALTER TABLE public.events
    ADD COLUMN pms_import_dataset_id uuid,
    ADD COLUMN pms_import_hash varchar(64),
    ADD CONSTRAINT chk_pms_import_provenance CHECK (
        (pms_import_dataset_id IS NULL AND pms_import_hash IS NULL)
        OR (pms_import_dataset_id IS NOT NULL AND pms_event_id IS NOT NULL
            AND pms_import_hash IS NOT NULL AND pms_import_hash ~ '^[0-9a-f]{64}$')
    );
