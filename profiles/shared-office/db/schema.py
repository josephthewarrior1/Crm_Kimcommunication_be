"""Project the supported native schema into an empty shared CRM database."""
import re

MARKER = "tagtog.instance_owner"
HISTORY = {"public.databasechangelog", "public.databasechangeloglock"}
TABLES = ["public." + name for name in """
app_users user_roles groups companies company_branches events user_allowed_events
databases database_emails database_destination_splits event_participants event_participant_activities
personal_email_domains flagged_identities removal_requests database_merge_audits database_upload_targets
audit_logs tagtog_identity_links tagtog_crm_account_changes tagtog_crm_project_links tagtog_crm_person_links
tagtog_crm_registration_links session_tokens
""".split()] + [MARKER]

ROLE_FN = """
CREATE FUNCTION tagtog.office_id() RETURNS bigint
LANGUAGE sql STABLE PARALLEL SAFE SET search_path=pg_catalog AS $scope$
 SELECT NULL::bigint
$scope$;
"""


def office_schema(source):
    """Transform native dump DDL and fail closed if it gains unfamiliar tables or unique indexes."""
    native = set(re.findall(r"^CREATE TABLE ([\w.]+) \(", source, re.M))
    if native != set(TABLES) | HISTORY:
        raise ValueError(f"Unreviewed native schema difference: {native ^ (set(TABLES) | HISTORY)}")
    source = source.replace("CREATE SCHEMA public;", "CREATE SCHEMA IF NOT EXISTS public;")
    source = source.replace("CREATE SCHEMA tagtog;", "CREATE SCHEMA tagtog;\n" + ROLE_FN)
    for table in TABLES:
        source = source.replace(f"CREATE TABLE {table} (", f"CREATE TABLE {table} (\n"
                                "    office_id bigint NOT NULL DEFAULT tagtog.office_id() CHECK (office_id > 0),")

    def constraint(match):
        table, name, definition = match.groups()
        if table not in TABLES:
            return match[0]
        if definition.startswith(("PRIMARY KEY (", "UNIQUE (")):
            definition = definition.replace("(", "(office_id, ", 1)
        elif definition.startswith("FOREIGN KEY ("):
            fk = re.fullmatch(r"FOREIGN KEY \(([^)]+)\) REFERENCES ([\w.]+)\(([^)]+)\)(.*)", definition)
            if not fk or fk[2] not in TABLES:
                raise ValueError(f"Unreviewed foreign key: {name}")
            cols, target, target_cols, action = fk.groups()
            if action == " ON DELETE SET NULL":
                action += " (" + cols + ")"
            definition = f"FOREIGN KEY (office_id, {cols}) REFERENCES {target}(office_id, {target_cols}){action}"
        return f"ALTER TABLE ONLY {table}\n    ADD CONSTRAINT {name} {definition};"

    source = re.sub(r"ALTER TABLE ONLY ([\w.]+)\n    ADD CONSTRAINT (\w+) ([^;\n]+);", constraint, source)
    rewritten, n = re.subn(r"^(CREATE UNIQUE INDEX \w+ ON public\.\w+ USING btree )\(",
                           r"\1(office_id, ", source, flags=re.M)
    if n != source.count("CREATE UNIQUE INDEX"):
        raise ValueError("Unreviewed standalone unique index")
    source = rewritten
    original = "FROM databases WHERE id=NEW.database_id;"
    if source.count(original) != 1:
        raise ValueError("Email destination trigger changed")
    source = source.replace(original, "FROM public.databases WHERE office_id=NEW.office_id AND id=NEW.database_id;")
    return source
