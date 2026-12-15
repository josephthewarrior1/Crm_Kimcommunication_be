"""Recover only the dedicated, explicitly opted-in CRM API and its IAM relay."""
import argparse
import http.client
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time

UNIT = "tagtog-move-live-crm-20261210.service"
API = "tagtog-move-live-crm-api-20261210"
RELAY = "tagtog-move-live-crm-iam-relay-20261210"
NETWORK = "tagtog-move-live-private-20261210"
ADDRESS = "172.27.0.247"
LOCK = Path("/run/lock/tagtog-crm-deploy.lock")
HISTORY = Path("/var/lib/tagtog-crm-oom-recovery/attempts.json")
FIELDS = {
    "name": ".Name", "id": ".Id", "status": ".State.Status", "pid": ".State.Pid",
    "oom": ".State.OOMKilled", "exit": ".State.ExitCode", "ended": ".State.FinishedAt",
    "net": ".HostConfig.NetworkMode",
    "opt": 'index .Config.Labels "io.tagtog.crm.oom-recovery"',
    "commit": 'index .Config.Labels "io.tagtog.priority.commit"',
}
FORMAT = "[" + ",".join("{{json (" + v + ")}}" for v in FIELDS.values()) + "]"


def docker(*args):
    return subprocess.check_output(["docker", *args], stderr=subprocess.DEVNULL, text=True, timeout=25).strip()


def pair():
    if subprocess.run(["systemctl", "is-active", "--quiet", UNIT], timeout=5).returncode:
        return None
    rows = docker("inspect", "--type", "container", "--format", FORMAT, API, RELAY).splitlines()
    api, relay = [dict(zip(FIELDS, json.loads(row), strict=True)) for row in rows]
    if not (api["name"] == "/" + API and relay["name"] == "/" + RELAY
            and api["opt"] == relay["opt"] == "paired-v1"
            and api["commit"] == relay["commit"] and api["commit"]
            and api["net"] == NETWORK and relay["net"] == "container:" + api["id"]
            and relay["status"] == "running" and relay["pid"] > 0):
        return None
    return api, relay


def deploying():
    for line in docker("ps", "-a", "--format", "{{.Names}} {{.State}}").splitlines():
        name, status = line.split()
        if name.startswith((API + "-", RELAY + "-")):
            if status != "exited" or not re.search(r"-(?:(?:pre|failed)-[0-9]+|before-[a-z0-9-]+)$", name):
                return True
    return False


def eligible(current):
    if not current:
        return False
    api, _ = current
    return (api["status"] == "exited" and api["pid"] == 0
            and api["oom"] is True and api["exit"] == 137)


def headroom():
    available = re.search(r"^MemAvailable:\s+(\d+) kB", Path("/proc/meminfo").read_text(), re.M)
    return available and int(available[1]) >= 1536 * 1024


def attempts(now):
    history = json.loads(HISTORY.read_text()) if HISTORY.exists() else []
    return [t for t in history if now - t < 3600]


def namespace(pid):
    return os.readlink(f"/proc/{pid}/ns/net")


def ready(pid):
    ports = set()
    for table in ("tcp", "tcp6"):
        path = Path(f"/proc/{pid}/net/{table}")
        if path.exists():
            for line in path.read_text().splitlines()[1:]:
                fields = line.split()
                if fields[3] == "0A":
                    ports.add(int(fields[1].split(":")[1], 16))
    if not {8080, 8181, 18061} <= ports:
        return False
    for path in ("/api/auth/me", "/api/events"):
        conn = http.client.HTTPConnection(ADDRESS, 8080, timeout=2)
        try:
            conn.request("GET", path)
            if conn.getresponse().status != 401:
                return False
        except (OSError, http.client.HTTPException):
            return False
        finally:
            conn.close()
    return True


def running(original):
    current = pair()
    if not current or any(old["id"] != new["id"] for old, new in zip(original, current)):
        raise RuntimeError("pair changed")
    api, relay = current
    if api["status"] != "running" or api["pid"] <= 0:
        raise RuntimeError("API stopped")
    return api, relay


def check(apply=False):
    original = pair()
    if not eligible(original):
        return "skipped"
    now = int(time.time())
    recent = attempts(now)
    if len(recent) >= 2 or any(now - t < 300 for t in recent):
        return "rate limited"
    if deploying() or not headroom():
        return "deployment or insufficient free memory"
    if not apply:
        return "eligible for paired recovery"
    if pair() != original:
        return "state changed"
    temp = HISTORY.with_suffix(".tmp")
    temp.write_text(json.dumps(recent + [now]))
    temp.replace(HISTORY)
    print("CRM API OOM confirmed, attempting paired recovery", flush=True)
    docker("start", original[0]["id"])
    api, relay = running(original)
    if namespace(api["pid"]) != namespace(relay["pid"]):
        if deploying() or running(original) != (api, relay):
            raise RuntimeError("pair changed")
        docker("restart", "-t", "8", relay["id"])
    deadline = time.monotonic() + 100
    while time.monotonic() < deadline:
        api, relay = running(original)
        if namespace(api["pid"]) == namespace(relay["pid"]) and ready(api["pid"]):
            return "recovered, API and IAM relay verified"
        time.sleep(2)
    raise RuntimeError("post-recovery verification failed")


def main():
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("--recover", action="store_true")
    if not parser.parse_args().recover:
        return check()
    import fcntl
    with os.fdopen(os.open(LOCK, os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW, 0o600), "r+") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            return "deployment lock held"
        return check(apply=True)


if __name__ == "__main__":
    try:
        print("CRM OOM recovery:", main())
    except Exception as error:
        print("CRM recovery check failed:", type(error).__name__, file=sys.stderr)
        sys.exit(1)
