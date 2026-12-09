"""Run projection, expiry and revocation checks in an isolated, disposable Docker database."""
from datetime import datetime, timedelta, timezone
from pathlib import Path
import subprocess
import time
from uuid import uuid4

here = Path(__file__).resolve().parent
name = "crm-scope-test-" + uuid4().hex[:12]
variables = {
    "runtime_role": "qa_runtime", "company_id": "101", "project_id": "102", "crm_event_id": "103",
    "ems_event_id": "104", "participant_id": "105", "registration_id": "107",
    "actor_subject": "test-subject", "issuer": "https://accounts.example.test",
    "expires_at": (datetime.now(timezone.utc) + timedelta(hours=1)).isoformat(),
    **{key + "_dataset_id": "00000000-0000-4000-8000-00000000000" + str(index)
       for index, key in enumerate(("pms", "ems", "crm"), start=1)},
}
flags = [arg for key, value in variables.items() for arg in ("-v", key + "=" + value)]

def sql(statement):
    result = subprocess.run(["docker", "exec", "-i", name, "psql", "-XqtA", "-v", "ON_ERROR_STOP=1",
                             "-U", "postgres", "-d", "postgres", *flags], input=statement,
                            capture_output=True, text=True, timeout=20)
    if result.returncode:
        raise RuntimeError(result.stderr.strip())
    return result.stdout.strip()

views = [f"tagtog_scoped_sync.tagtog_crm_{kind}_links" for kind in ("project", "person", "registration")]
counts = "SELECT " + ",".join("(SELECT count(*) FROM " + view + ")" for view in views)

def check_projection(given, expected):
    actual = sql(f"BEGIN; {given} SET LOCAL ROLE qa_runtime; {counts}; ROLLBACK;")
    if actual != expected:
        raise AssertionError(f"Projected counts {actual}, expected {expected}")

def main():
    subprocess.run(["docker", "run", "--name", name, "--detach", "--network=none", "--rm",
                    "-e", "POSTGRES_HOST_AUTH_METHOD=trust", "postgres:17-bookworm"],
                   capture_output=True, text=True, check=True)
    try:
        for attempt in range(60):
            state = subprocess.run(["docker", "exec", name, "pg_isready", "-U", "postgres"],
                                   capture_output=True, text=True)
            if not state.returncode:
                break
            time.sleep(.5)
        sql((here / "test-seed.sql").read_text())
        sql((here / "open-window.sql").read_text())
        check_projection("", "1|1|1")
        assert sql("SET ROLE qa_runtime; UPDATE tagtog_scoped_sync.tagtog_crm_project_links SET version=2 RETURNING pms_project_id") == "102"
        assert sql("SELECT string_agg(version::text,',' ORDER BY pms_project_id) FROM tagtog_crm_project_links") == "2,1"
        check_projection("UPDATE tagtog_scoped_sync.fixture SET expires_at=now()-interval '1 second';", "0|0|0")
        check_projection("DELETE FROM user_allowed_events;", "0|0|0")
        check_projection("DELETE FROM user_roles;", "0|0|0")
        check_projection("UPDATE tagtog_identity_links SET management_suspended=true;", "0|0|0")
        sql((here / "close-window.sql").read_text())
        assert sql("SELECT to_regnamespace('tagtog_scoped_sync') IS NULL") == "t"
        print("Passed: one row per mapping, intended update, unrelated row preserved, expiry, event and role revocation, suspension, cleanup")
    finally:
        subprocess.run(["docker", "rm", "-f", name], check=True, capture_output=True)

if __name__ == "__main__":
    main()
