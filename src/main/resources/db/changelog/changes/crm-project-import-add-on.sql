ALTER TABLE public.events ADD COLUMN pms_import_add_on varchar(100),
    ADD CONSTRAINT chk_pms_import_add_on CHECK (
        pms_import_add_on IS NULL OR
        (pms_import_dataset_id IS NOT NULL AND btrim(pms_import_add_on) NOT IN ('', '-'))
    );
