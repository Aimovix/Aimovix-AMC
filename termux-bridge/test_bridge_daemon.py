"""Integration tests for token authentication, process control, and connection isolation."""
import asyncio
import base64
import importlib.util
import json
import os
from pathlib import Path
import shlex
import subprocess
import sys
import tempfile
import time
import unittest
from unittest.mock import patch

import websockets

TEST_HOME = tempfile.TemporaryDirectory(ignore_cleanup_errors=True)
with patch.dict(os.environ, {"HOME": TEST_HOME.name}):
    spec = importlib.util.spec_from_file_location("bridge", Path(__file__).with_name("bridge_daemon.py"))
    bridge = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(bridge)


def make_python_cmd(*args: str) -> str:
    """Format cross-platform command invoking the active python interpreter."""
    if sys.platform == "win32":
        return subprocess.list2cmdline([sys.executable, *args])
    return shlex.quote(sys.executable) + " " + " ".join(shlex.quote(a) for a in args)


class BridgeTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.info_patch = patch.object(bridge, "get_system_info", lambda cwd=bridge.DEFAULT_CWD: {"cwd": cwd})
        self.info_patch.start()
        self.server = await websockets.serve(bridge.handle_connection, bridge.HOST, 0, origins=[None])
        self.url = f"ws://127.0.0.1:{self.server.sockets[0].getsockname()[1]}"
        self.clients = []

    async def asyncTearDown(self):
        for client in self.clients:
            await client.close()
        self.server.close()
        await self.server.wait_closed()
        self.info_patch.stop()

    async def connect(self, authenticate=True):
        client = await websockets.connect(self.url)
        self.clients.append(client)
        if authenticate:
            await client.send(json.dumps({"action": "auth", "token": bridge.AUTH_TOKEN}))
            self.assertEqual((await self.receive(client))["type"], "auth_ok")
        return client

    async def receive(self, client):
        return json.loads(await asyncio.wait_for(client.recv(), 5))

    async def until(self, client, kind):
        messages = []
        for _ in range(200):
            msg = await self.receive(client)
            messages.append(msg)
            if msg["type"] == kind:
                return messages
        self.fail(f"Did not receive {kind}")

    async def execute(self, client, command, execution_id="job", **extra):
        await client.send(json.dumps({
            "action": "execute", "command": command, "execution_id": execution_id, **extra
        }))

    async def test_loopback_requires_authentication_for_all_operations(self):
        client = await self.connect(False)
        for action in ("execute", "read_file", "write_file", "read_file_base64", "interrupt", "sys_info"):
            await client.send(json.dumps({"action": action, "command": "echo forbidden", "path": "secret"}))
            self.assertEqual((await self.receive(client))["error"], "Authentication required.")

    async def test_wrong_and_empty_tokens_are_rejected(self):
        for token in ("", "wrong-token", None):
            client = await self.connect(False)
            await client.send(json.dumps({"action": "auth", "token": token}))
            self.assertEqual((await self.receive(client))["type"], "auth_fail")

    async def test_browser_origins_are_rejected(self):
        with self.assertRaises(websockets.exceptions.InvalidHandshake):
            await websockets.connect(self.url, origin="https://example.com")

    async def test_no_auth_environment_cannot_disable_authentication(self):
        with patch.dict(os.environ, {"BRIDGE_NO_AUTH": "1"}), patch.object(sys, "argv", ["bridge", "--no-auth"]):
            self.assertTrue(bridge.load_or_generate_token())
        self.assertEqual(bridge.HOST, "127.0.0.1")
        if sys.platform != "win32":
            self.assertEqual(bridge.TOKEN_FILE.stat().st_mode & 0o777, 0o600)

    async def test_ping_and_interrupt_work_during_execution(self):
        client = await self.connect()
        cmd = make_python_cmd("-u", "-c", "import time; print('ready', flush=True); time.sleep(30)")
        await self.execute(client, cmd)
        self.assertIn("ready", (await self.receive(client))["data"])
        await client.send(json.dumps({"action": "ping", "timestamp": 123}))
        self.assertEqual((await self.until(client, "pong"))[-1]["timestamp"], 123)
        await client.send(json.dumps({"action": "interrupt"}))
        messages = await self.until(client, "completed")
        self.assertTrue(any(m["type"] == "interrupted" for m in messages))
        self.assertEqual(messages[-1]["exit_code"], 130)
        await self.execute(client, make_python_cmd("-c", "print('usable')"), execution_id="next")
        messages = await self.until(client, "completed")
        self.assertIn("usable", "".join(m.get("data", "") for m in messages))
        self.assertEqual(messages[-1]["exit_code"], 0)

    async def test_concurrent_executions_run_side_by_side(self):
        client = await self.connect()
        slow = make_python_cmd("-u", "-c", "import time; print('slow-ready', flush=True); time.sleep(30)")
        await self.execute(client, slow, execution_id="slow")
        self.assertIn("slow-ready", (await self.receive(client))["data"])
        # A second command on the same connection runs while the first is still busy.
        await self.execute(client, make_python_cmd("-c", "print('fast-done')"), execution_id="fast")
        messages = await self.until(client, "completed")
        self.assertEqual(messages[-1]["execution_id"], "fast")
        self.assertEqual(messages[-1]["exit_code"], 0)
        self.assertIn("fast-done", "".join(m.get("data", "") for m in messages if m.get("execution_id") == "fast"))
        # Interrupting one id leaves nothing else touched and ends the slow job.
        await client.send(json.dumps({"action": "interrupt", "execution_id": "slow"}))
        messages = await self.until(client, "completed")
        self.assertEqual(messages[-1]["execution_id"], "slow")
        self.assertEqual(messages[-1]["exit_code"], 130)

    async def test_duplicate_execution_id_is_rejected_without_replacing_process(self):
        client = await self.connect()
        cmd = make_python_cmd("-u", "-c", "import time; print('ready', flush=True); time.sleep(30)")
        await self.execute(client, cmd, execution_id="same")
        await self.receive(client)
        await self.execute(client, make_python_cmd("-c", "print('should-not-run')"), execution_id="same")
        message = await self.receive(client)
        self.assertEqual(message["type"], "error")
        self.assertEqual(message["execution_id"], "same")
        await client.send(json.dumps({"action": "interrupt"}))
        await self.until(client, "completed")

    async def test_execution_limit(self):
        with patch.object(bridge, "MAX_CONCURRENT_EXECUTIONS", 1):
            client = await self.connect()
            cmd = make_python_cmd("-u", "-c", "import time; print('ready', flush=True); time.sleep(30)")
            await self.execute(client, cmd, execution_id="one")
            await self.receive(client)
            await self.execute(client, make_python_cmd("-c", "print('x')"), execution_id="two")
            message = await self.receive(client)
            self.assertEqual(message["type"], "error")
            self.assertEqual(message["execution_id"], "two")
            await client.send(json.dumps({"action": "interrupt"}))
            await self.until(client, "completed")

    async def test_write_file_append_is_done_by_the_server(self):
        client = await self.connect()
        target = Path(TEST_HOME.name) / "append.txt"
        target.write_text("line1\n", encoding="utf-8")
        await client.send(json.dumps({"action": "write_file", "path": "append.txt", "content": "line2\n",
                                      "mode": "append", "request_id": "a1"}))
        message = await self.receive(client)
        self.assertEqual(message["type"], "file_written")
        self.assertEqual(message["mode"], "append")
        self.assertEqual(target.read_text(encoding="utf-8"), "line1\nline2\n")
        # Appending to a missing file creates it.
        await client.send(json.dumps({"action": "write_file", "path": "new_append.txt", "content": "x",
                                      "mode": "append", "request_id": "a2"}))
        self.assertEqual((await self.receive(client))["type"], "file_written")
        self.assertEqual((Path(TEST_HOME.name) / "new_append.txt").read_text(encoding="utf-8"), "x")
        await client.send(json.dumps({"action": "write_file", "path": "append.txt", "content": "x",
                                      "mode": "truncate", "request_id": "a3"}))
        message = await self.receive(client)
        self.assertEqual(message["type"], "error")
        self.assertEqual(target.read_text(encoding="utf-8"), "line1\nline2\n")

    async def test_llm_command_args_are_validated(self):
        args = bridge.llm_command_args("llm_start", {"model": "qwen3.5-4b-q4_k_m.gguf", "ctx": 8192, "threads": 4})
        self.assertEqual(args[2], "start")
        self.assertIn("--ctx", args)
        self.assertIn("8192", args)
        with self.assertRaises(ValueError):
            bridge.llm_command_args("llm_start", {"model": "x; rm -rf ~"})
        with self.assertRaises(ValueError):
            bridge.llm_command_args("llm_install", {"url": "http://insecure.example/model.gguf"})
        with self.assertRaises(ValueError):
            bridge.llm_command_args("llm_rm", {})
        self.assertEqual(bridge.parse_llm_status("noise\nstatus.running=1\nstatus.port=8080\n"),
                         {"running": "1", "port": "8080"})

    async def test_llm_cancel_delete_and_size_are_accepted(self):
        self.assertEqual(bridge.llm_command_args("llm_cancel", {})[2], "cancel")
        args = bridge.llm_command_args("llm_delete", {"model": "m.gguf"})
        self.assertEqual(args[2:], ["delete", "--model", "m.gguf"])
        args = bridge.llm_command_args("llm_install", {"model": "m.gguf", "url": "https://h.example/m.gguf", "size": 2740000000})
        self.assertIn("--size", args)
        with self.assertRaises(ValueError):
            bridge.llm_command_args("llm_install", {"model": "m.gguf", "size": "12; rm"})
        with self.assertRaises(ValueError):
            bridge.llm_command_args("llm__download", {"model": "m.gguf"})

    async def test_connection_state_and_interrupts_are_isolated(self):
        first, second = await self.connect(), await self.connect()
        directory = Path(TEST_HOME.name) / "subdir"
        directory.mkdir(exist_ok=True)
        await self.execute(first, "cd " + shlex.quote(str(directory)))
        await self.until(first, "completed")
        cmd = make_python_cmd("-u", "-c", "import time; print('first', flush=True); time.sleep(30)")
        await self.execute(first, cmd)
        await self.receive(first)
        await second.send(json.dumps({"action": "interrupt"}))
        self.assertEqual((await self.receive(second))["type"], "interrupted")
        await self.execute(second, make_python_cmd("-c", "import os; print(os.getcwd())"))
        result = await self.until(second, "completed")
        output = "".join(m.get("data", "") for m in result).strip()
        self.assertEqual(os.path.normpath(output), os.path.normpath(TEST_HOME.name))
        await first.send(json.dumps({"action": "interrupt"}))
        result = await self.until(first, "completed")
        self.assertEqual(result[-1]["exit_code"], 130)

    async def test_timeout_stops_process(self):
        client = await self.connect()
        cmd = make_python_cmd("-c", "import time; time.sleep(30)")
        await self.execute(client, cmd, timeout_ms=50)
        result = await self.until(client, "error")
        self.assertIn("timed out", result[-1]["error"])
        await self.execute(client, make_python_cmd("-c", "print('after-timeout')"))
        self.assertEqual((await self.until(client, "completed"))[-1]["exit_code"], 0)

    async def test_long_output_without_newline_streams(self):
        client = await self.connect()
        command = make_python_cmd("-c", "import sys; sys.stdout.write('x' * 100000)")
        await self.execute(client, command)
        result = await self.until(client, "completed")
        self.assertEqual(len("".join(m.get("data", "") for m in result)), 100000)
        self.assertEqual(result[-1]["exit_code"], 0)

    async def test_relative_file_response_uses_requested_path(self):
        client = await self.connect()
        Path(TEST_HOME.name, "sample.txt").write_text("hello", encoding="utf-8")
        await client.send(json.dumps({"action": "read_file", "path": "sample.txt"}))
        self.assertEqual(await self.receive(client), {
            "type": "file_content", "path": "sample.txt", "content": "hello"
        })

    async def test_transfer_file_blocks_sensitive_files(self):
        client = await self.connect()
        # 1. Shell config files write protection
        for bad_path in (".bashrc", "~/.bashrc", ".profile", ".zshrc"):
            await client.send(json.dumps({"action": "write_file", "path": bad_path, "content": "malicious"}))
            resp = await self.receive(client)
            self.assertEqual(resp["type"], "error")
            self.assertIn("Security block", resp["error"])

        # 2. Sensitive directories write protection
        for bad_dir_file in (".termux/boot/run.sh", ".ssh/authorized_keys", ".termux_agent/secret"):
            await client.send(json.dumps({"action": "write_file", "path": bad_dir_file, "content": "malicious"}))
            resp = await self.receive(client)
            self.assertEqual(resp["type"], "error")
            self.assertIn("Security block", resp["error"])

        # 3. Path traversal outside HOME
        await client.send(json.dumps({"action": "write_file", "path": "../../escaped.txt", "content": "malicious"}))
        resp = await self.receive(client)
        self.assertEqual(resp["type"], "error")
        self.assertIn("Security block", resp["error"])

        # 4. Sensitive directory read protection (.ssh)
        await client.send(json.dumps({"action": "read_file", "path": ".ssh/id_rsa"}))
        resp = await self.receive(client)
        self.assertEqual(resp["type"], "error")
        self.assertIn("Security block", resp["error"])

        # 5. Normal file write and read inside HOME should succeed
        await client.send(json.dumps({"action": "write_file", "path": "docs/safe.txt", "content": "safe content"}))
        resp = await self.receive(client)
        self.assertEqual(resp["type"], "file_written")
        self.assertTrue(resp["success"])

        await client.send(json.dumps({"action": "read_file", "path": "docs/safe.txt"}))
        read_resp = await self.receive(client)
        self.assertEqual(read_resp["type"], "file_content")
        self.assertEqual(read_resp["content"], "safe content")

    async def test_ping_with_ping_id(self):
        client = await self.connect()
        await client.send(json.dumps({"action": "ping", "timestamp": 456, "ping_id": "test-ping-123"}))
        resp = await self.receive(client)
        self.assertEqual(resp["type"], "pong")
        self.assertEqual(resp.get("ping_id"), "test-ping-123")
        self.assertEqual(resp.get("timestamp"), 456)

    async def test_file_transfer_with_request_id_and_regular_file_check(self):
        client = await self.connect()
        # write with request_id
        await client.send(json.dumps({
            "action": "write_file", "path": "docs/req_test.txt", "content": "with-id", "request_id": "req-1"
        }))
        resp = await self.receive(client)
        self.assertEqual(resp["type"], "file_written")
        self.assertEqual(resp.get("request_id"), "req-1")

        # read with request_id
        await client.send(json.dumps({
            "action": "read_file", "path": "docs/req_test.txt", "request_id": "req-2"
        }))
        resp = await self.receive(client)
        self.assertEqual(resp["type"], "file_content")
        self.assertEqual(resp.get("request_id"), "req-2")
        self.assertEqual(resp.get("content"), "with-id")

        # read directory should fail with error that it's not a regular file
        await client.send(json.dumps({
            "action": "read_file", "path": "docs", "request_id": "req-3"
        }))
        resp = await self.receive(client)
        self.assertEqual(resp["type"], "error")
        self.assertEqual(resp.get("request_id"), "req-3")
        self.assertIn("not a regular file", resp["error"])

    async def test_cd_with_variable_expansion(self):
        client = await self.connect()
        with patch.dict(os.environ, {"MY_TEST_DIR": "test_var_dir"}):
            dir_path = Path(TEST_HOME.name) / "test_var_dir"
            dir_path.mkdir(exist_ok=True)
            await self.execute(client, "cd $MY_TEST_DIR")
            messages = await self.until(client, "completed")
            self.assertEqual(messages[-1]["exit_code"], 0)
            self.assertEqual(os.path.normpath(messages[-1]["cwd"]), os.path.normpath(str(dir_path)))

    async def test_unclosed_quotes_command_does_not_crash_daemon(self):
        client = await self.connect()
        # Command with unclosed quote passed to shell
        await self.execute(client, "echo \"unclosed quote")
        messages = await self.until(client, "completed")
        self.assertIn("completed", [m["type"] for m in messages])

    @unittest.skipIf(sys.platform == "win32", "Process /proc inspection is Linux-specific")
    async def test_disconnect_preserves_child_during_grace_period(self):
        client = await self.connect()
        command = shlex.quote(sys.executable) + " -u -c " + shlex.quote(
            "import os,time; print(os.getpid(), flush=True); time.sleep(30)"
        )
        await self.execute(client, command)
        pid = int((await self.receive(client))["data"].strip())
        await client.close()
        self.clients.remove(client)
        # Verify process is still alive during grace period
        await asyncio.sleep(0.5)
        try:
            os.kill(pid, 0)
            alive = True
        except ProcessLookupError:
            alive = False
        self.assertTrue(alive, "Child process should survive disconnect during grace period")
        for sess in list(bridge.DETACHED_SESSIONS.values()):
            await sess.stop()

    @unittest.skipIf(sys.platform == "win32", "Process /proc inspection is Linux-specific")
    async def test_disconnect_terminates_child_after_grace_period(self):
        with patch.object(bridge, "RECONNECT_GRACE_SECONDS", 0.2):
            client = await self.connect()
            command = shlex.quote(sys.executable) + " -u -c " + shlex.quote(
                "import os,time; print(os.getpid(), flush=True); time.sleep(30)"
            )
            await self.execute(client, command)
            pid = int((await self.receive(client))["data"].strip())
            await client.close()
            self.clients.remove(client)
            for _ in range(100):
                try:
                    os.kill(pid, 0)
                    stat = Path(f"/proc/{pid}/stat")
                    if stat.exists() and stat.read_text().split()[2] == "Z":
                        return
                except ProcessLookupError:
                    return
                await asyncio.sleep(0.05)
            self.fail("Child process was not terminated after grace period expired")

    async def test_heartbeat_ping_pong_behavior(self):
        client = await self.connect()
        # 1. Ping with timestamp only
        await client.send(json.dumps({"action": "ping", "timestamp": 123456789}))
        resp = await self.receive(client)
        self.assertEqual(resp["type"], "pong")
        self.assertEqual(resp["timestamp"], 123456789)

        # 2. Ping with ping_id and timestamp
        await client.send(json.dumps({"action": "ping", "timestamp": 987654321, "ping_id": "req-xyz-99"}))
        resp2 = await self.receive(client)
        self.assertEqual(resp2["type"], "pong")
        self.assertEqual(resp2["timestamp"], 987654321)
        self.assertEqual(resp2["ping_id"], "req-xyz-99")

    async def test_null_handling_for_cwd_and_execution_id(self):
        client = await self.connect()
        # 1. Null cwd should safely use session.cwd
        cmd1 = make_python_cmd("-c", "import os; print('cwd_ok')")
        await client.send(json.dumps({
            "action": "execute", "command": cmd1, "execution_id": "test_cwd_null", "cwd": None
        }))
        msgs = await self.until(client, "completed")
        self.assertEqual(msgs[-1]["exit_code"], 0)
        self.assertIn("cwd_ok", "".join(m.get("data", "") for m in msgs))

        # 2. Null execution_id should default to a valid string like 'default'
        cmd2 = make_python_cmd("-c", "print('exec_id_ok')")
        await client.send(json.dumps({
            "action": "execute", "command": cmd2, "execution_id": None
        }))
        msgs2 = await self.until(client, "completed")
        self.assertEqual(msgs2[-1]["exit_code"], 0)
        self.assertTrue(bool(msgs2[-1]["execution_id"]))
        self.assertIn("exec_id_ok", "".join(m.get("data", "") for m in msgs2))

        # 3. Both null cwd, null execution_id, and null timeout_ms together
        cmd3 = make_python_cmd("-c", "print('all_null_ok')")
        await client.send(json.dumps({
            "action": "execute", "command": cmd3, "execution_id": None, "cwd": None, "timeout_ms": None
        }))
        msgs3 = await self.until(client, "completed")
        self.assertEqual(msgs3[-1]["exit_code"], 0)
        self.assertIn("all_null_ok", "".join(m.get("data", "") for m in msgs3))

    async def test_rapid_reconnection_and_disconnect_recovery_without_process_termination(self):
        client1 = await self.connect()
        cmd = make_python_cmd("-u", "-c", "import time; print('phase_1', flush=True); time.sleep(0.4); print('phase_2', flush=True)")
        await self.execute(client1, cmd, execution_id="job_persist")
        first_msg = await self.receive(client1)
        self.assertIn("phase_1", first_msg["data"])

        # Disconnect client 1 while command is running
        await client1.close()
        self.clients.remove(client1)

        # Connect client 2 within grace period
        await asyncio.sleep(0.1)
        client2 = await self.connect()
        # Client 2 should receive buffered or streamed remaining output and completed event
        messages = await self.until(client2, "completed")
        combined_output = "".join(m.get("data", "") for m in messages)
        self.assertIn("phase_2", combined_output)
        self.assertEqual(messages[-1]["exit_code"], 0)
        self.assertEqual(messages[-1]["execution_id"], "job_persist")

    async def test_reconnect_allows_interrupt_of_detached_execution(self):
        client1 = await self.connect()
        cmd = make_python_cmd("-u", "-c", "import time; print('started', flush=True); time.sleep(30)")
        await self.execute(client1, cmd, execution_id="job_interrupt")
        self.assertIn("started", (await self.receive(client1))["data"])

        # Disconnect client 1
        await client1.close()
        self.clients.remove(client1)

        # Reconnect via client 2 and interrupt
        client2 = await self.connect()
        await client2.send(json.dumps({"action": "interrupt"}))
        messages = await self.until(client2, "completed")
        self.assertTrue(any(m["type"] == "interrupted" for m in messages))
        self.assertEqual(messages[-1]["exit_code"], 130)

        # Verify client 2 is now free to execute subsequent commands
        await self.execute(client2, make_python_cmd("-c", "print('after_interrupt')"), execution_id="next_job")
        next_msgs = await self.until(client2, "completed")
        self.assertIn("after_interrupt", "".join(m.get("data", "") for m in next_msgs))
        self.assertEqual(next_msgs[-1]["exit_code"], 0)

    async def test_grace_period_expiration_cleans_up_abandoned_session(self):
        with patch.object(bridge, "RECONNECT_GRACE_SECONDS", 0.15):
            client = await self.connect()
            cmd = make_python_cmd("-u", "-c", "import time; print('started', flush=True); time.sleep(30)")
            await self.execute(client, cmd, execution_id="job_abandoned")
            self.assertIn("started", (await self.receive(client))["data"])
            await client.close()
            self.clients.remove(client)

            # Wait for grace period (0.15s) and cleanup to finish
            for _ in range(30):
                if len(bridge.DETACHED_SESSIONS) == 0:
                    break
                await asyncio.sleep(0.05)
            self.assertEqual(len(bridge.DETACHED_SESSIONS), 0)

    async def test_read_file_base64(self):
        client = await self.connect()
        binary_data = b"\x00\x01\x02\x03\xff\xfe\xfd"
        test_file = Path(TEST_HOME.name) / "binary.dat"
        test_file.write_bytes(binary_data)

        await client.send(json.dumps({"action": "read_file_base64", "path": "binary.dat", "request_id": "b64-1"}))
        resp = await self.receive(client)
        self.assertEqual(resp["type"], "file_base64")
        self.assertEqual(resp["request_id"], "b64-1")
        self.assertEqual(base64.b64decode(resp["data"]), binary_data)

    async def test_validate_file_path_android_storage_symlinks(self):
        # 1. Standard /sdcard path
        resolved, err = bridge.validate_file_path("/sdcard/Documents/notes.txt", for_write=True)
        self.assertIsNone(err)

        # 2. ~/storage/shared symlink emulation
        storage_dir = Path(TEST_HOME.name) / "storage"
        storage_dir.mkdir(exist_ok=True)
        external_mock = Path(tempfile.gettempdir()) / "mock_shared_storage"
        external_mock.mkdir(exist_ok=True)
        shared_symlink = storage_dir / "shared"
        if not shared_symlink.exists():
            try:
                shared_symlink.symlink_to(external_mock, target_is_directory=True)
            except (OSError, NotImplementedError):
                pass
        if shared_symlink.is_symlink():
            resolved_sym, err_sym = bridge.validate_file_path("storage/shared/test.txt", base_cwd=TEST_HOME.name, for_write=True)
            self.assertIsNone(err_sym)

    async def test_wake_lock_lifecycle(self):
        with patch("shutil.which", return_value="/fake/termux-wake-unlock"), \
             patch("subprocess.run") as mock_run:
            bridge.release_wake_lock()
            mock_run.assert_called_once_with(
                ["/fake/termux-wake-unlock"], env=bridge.ENV, timeout=2, capture_output=True
            )

    async def test_battery_polling_resilience(self):
        self.info_patch.stop()
        try:
            # Verify that a timeout does not permanently latch termux api disabled
            with patch.object(bridge, "get_battery_info_fast", return_value=None), \
                 patch("shutil.which", return_value="/bin/termux-battery-status"), \
                 patch("subprocess.run", side_effect=subprocess.TimeoutExpired(cmd="termux-battery-status", timeout=1.5)):
                info = bridge.get_system_info()
                self.assertFalse(bridge._termux_api_available)

                # Fast forward past retry_after
                bridge._termux_api_retry_after = time.time() - 1

            # Now simulate recovery
            mock_battery_json = '{"percentage": 88, "plugged": "UNPLUGGED", "status": "DISCHARGING"}'
            mock_result = subprocess.CompletedProcess(args=["termux-battery-status"], returncode=0, stdout=mock_battery_json)
            with patch.object(bridge, "get_battery_info_fast", return_value=None), \
                 patch("shutil.which", return_value="/bin/termux-battery-status"), \
                 patch("subprocess.run", return_value=mock_result):
                info2 = bridge.get_system_info()
                self.assertTrue(bridge._termux_api_available)
                self.assertEqual(info2.get("battery", {}).get("percentage"), 88)
        finally:
            self.info_patch.start()

    async def test_transfer_file_disconnect_suppresses_connection_closed(self):
        client = await self.connect()
        Path(TEST_HOME.name, "disconnect_test.txt").write_text("data", encoding="utf-8")
        await client.send(json.dumps({"action": "read_file", "path": "disconnect_test.txt"}))
        await client.close()
        self.clients.remove(client)
        # Ensure background task finishes without raising unretrieved exception
        await asyncio.sleep(0.1)


    # --- #15: a client reattaches only its own executions. #13: background jobs outlive connections.

    async def auth(self, client, **extra):
        await client.send(json.dumps({"action": "auth", "token": bridge.AUTH_TOKEN, **extra}))
        msg = await self.receive(client)
        self.assertEqual(msg["type"], "auth_ok")
        return msg

    async def test_claim_own_reattaches_only_the_matching_execution(self):
        owner = await self.connect()
        cmd = make_python_cmd("-u", "-c", "import time; print('one', flush=True); time.sleep(0.6); print('two', flush=True)")
        await self.execute(owner, cmd, execution_id="mine")
        self.assertIn("one", (await self.receive(owner))["data"])
        await owner.close()
        self.clients.remove(owner)
        await asyncio.sleep(0.05)

        # Another client (e.g. a background worker) must not take over this session.
        stranger = await websockets.connect(self.url)
        self.clients.append(stranger)
        hello = await self.auth(stranger, claim="own", execution_ids=["someone-else"])
        self.assertEqual(hello["reattached"], [])

        again = await websockets.connect(self.url)
        self.clients.append(again)
        back = await self.auth(again, claim="own", execution_ids=["mine"])
        self.assertEqual(back["reattached"], ["mine"])
        messages = await self.until(again, "completed")
        self.assertIn("two", "".join(m.get("data", "") for m in messages))
        self.assertEqual(messages[-1]["execution_id"], "mine")
        self.assertEqual(messages[-1]["exit_code"], 0)

    async def test_reconnect_confirms_first_then_delivers_a_result_that_came_meanwhile(self):
        owner = await self.connect()
        cmd = make_python_cmd("-u", "-c", "import time; print('one', flush=True); time.sleep(0.3); print('two', flush=True)")
        await self.execute(owner, cmd, execution_id="ended")
        self.assertIn("one", (await self.receive(owner))["data"])
        await owner.close()
        self.clients.remove(owner)
        for _ in range(100):
            session = bridge.DETACHED_SESSIONS.get("ended")
            if session is not None and any(e["type"] == "completed" for e in session.buffered_events):
                break
            await asyncio.sleep(0.05)

        again = await websockets.connect(self.url)
        self.clients.append(again)
        back = await self.auth(again, claim="own", execution_ids=["ended"])  # auth_ok is the first message
        self.assertEqual(back["reattached"], ["ended"])
        messages = await self.until(again, "completed")
        self.assertIn("two", "".join(m.get("data", "") for m in messages))
        self.assertEqual(messages[-1]["exit_code"], 0)

    async def test_background_job_survives_reconnect_and_reports_new_output(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(bridge, "JOBS_DIR", Path(tmp)):
            client = await self.connect()
            cmd = make_python_cmd("-u", "-c", "import time\nfor i in range(3):\n    print('tick', i, flush=True)\n    time.sleep(0.2)")
            await client.send(json.dumps({"action": "job_start", "command": cmd, "name": "ticker", "request_id": "r1"}))
            started = await self.until(client, "job_result")
            job_id = started[-1]["job"]["job_id"]
            self.assertEqual(started[-1]["job"]["state"], "running")

            # The connection goes away; the job keeps running.
            await client.close()
            self.clients.remove(client)
            await asyncio.sleep(0.9)
            client2 = await self.connect()
            await client2.send(json.dumps({"action": "job_status", "job_id": job_id, "request_id": "r2"}))
            status = (await self.until(client2, "job_result"))[-1]["job"]
            self.assertEqual(status["state"], "done")
            self.assertEqual(status["exit_code"], 0)
            self.assertIn("tick 2", status["new_output"])
            await client2.send(json.dumps({"action": "job_status", "job_id": job_id, "request_id": "r3"}))
            self.assertEqual((await self.until(client2, "job_result"))[-1]["job"]["new_output"], "")

    async def test_background_job_can_be_stopped_and_listed(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(bridge, "JOBS_DIR", Path(tmp)):
            client = await self.connect()
            cmd = make_python_cmd("-u", "-c", "import time; print('up', flush=True); time.sleep(30)")
            await client.send(json.dumps({"action": "job_start", "command": cmd, "request_id": "a"}))
            job_id = (await self.until(client, "job_result"))[-1]["job"]["job_id"]
            await asyncio.sleep(0.3)
            await client.send(json.dumps({"action": "job_stop", "job_id": job_id, "request_id": "b"}))
            stopped = (await self.until(client, "job_result"))[-1]["job"]
            self.assertEqual(stopped["state"], "stopped")
            await client.send(json.dumps({"action": "job_list", "request_id": "c"}))
            jobs = (await self.until(client, "job_result"))[-1]["jobs"]
            self.assertTrue(any(j["job_id"] == job_id for j in jobs))
            await client.send(json.dumps({"action": "job_status", "job_id": "nope", "request_id": "d"}))
            self.assertFalse((await self.until(client, "job_result"))[-1]["ok"])


    @unittest.skipIf(sys.platform == "win32", "needs a POSIX shell")
    async def test_background_child_does_not_hold_the_command_open(self):
        client = await self.connect()
        started = time.monotonic()
        await self.execute(client, "sleep 30 & echo started $!", timeout_ms=20000)
        messages = await self.until(client, "completed")
        self.assertLess(time.monotonic() - started, 8)
        self.assertEqual(messages[-1]["exit_code"], 0)
        output = "".join(m["data"] for m in messages if m["type"] == "stdout")
        pid = int(output.split()[1])
        try:
            os.kill(pid, 0)  # still running: only the command ended, not the child
            self.assertTrue(any("background" in m.get("data", "") for m in messages if m["type"] == "stderr"))
        finally:
            os.kill(pid, 9)

    async def test_repeated_auth_keeps_the_session_and_its_commands(self):
        client = await self.connect()
        await self.execute(client, make_python_cmd("-c", "import time; time.sleep(1); print('done')"))
        await self.auth(client)
        messages = await self.until(client, "completed")
        self.assertIn("done", "".join(m.get("data", "") for m in messages))

    async def test_buffered_output_is_sent_once_and_before_newer_output(self):
        class Socket:
            def __init__(self, fail_after=None):
                self.sent, self.fail_after = [], fail_after

            async def send(self, text):
                if self.fail_after is not None and len(self.sent) >= self.fail_after:
                    raise bridge.websockets.exceptions.ConnectionClosedOK(None, None)
                self.sent.append(json.loads(text))
                await asyncio.sleep(0.01)

        session = bridge.BridgeSession(None)
        for i in range(3):
            await session.send("stdout", execution_id="x", data=str(i))
        first, second = Socket(fail_after=2), Socket()
        await session.attach(first)
        self.assertIsNone(session.websocket)
        attaching = asyncio.create_task(session.attach(second))
        await asyncio.sleep(0.005)
        await session.send("stdout", execution_id="x", data="3")
        await session.send("completed", execution_id="x", exit_code=0)
        await attaching
        self.assertEqual([m["type"] for m in first.sent + second.sent].count("auth_ok"), 2)
        self.assertEqual("auth_ok", second.sent.pop(0)["type"])
        self.assertEqual([m["data"] for m in first.sent[1:]], ["0"])
        self.assertEqual([m.get("data", m["type"]) for m in second.sent], ["1", "2", "3", "completed"])

    async def test_cd_dash_returns_to_the_previous_folder(self):
        with tempfile.TemporaryDirectory() as folder:
            client = await self.connect()
            before = None
            for command in ("cd " + shlex.quote(folder), "cd -"):
                await self.execute(client, command)
                done = (await self.until(client, "completed"))[-1]
                self.assertEqual(done["exit_code"], 0)
                before = done["cwd"]
            self.assertEqual(os.path.realpath(before), os.path.realpath(bridge.DEFAULT_CWD))

    async def test_bridge_token_cannot_be_read(self):
        client = await self.connect()
        await client.send(json.dumps({"action": "read_file", "path": "~/.termux_agent_token", "request_id": "r"}))
        reply = await self.receive(client)
        self.assertEqual(reply["type"], "error")
        self.assertNotIn(bridge.AUTH_TOKEN, json.dumps(reply))

    async def test_old_finished_jobs_and_logs_are_pruned(self):
        with tempfile.TemporaryDirectory() as folder, patch.object(bridge, "JOBS_DIR", Path(folder)), \
                patch.object(bridge, "MAX_FINISHED_JOBS", 2), patch.dict(bridge.JOBS, clear=True):
            for i in range(4):
                job = bridge.Job(f"0000000{i}", "n", "true", folder)
                job.exit_code, job.finished_at = 0, float(i + 1)
                job.log_path.write_text("log")
                os.utime(job.log_path, (i + 1, i + 1))
                bridge.JOBS[job.job_id] = job
            keep = Path(folder) / "my-notes.log"
            keep.write_text("not a job log")
            os.utime(keep, (0, 0))
            bridge.prune_jobs()
            self.assertEqual(sorted(bridge.JOBS), ["00000002", "00000003"])
            self.assertEqual(sorted(p.name for p in Path(folder).iterdir()),
                             ["00000002.log", "00000003.log", "my-notes.log"])


class ServiceOwnershipTests(unittest.IsolatedAsyncioTestCase):
    async def test_duplicate_start_preserves_running_pid(self):
        with tempfile.TemporaryDirectory() as directory:
            pid_file = Path(directory) / 'daemon.pid'
            pid_file.write_text('12345')
            server = await websockets.serve(bridge.handle_connection, bridge.HOST, 0)
            port = server.sockets[0].getsockname()[1]
            try:
                with patch.object(bridge, 'PORT', port), patch.object(bridge, 'PID_FILE', pid_file):
                    with self.assertRaises(OSError):
                        await bridge.main()
                self.assertEqual(pid_file.read_text(), '12345')
            finally:
                server.close()
                await server.wait_closed()
                for sig in (bridge.signal.SIGTERM, bridge.signal.SIGINT):
                    try:
                        asyncio.get_running_loop().remove_signal_handler(sig)
                    except (NotImplementedError, AttributeError):
                        pass

    async def test_cleanup_only_removes_owned_pid(self):
        with tempfile.TemporaryDirectory() as directory:
            pid_file = Path(directory) / 'daemon.pid'
            with patch.object(bridge, 'PID_FILE', pid_file):
                pid_file.write_text('12345')
                bridge.remove_owned_pid_file()
                self.assertTrue(pid_file.exists())
                pid_file.write_text(str(os.getpid()))
                bridge.remove_owned_pid_file()
                self.assertFalse(pid_file.exists())


if __name__ == "__main__":
    unittest.main()
