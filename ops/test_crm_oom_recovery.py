import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

import crm_oom_recovery as guard


class RecoveryTest(unittest.TestCase):
    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.api = dict(name="/" + guard.API, id="api-id", status="exited", pid=0, oom=True,
                        exit=137, ended="original", net=guard.NETWORK, opt="paired-v1", commit="abc1234")
        self.relay = dict(self.api, name="/" + guard.RELAY, id="relay-id", net="container:api-id",
                          status="running", pid=11, oom=False, exit=0)
        self.commands = []
        self.ps = guard.API + "-pre-20261214 exited\n" + guard.RELAY + "-before-sync-history-20261212 exited"
        self.history = Path(tmp.name) / "attempts.json"
        self.patch(guard, "HISTORY", self.history)
        self.patch(guard.time, "time", return_value=10000)
        self.system = self.patch(guard.subprocess, "run")
        self.system.return_value.returncode = 0
        self.headroom = self.patch(guard, "headroom", return_value=True)
        self.patch(guard, "docker", side_effect=self.docker)
        self.patch(guard, "namespace", side_effect=lambda pid: "old" if pid == 11 else "new")
        self.ready = self.patch(guard, "ready", return_value=True)

    def patch(self, obj, name, *args, **kwargs):
        p = patch.object(obj, name, *args, **kwargs)
        self.addCleanup(p.stop)
        return p.start()

    def docker(self, *args):
        if args[0] == "inspect":
            self.assertEqual(args[-2:], (guard.API, guard.RELAY))
            return "\n".join(json.dumps([item[key] for key in guard.FIELDS]) for item in (self.api, self.relay))
        if args[0] == "ps":
            return self.ps
        self.commands.append(args)
        if args[0] == "start":
            self.api.update(status="running", pid=21, oom=False, exit=0)
        elif args[0] == "restart":
            self.relay["pid"] = 22
        else:
            self.fail("unexpected Docker operation")

    def test_dry_run(self):
        self.assertIn("eligible", guard.check())
        self.system.assert_called_once_with(["systemctl", "is-active", "--quiet", guard.UNIT], timeout=5)
        self.assertFalse(self.history.exists())
        self.assertEqual([], self.commands)

    def test_skip_unintended_targets(self):
        for target, key, value in [
            (self.api, "oom", False), (self.api, "exit", 0), (self.api, "status", "running"),
            (self.api, "status", "restarting"), (self.api, "opt", ""), (self.api, "name", "/old"),
            (self.api, "net", "bridge"), (self.relay, "net", "container:other"),
            (self.relay, "status", "exited"), (self.relay, "opt", ""), (self.relay, "commit", "other"),
            (self.relay, "name", "/foreign"),
        ]:
            with self.subTest(key=key, value=value), patch.dict(target, {key: value}):
                self.assertEqual("skipped", guard.check(True))
        self.system.return_value.returncode = 3
        self.assertEqual("skipped", guard.check(True))
        self.assertFalse(self.history.exists())
        self.assertEqual([], self.commands)

    def test_deploy_and_low_memory_block_start(self):
        self.ps = guard.RELAY + "-next-20261215 created"
        self.assertIn("deployment", guard.check(True))
        self.ps = guard.API + "-before-project-import running"
        self.assertIn("deployment", guard.check(True))
        self.ps = ""
        self.headroom.return_value = False
        self.assertIn("memory", guard.check(True))
        self.assertEqual([], self.commands)

    def test_recheck_races(self):
        self.headroom.side_effect = lambda: self.api.update(id="replaced") or True
        self.assertEqual("state changed", guard.check(True))
        self.assertEqual([], self.commands)

    def test_cooldown_and_hourly_budget(self):
        for history in ([9900], [6500, 9400]):
            self.history.write_text(json.dumps(history))
            self.assertEqual("rate limited", guard.check(True))
        self.assertFalse(self.commands)
        self.history.write_text("[200, 7000]")
        self.assertIn("verified", guard.check(True))
        self.assertEqual([7000, 10000], json.loads(self.history.read_text()))

    def test_start_then_rejoin_only_stale_relay(self):
        self.assertIn("verified", guard.check(True))
        self.assertEqual([("start", "api-id"), ("restart", "-t", "8", "relay-id")], self.commands)
        self.ready.assert_called_once_with(21)
        self.assertEqual("skipped", guard.check(True))
        self.assertEqual(2, len(self.commands))

    def test_connected_relay_is_untouched(self):
        self.relay["pid"] = 12
        self.assertIn("verified", guard.check(True))
        self.assertEqual([("start", "api-id")], self.commands)

    def test_failed_probe_consumes_attempt_and_does_not_loop(self):
        self.ready.return_value = False
        self.patch(guard.time, "monotonic", side_effect=[0, 1, 101])
        self.patch(guard.time, "sleep")
        with self.assertRaisesRegex(RuntimeError, "verification"):
            guard.check(True)
        self.assertEqual([10000], json.loads(self.history.read_text()))
        self.assertEqual(2, len(self.commands))


if __name__ == "__main__":
    unittest.main()
