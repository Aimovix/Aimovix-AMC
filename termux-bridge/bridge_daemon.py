#!/usr/bin/env python3
"""
AMC - AI Mobile Center Bridge Daemon
High-performance WebSocket & HTTP bridge for controlling Termux from the Android Agent App.
Supports live streaming of stdout/stderr, process interruption, resource stats, and auth tokens.
"""

import asyncio
import json
import os
import signal
import sys
import subprocess
import shutil
import shlex
import time
import secrets
import hmac
import base64
import codecs
import stat
from contextlib import suppress
from pathlib import Path

# Install dependencies with setup.sh before starting the daemon.
import websockets

PORT = int(os.environ.get("BRIDGE_PORT", 8765))
HOST = "127.0.0.1"  # Device-local only; authentication is still mandatory.
TOKEN_FILE = Path.home() / ".termux_agent_token"
AGENT_DIR = Path.home() / ".termux_agent"
PID_FILE = AGENT_DIR / "daemon.pid"
DEFAULT_CWD = os.environ.get("HOME", os.path.expanduser("~"))


# Ensure full Termux binary paths are present in PATH
TERMUX_PREFIX = "/data/data/com.termux/files/usr"
TERMUX_BIN = f"{TERMUX_PREFIX}/bin"
TERMUX_APPLETS = f"{TERMUX_PREFIX}/bin/applets"

ENV = os.environ.copy()
if os.path.exists(TERMUX_BIN):
    ENV["PREFIX"] = TERMUX_PREFIX
    current_path = ENV.get("PATH", "")
    if TERMUX_BIN not in current_path:
        ENV["PATH"] = f"{TERMUX_BIN}:{TERMUX_APPLETS}:{current_path}"

def ensure_wake_lock():
    """Ensure Termux CPU wake lock is held to prevent Android deep sleep."""
    wake_lock = shutil.which("termux-wake-lock", path=ENV.get("PATH"))
    if wake_lock:
        try:
            subprocess.run([wake_lock], env=ENV, timeout=2, capture_output=True)
        except Exception:
            pass

def release_wake_lock():
    """Ensure Termux CPU wake lock is released on daemon shutdown."""
    wake_unlock = shutil.which("termux-wake-unlock", path=ENV.get("PATH"))
    if wake_unlock:
        try:
            subprocess.run([wake_unlock], env=ENV, timeout=2, capture_output=True)
        except Exception:
            pass

def update_termux_notification(status_text="Bridge active • Port 8765"):
    """Post or update an ongoing notification via termux-api to prevent background freeze."""
    termux_notif = shutil.which("termux-notification", path=ENV.get("PATH"))
    if termux_notif:
        try:
            subprocess.run([
                termux_notif,
                "--id", "amc_bridge",
                "--title", "AMC Termux Bridge (Active)",
                "--content", status_text,
                "--ongoing",
                "--priority", "high"
            ], env=ENV, timeout=2, capture_output=True)
        except Exception:
            pass

def remove_termux_notification():
    """Remove the ongoing Termux notification on shutdown."""
    termux_notif_rm = shutil.which("termux-notification-remove", path=ENV.get("PATH"))
    if termux_notif_rm:
        try:
            subprocess.run([termux_notif_rm, "amc_bridge"], env=ENV, timeout=2, capture_output=True)
        except Exception:
            pass

def load_or_generate_token() -> str:
    """Load existing auth token or create a secure random token."""
    if TOKEN_FILE.exists():
        TOKEN_FILE.chmod(0o600)
        token = TOKEN_FILE.read_text().strip()
        if token:
            return token
    token = secrets.token_hex(32)
    fd = os.open(TOKEN_FILE, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w") as token_file:
        token_file.write(token)
    TOKEN_FILE.chmod(0o600)
    return token

AUTH_TOKEN = load_or_generate_token()

_cached_battery = None
_last_battery_check = 0.0
_termux_api_available = True
_termux_api_consecutive_failures = 0
_termux_api_retry_after = 0.0

def get_battery_info_fast() -> dict | None:
    """Quickly read Android battery capacity and status from kernel sysfs without blocking."""
    try:
        cap_file = Path("/sys/class/power_supply/battery/capacity")
        if cap_file.exists():
            pct = int(cap_file.read_text().strip())
            stat_file = Path("/sys/class/power_supply/battery/status")
            status = stat_file.read_text().strip().upper() if stat_file.exists() else "UNKNOWN"
            return {
                "percentage": pct,
                "plugged": "AC" if status in ("CHARGING", "FULL") else "UNPLUGGED",
                "status": status,
                "health": "GOOD"
            }
    except Exception:
        pass
    return None

def get_system_info(cwd: str = DEFAULT_CWD) -> dict:
    """Collect system, memory, storage, and battery status via fast sysfs or termux-api."""
    global _cached_battery, _last_battery_check, _termux_api_available
    global _termux_api_consecutive_failures, _termux_api_retry_after
    info = {
        "os": sys.platform,
        "cwd": cwd,
        "python_version": sys.version.split()[0],
        "has_termux_api": shutil.which("termux-battery-status", path=ENV.get("PATH")) is not None,
        "has_llama": shutil.which("llama-server", path=ENV.get("PATH")) is not None,
    }

    # 1. First try fast kernel sysfs battery read (0.1ms, non-blocking)
    fast_batt = get_battery_info_fast()
    if fast_batt is not None:
        info["battery"] = fast_batt
        _cached_battery = fast_batt
        _termux_api_consecutive_failures = 0
        _termux_api_retry_after = 0.0
        _termux_api_available = True
    else:
        # 2. Fallback to cached battery or termux-battery-status with short 1.5s timeout
        now = time.time()
        if info["has_termux_api"] and (now >= _termux_api_retry_after):
            if _cached_battery is not None and (now - _last_battery_check < 30.0):
                info["battery"] = _cached_battery
            else:
                try:
                    res = subprocess.run(["termux-battery-status"], capture_output=True, text=True, timeout=1.5, env=ENV)
                    if res.returncode == 0 and res.stdout.strip():
                        _cached_battery = json.loads(res.stdout)
                        _last_battery_check = now
                        _termux_api_consecutive_failures = 0
                        _termux_api_retry_after = 0.0
                        _termux_api_available = True
                        info["battery"] = _cached_battery
                    else:
                        _termux_api_consecutive_failures += 1
                        _termux_api_retry_after = now + min(120.0, 15.0 * _termux_api_consecutive_failures)
                        _termux_api_available = False
                        if _cached_battery:
                            info["battery"] = _cached_battery
                except Exception:
                    _termux_api_consecutive_failures += 1
                    _termux_api_retry_after = now + min(120.0, 15.0 * _termux_api_consecutive_failures)
                    _termux_api_available = False
                    if _cached_battery:
                        info["battery"] = _cached_battery
        elif _cached_battery:
            info["battery"] = _cached_battery

    # Disk usage in HOME
    try:
        total, used, free = shutil.disk_usage(cwd)
        info["disk"] = {
            "total_mb": total // (1024 * 1024),
            "free_mb": free // (1024 * 1024),
            "used_mb": used // (1024 * 1024)
        }
    except Exception:
        pass

    return info

def validate_file_path(target_path_str: str, base_cwd: str = DEFAULT_CWD, for_write: bool = True) -> tuple[Path, str | None]:
    """
    Validate target path against path traversal, sensitive configuration files, and system directories.
    Returns a tuple of (resolved_path, error_message).
    """
    if not target_path_str or not target_path_str.strip():
        return Path(), "A file path is required."

    # Guard against shell command injection and control characters in file paths
    forbidden_chars = {";", "&", "|", "`", "$", "\n", "\r", "\0"}
    if any(ch in target_path_str for ch in forbidden_chars):
        return Path(), "Security block: File path contains forbidden shell metacharacters or control characters."

    expanded = os.path.expanduser(target_path_str.strip())
    if not os.path.isabs(expanded):
        target = Path(base_cwd) / expanded
    else:
        target = Path(expanded)

    try:
        resolved = target.resolve()
    except Exception as e:
        return Path(), f"Invalid path: {e}"

    home = Path(DEFAULT_CWD).resolve()

    if for_write:
        # Prevent writing outside HOME or allowed Android storage directories
        allowed_roots = [home]
        for candidate_str in ("/storage/emulated/0", "/sdcard", "/storage/self/primary"):
            candidate = Path(candidate_str)
            try:
                allowed_roots.append(candidate.resolve())
            except Exception:
                pass
            allowed_roots.append(candidate)

        # Allow targets of valid symlinks configured in ~/storage/ (e.g. termux-setup-storage)
        storage_dir = home / "storage"
        if storage_dir.is_dir():
            try:
                allowed_roots.append(storage_dir.resolve())
            except Exception:
                pass
            try:
                for entry in storage_dir.iterdir():
                    if entry.is_symlink():
                        try:
                            sym_target = entry.resolve()
                            if sym_target not in (Path("/"), Path("/etc"), Path("/proc"), Path("/sys")):
                                allowed_roots.append(sym_target)
                        except Exception:
                            pass
            except Exception:
                pass

        in_allowed_root = False
        for root in allowed_roots:
            try:
                resolved.relative_to(root)
                in_allowed_root = True
                break
            except ValueError:
                pass

        if not in_allowed_root:
            return resolved, f"Security block: Writing outside home directory ({home}) is forbidden."

        # Prevent modification of shell initialization & profile files
        sensitive_filenames = {
            ".bashrc", ".bash_profile", ".bash_login", ".bash_logout",
            ".profile", ".zshrc", ".zprofile", ".zshenv", ".zlogin", ".zlogout",
            ".login", ".cshrc", ".tcshrc", ".kshrc",
            ".termux_agent_token"
        }
        if resolved.name.lower() in sensitive_filenames:
            return resolved, f"Security block: Modifying sensitive configuration file '{resolved.name}' is forbidden."

        # Prevent modification inside critical directories
        sensitive_dirs = {".ssh", ".termux", ".termux_agent", ".gnupg"}
        for part in resolved.parts:
            if part.lower() in sensitive_dirs:
                return resolved, f"Security block: Modifying files in sensitive directory '{part}' is forbidden."
    else:
        # Prevent reading sensitive key material directly via bridge
        sensitive_read_dirs = {".ssh", ".gnupg"}
        for part in resolved.parts:
            if part.lower() in sensitive_read_dirs:
                return resolved, f"Security block: Reading files in sensitive directory '{part}' is forbidden."
        if resolved.name.lower() == TOKEN_FILE.name:
            return resolved, "Security block: Reading the bridge token is forbidden."

    return resolved, None

def cleanup_process_resources(process):
    """Cleanly close subprocess transports and pipe handles to avoid ResourceWarnings and leaks."""
    if process is None:
        return
    for stream in (getattr(process, "stdin", None), getattr(process, "stdout", None), getattr(process, "stderr", None)):
        if stream is not None:
            transport = getattr(stream, "_transport", None)
            if transport is not None and hasattr(transport, "close") and not transport.is_closing():
                try:
                    transport.close()
                except Exception:
                    pass
    transport = getattr(process, "_transport", None)
    if transport is not None and hasattr(transport, "close") and not transport.is_closing():
        try:
            transport.close()
        except Exception:
            pass

RECONNECT_GRACE_SECONDS = float(os.environ.get("BRIDGE_RECONNECT_GRACE", 30.0))
DETACHED_SESSIONS: dict[str, "BridgeSession"] = {}

# Commands that may run at the same time on one connection (agent, terminal, background jobs).
MAX_CONCURRENT_EXECUTIONS = int(os.environ.get("BRIDGE_MAX_EXECUTIONS", 4))
# Largest WebSocket frame. Clients split bigger writes into append chunks.
MAX_FRAME_BYTES = 10 * 1024 * 1024
# Largest file written through write_file in total (all chunks).
MAX_WRITE_FILE_BYTES = 64 * 1024 * 1024
LLM_SCRIPT = Path(__file__).with_name("local_model_manager.sh")
# Background jobs (#13): detached from any connection, output in a log file the agent can read.
JOBS_DIR = Path(os.environ.get("BRIDGE_JOBS_DIR", str(Path.home() / ".amc" / "jobs")))
MAX_RUNNING_JOBS = int(os.environ.get("BRIDGE_MAX_JOBS", 8))
MAX_JOB_OUTPUT_CHUNK = 8 * 1024
# Finished background jobs (and their log files) kept for later reading; older ones are removed.
MAX_FINISHED_JOBS = 50
# A command counts as finished this long after its shell ended, even when a child it left in the
# background ("server &") still holds the output pipe.
BACKGROUND_OUTPUT_IDLE = 1.0
BACKGROUND_OUTPUT_MAX = 10.0
JOB_ACTIONS = ("job_start", "job_status", "job_stop", "job_list")
LLM_ACTIONS = ("llm_status", "llm_install", "llm_start", "llm_stop", "llm_cancel", "llm_delete")


class Job:
    """A command running in the background, independent of connections (#13)."""

    def __init__(self, job_id: str, name: str, command: str, cwd: str):
        self.job_id = job_id
        self.name = name
        self.command = command
        self.cwd = cwd
        self.log_path = JOBS_DIR / f"{job_id}.log"
        self.process = None
        self.started_at = time.time()
        self.finished_at = None
        self.exit_code = None
        self.read_offset = 0
        self.waiter = None
        self.stopped = False

    def running(self) -> bool:
        return self.exit_code is None and self.process is not None

    def state(self) -> str:
        if self.exit_code is None:
            return "running"
        return "stopped" if self.stopped else ("done" if self.exit_code == 0 else "failed")

    def describe(self, new_output: str | None = None) -> dict:
        info = {
            "job_id": self.job_id, "name": self.name, "command": self.command[:300], "state": self.state(),
            "exit_code": self.exit_code, "started_at": int(self.started_at),
            "runtime_s": int((self.finished_at or time.time()) - self.started_at), "log": str(self.log_path),
        }
        if new_output is not None:
            info["new_output"] = new_output
        return info

    def read_new_output(self) -> str:
        """Output since the last read (at most 8 KiB; the newest part when there is more)."""
        try:
            size = self.log_path.stat().st_size
        except FileNotFoundError:
            return ""
        previous = self.read_offset
        start = max(previous, size - MAX_JOB_OUTPUT_CHUNK)
        with open(self.log_path, "rb") as f:
            f.seek(start)
            data = f.read(size - start)
        self.read_offset = size
        text = data.decode("utf-8", errors="replace")
        if start > previous:
            text = f"[... {start - previous} bytes skipped, see {self.log_path} ...]\n" + text
        return text


JOBS: dict[str, Job] = {}


def prune_jobs():
    """Forget the oldest finished jobs and delete their logs, so neither memory nor storage grows forever."""
    finished = sorted((j for j in JOBS.values() if not j.running()), key=lambda j: j.finished_at or j.started_at)
    for job in finished[:-MAX_FINISHED_JOBS]:
        del JOBS[job.job_id]
    # Logs of earlier daemon runs have no Job object: go by the files. Only names this daemon writes.
    logs = []
    for path in JOBS_DIR.glob("*.log"):
        job = JOBS.get(path.stem)
        if len(path.stem) == 8 and all(c in "0123456789abcdef" for c in path.stem) and not (job and job.running()):
            with suppress(OSError):
                logs.append((path.stat().st_mtime, path))
    logs.sort(key=lambda item: item[0])
    for _, path in logs[:-MAX_FINISHED_JOBS]:
        if path.stem not in JOBS:
            with suppress(OSError):
                path.unlink()


async def start_job(command: str, name: str, cwd: str) -> Job:
    running = sum(1 for j in JOBS.values() if j.running())
    if running >= MAX_RUNNING_JOBS:
        raise ValueError(f"Too many background jobs are running ({running}). Stop one first.")
    JOBS_DIR.mkdir(parents=True, exist_ok=True)
    prune_jobs()
    job = Job(secrets.token_hex(4), (name or command)[:60], command, cwd)
    log = open(job.log_path, "wb")
    try:
        shell = shutil.which("bash", path=ENV.get("PATH")) or shutil.which("sh") or "sh"
        job.process = await asyncio.create_subprocess_shell(
            command, stdin=asyncio.subprocess.DEVNULL, stdout=log, stderr=asyncio.subprocess.STDOUT,
            cwd=cwd, executable=shell if sys.platform != "win32" else None, env=ENV,
            start_new_session=sys.platform != "win32"
        )
    finally:
        log.close()
    JOBS[job.job_id] = job

    async def wait():
        code = await job.process.wait()
        job.exit_code = code
        job.finished_at = time.time()
        cleanup_process_resources(job.process)

    job.waiter = asyncio.create_task(wait())
    return job


async def stop_job(job: Job):
    if job.running():
        job.stopped = True
        await terminate_process_tree(job.process)
        if job.waiter is not None:
            with suppress(asyncio.TimeoutError, asyncio.CancelledError):
                await asyncio.wait_for(asyncio.shield(job.waiter), timeout=3)


def register_detached_session(session: "BridgeSession"):
    """Register a detached session during reconnect grace window."""
    DETACHED_SESSIONS[session.session_id] = session
    for execution_id in list(session.executions):
        DETACHED_SESSIONS[execution_id] = session

def unregister_detached_session(session: "BridgeSession"):
    """Remove all references to session from DETACHED_SESSIONS."""
    for k in list(DETACHED_SESSIONS.keys()):
        if DETACHED_SESSIONS[k] is session:
            del DETACHED_SESSIONS[k]

def pop_detached_session_for(execution_ids) -> "BridgeSession | None":
    """A client that claims only its own executions (#15): reattach the session that runs one of
    them, never someone else's session."""
    ids = [str(i) for i in (execution_ids or []) if i]
    for execution_id in ids:
        sess = DETACHED_SESSIONS.get(execution_id)
        if sess is None:
            for candidate in list(DETACHED_SESSIONS.values()):
                if execution_id in getattr(candidate, "executions", {}):
                    sess = candidate
                    break
        if sess is not None:
            unregister_detached_session(sess)
            return sess
    return None


def pop_detached_session(execution_id: str | None = None) -> "BridgeSession | None":
    """Retrieve and unregister a detached session by execution_id or most recent."""
    matched = None
    if execution_id:
        for k, sess in list(DETACHED_SESSIONS.items()):
            if k == execution_id or execution_id in getattr(sess, "executions", {}):
                matched = sess
                break
    elif DETACHED_SESSIONS:
        matched = next(reversed(list(DETACHED_SESSIONS.values())))
    if matched is not None:
        unregister_detached_session(matched)
        return matched
    return None


async def terminate_process_tree(process):
    """Stop a command's whole process group (SIGINT, SIGTERM, then SIGKILL)."""
    if process is None:
        return
    if sys.platform == "win32":
        try:
            if process.returncode is None:
                process.kill()
        except ProcessLookupError:
            pass
        with suppress(asyncio.TimeoutError):
            await asyncio.wait_for(process.wait(), timeout=2)
        cleanup_process_resources(process)
        return

    # Signal the entire group, even if its shell has already exited.
    sigkill = getattr(signal, "SIGKILL", signal.SIGTERM)
    for sig in (signal.SIGINT, signal.SIGTERM, sigkill):
        try:
            os.killpg(process.pid, sig)
        except ProcessLookupError:
            break
        if sig != sigkill:
            await asyncio.sleep(0.25)
            if process.returncode is not None:
                break
    with suppress(asyncio.TimeoutError):
        await asyncio.wait_for(process.wait(), timeout=2)
    cleanup_process_resources(process)


class Execution:
    """One running command of a session, addressed by its execution_id."""

    def __init__(self, session: "BridgeSession", execution_id: str):
        self.session = session
        self.execution_id = execution_id
        self.task: asyncio.Task | None = None
        self.process = None

    def is_running(self) -> bool:
        return self.task is not None and not self.task.done()

    async def terminate_process(self):
        await terminate_process_tree(self.process)

    async def stop(self):
        task = self.task
        if task is not None and not task.done() and task is not asyncio.current_task():
            task.cancel()
            with suppress(asyncio.CancelledError):
                await task
        if self.process is not None:
            await self.terminate_process()
            cleanup_process_resources(self.process)
            self.process = None

    async def run(self, command, cwd, timeout_seconds):
        session = self.session
        execution_id = self.execution_id
        readers = []
        try:
            trimmed = command.strip()
            if trimmed.startswith("cd ") or trimmed == "cd":
                try:
                    tokens = shlex.split(trimmed)
                    # Only intercept a plain cd; let the shell handle compound commands.
                    if tokens and tokens[0] == "cd" and len(tokens) <= 2 and not any(
                        char in trimmed for char in ";&|<>\n\x60"
                    ):
                        raw_target = tokens[1] if len(tokens) == 2 else DEFAULT_CWD
                        if raw_target == "-":
                            raw_target = session.previous_cwd or cwd
                        target = os.path.expandvars(os.path.expanduser(raw_target))
                        target = os.path.abspath(os.path.join(cwd, target))
                        if not os.path.isdir(target):
                            raise ValueError(f"Directory not found: {target}")
                        session.previous_cwd = cwd
                        session.cwd = target
                        await session.send("stdout", execution_id=execution_id, data=f"Directory changed to: {target}\n")
                        await session.send("completed", execution_id=execution_id, exit_code=0, cwd=session.cwd)
                        return
                except ValueError as err:
                    if str(err).startswith("Directory not found:"):
                        raise
                    pass

            shell = shutil.which("bash", path=ENV.get("PATH")) or shutil.which("sh") or "sh"
            # Shield spawn so cancellation cannot orphan a process created concurrently.
            spawning = asyncio.create_task(asyncio.create_subprocess_shell(
                command, stdin=asyncio.subprocess.DEVNULL,
                stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.PIPE,
                cwd=cwd, executable=shell if sys.platform != "win32" else None,
                env=ENV, start_new_session=sys.platform != "win32"
            ))
            try:
                self.process = await asyncio.shield(spawning)
            except asyncio.CancelledError:
                self.process = await spawning
                raise

            last_activity = time.monotonic()
            sending = 0

            async def stream(reader, kind):
                nonlocal last_activity, sending
                decoder = codecs.getincrementaldecoder("utf-8")(errors="replace")
                while True:
                    chunk = await reader.read(4096)
                    last_activity = time.monotonic()
                    if not chunk:
                        tail = decoder.decode(b"", final=True)
                        if tail:
                            await session.send(kind, execution_id=execution_id, data=tail)
                        break
                    sending += 1
                    try:
                        await session.send(kind, execution_id=execution_id, data=decoder.decode(chunk))
                    finally:
                        sending -= 1
                        last_activity = time.monotonic()

            async def finished() -> bool:
                """Waits for the command. False: its shell ended, but a background child keeps the output open."""
                exited_at = None
                pending = set(readers)
                while True:
                    done, pending = await asyncio.wait(pending, timeout=0.2)
                    for reader in done:
                        reader.result()
                    if not pending:
                        await self.process.wait()
                        return True
                    if self.process.returncode is None:
                        continue
                    now = time.monotonic()
                    exited_at = exited_at or now
                    idle = not sending and now - max(last_activity, exited_at) >= BACKGROUND_OUTPUT_IDLE
                    if idle or now - exited_at >= BACKGROUND_OUTPUT_MAX:
                        return False

            readers = [
                asyncio.create_task(stream(self.process.stdout, "stdout")),
                asyncio.create_task(stream(self.process.stderr, "stderr"))
            ]
            try:
                if not await asyncio.wait_for(finished(), timeout_seconds):
                    await session.send(
                        "stderr", execution_id=execution_id,
                        data="[AMC] A process started in the background is still running; its further output is not shown. "
                             "Use a background job to follow it.\n")
            except asyncio.TimeoutError:
                await self.terminate_process()
                await session.send("error", execution_id=execution_id, error="Command timed out and was stopped.")
                return
            await session.send("completed", execution_id=execution_id,
                               exit_code=self.process.returncode, cwd=session.cwd)
        except asyncio.CancelledError:
            await self.terminate_process()
            raise
        except Exception as error:
            await self.terminate_process()
            with suppress(websockets.exceptions.ConnectionClosed):
                await session.send("error", execution_id=execution_id, error=str(error))
        finally:
            for reader in readers:
                if not reader.done():
                    reader.cancel()
            if readers:
                await asyncio.gather(*readers, return_exceptions=True)
            if self.process is not None:
                cleanup_process_resources(self.process)
            self.process = None
            if session.executions.get(execution_id) is self:
                del session.executions[execution_id]


class BridgeSession:
    """Own execution state per authenticated connection. Several commands may run at once,
    each tracked by its execution_id (the agent, the terminal and background jobs share one
    connection)."""

    def __init__(self, websocket):
        self.session_id = secrets.token_hex(8)
        self.websocket = websocket
        self.cwd = DEFAULT_CWD
        self.previous_cwd: str | None = None
        self.executions: dict[str, Execution] = {}
        self.buffered_output = []
        self.buffered_events = []
        self.grace_task = None
        self.file_tasks = set()

    def is_running(self) -> bool:
        return any(e.is_running() for e in self.executions.values())

    async def attach(self, websocket, **hello):
        """
        Re-attach a newly connected WebSocket to an existing running session. The client gets the
        auth_ok message ([hello]) first, then what it missed. "reattached" also names commands that
        ended meanwhile: their results follow right after it.
        """
        if self.grace_task is not None and not self.grace_task.done():
            self.grace_task.cancel()
            self.grace_task = None
        # Output that arrives meanwhile keeps being buffered, so it cannot overtake older output.
        self.websocket = None
        system = await asyncio.to_thread(get_system_info, self.cwd)
        waiting = {item.get("execution_id") for item in self.buffered_output + self.buffered_events}
        reattached = sorted(set(self.executions) | {i for i in waiting if i})
        try:
            await websocket.send(json.dumps({
                "type": "auth_ok", "system": system, "cwd": self.cwd, **hello, "reattached": reattached
            }))
        except websockets.exceptions.ConnectionClosed:
            return
        if await self.flush_buffered(websocket):
            self.websocket = websocket

    async def flush_buffered(self, websocket) -> bool:
        """Sends what was buffered while disconnected, each item once. False: this connection closed too."""
        while self.buffered_output or self.buffered_events:
            source = self.buffered_output or self.buffered_events
            item = source.pop(0)
            try:
                await websocket.send(json.dumps(item))
            except websockets.exceptions.ConnectionClosed:
                source.insert(0, item)
                return False
        return True

    async def wait_grace_period(self, duration: float):
        """Wait for reconnect; if grace period expires without reconnection, stop execution."""
        try:
            await asyncio.sleep(duration)
            await self.stop()
        except asyncio.CancelledError:
            pass
        finally:
            unregister_detached_session(self)

    async def send(self, kind, **payload):
        msg = json.dumps({"type": kind, **payload})
        if self.websocket is not None:
            try:
                await self.websocket.send(msg)
                return
            except websockets.exceptions.ConnectionClosed:
                self.websocket = None
        if kind in ("completed", "interrupted", "error", "llm_result"):
            self.buffered_events.append({"type": kind, **payload})
        elif kind in ("stdout", "stderr"):
            self.buffered_output.append({"type": kind, **payload})
            if len(self.buffered_output) > 200:
                self.buffered_output.pop(0)

    def start_execution(self, command, execution_id, cwd, timeout_seconds) -> Execution:
        execution = Execution(self, execution_id)
        self.executions[execution_id] = execution
        execution.task = asyncio.create_task(execution.run(command, cwd, timeout_seconds))
        return execution

    async def stop_execution(self, execution_id: str) -> bool:
        execution = self.executions.pop(execution_id, None)
        if execution is None:
            return False
        await execution.stop()
        return True

    async def stop(self):
        curr = asyncio.current_task()
        if self.grace_task is not None and self.grace_task != curr and not self.grace_task.done():
            self.grace_task.cancel()
            self.grace_task = None
        for execution_id in list(self.executions):
            await self.stop_execution(execution_id)
        for ft in list(self.file_tasks):
            if not ft.done():
                ft.cancel()
        if self.file_tasks:
            await asyncio.gather(*self.file_tasks, return_exceptions=True)
            self.file_tasks.clear()
        self.buffered_output.clear()
        self.buffered_events.clear()
        unregister_detached_session(self)

    async def transfer_file(self, action, msg):
        request_path = msg.get("path", "")
        request_id = msg.get("request_id")
        extra = {"request_id": request_id} if request_id is not None else {}
        for_write = (action == "write_file")
        try:
            resolved_path, err = validate_file_path(request_path, self.cwd, for_write=for_write)
            if err:
                with suppress(websockets.exceptions.ConnectionClosed):
                    await self.send("error", path=request_path, error=err, **extra)
                return

            path = str(resolved_path)
            if action == "write_file":
                content = msg.get("content", "")
                if not isinstance(content, str):
                    raise ValueError("File content must be a string.")
                mode = msg.get("mode", "write")
                if mode not in ("write", "append"):
                    raise ValueError("mode must be 'write' or 'append'.")
                def write():
                    if os.path.exists(path) and not stat.S_ISREG(os.stat(path).st_mode):
                        raise ValueError("Target exists and is not a regular file.")
                    data = content.encode("utf-8")
                    existing = os.path.getsize(path) if (mode == "append" and os.path.exists(path)) else 0
                    if existing + len(data) > MAX_WRITE_FILE_BYTES:
                        raise ValueError(f"File would exceed the {MAX_WRITE_FILE_BYTES // (1024 * 1024)} MiB write limit.")
                    os.makedirs(os.path.dirname(path), exist_ok=True)
                    # Append on the server: a failed read on the client can never truncate the file.
                    with open(path, "ab" if mode == "append" else "wb") as target:
                        target.write(data)
                    return os.path.getsize(path)
                size = await asyncio.to_thread(write)
                with suppress(websockets.exceptions.ConnectionClosed):
                    await self.send("file_written", path=request_path, success=True, mode=mode, size=size, **extra)
            else:
                def read():
                    if not os.path.exists(path):
                        raise FileNotFoundError(f"No such file: {request_path}")
                    st = os.stat(path)
                    if not stat.S_ISREG(st.st_mode):
                        raise ValueError(f"Path is not a regular file: {request_path}")
                    flags = os.O_RDONLY
                    if hasattr(os, "O_NONBLOCK"):
                        flags |= os.O_NONBLOCK
                    fd = os.open(path, flags)
                    try:
                        f_st = os.fstat(fd)
                        if not stat.S_ISREG(f_st.st_mode):
                            raise ValueError(f"Path is not a regular file: {request_path}")
                        with os.fdopen(fd, "rb") as source:
                            data = source.read(5 * 1024 * 1024 + 1)
                            fd = None
                    finally:
                        if fd is not None:
                            os.close(fd)
                    if len(data) > 5 * 1024 * 1024:
                        raise ValueError("File exceeds the 5 MiB transfer limit.")
                    return data
                data = await asyncio.to_thread(read)
                with suppress(websockets.exceptions.ConnectionClosed):
                    if action == "read_file_base64":
                        await self.send("file_base64", path=request_path, data=base64.b64encode(data).decode("ascii"), **extra)
                    else:
                        await self.send("file_content", path=request_path, content=data.decode("utf-8", errors="replace"), **extra)
        except asyncio.CancelledError:
            pass
        except Exception as error:
            with suppress(websockets.exceptions.ConnectionClosed):
                await self.send("error", path=request_path, error=str(error), **extra)

    async def llm_action(self, action, msg):
        """Local model management (status, install, start, stop, cancel, delete) through local_model_manager.sh."""
        request_id = msg.get("request_id")
        extra = {"request_id": request_id} if request_id is not None else {}
        try:
            args = llm_command_args(action, msg)
            # install only starts the background download and returns; start waits for the server.
            timeout = 180
            process = await asyncio.create_subprocess_exec(
                *args, stdin=asyncio.subprocess.DEVNULL,
                stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.STDOUT,
                env=ENV, start_new_session=sys.platform != "win32"
            )
            try:
                out, _ = await asyncio.wait_for(process.communicate(), timeout)
            except asyncio.TimeoutError:
                await terminate_process_tree(process)
                raise ValueError(f"{action} timed out after {timeout} s.")
            except asyncio.CancelledError:
                await terminate_process_tree(process)
                raise
            finally:
                cleanup_process_resources(process)
            text = out.decode("utf-8", errors="replace")
            status = parse_llm_status(text)
            with suppress(websockets.exceptions.ConnectionClosed):
                await self.send("llm_result", action=action, ok=process.returncode == 0,
                                exit_code=process.returncode, output=text[-8000:], status=status, **extra)
        except asyncio.CancelledError:
            pass
        except Exception as error:
            with suppress(websockets.exceptions.ConnectionClosed):
                await self.send("llm_result", action=action, ok=False, exit_code=1, output=str(error), status={}, **extra)


_LLM_ARG_PATTERN = {
    "model": r"[A-Za-z0-9._\-]{1,128}",
    "url": r"https://[A-Za-z0-9._~:/?#\[\]@!$&'()*+,;=%\-]{1,1024}",
    "sha256": r"[A-Fa-f0-9]{64}",
    "ctx": r"\d{3,6}",
    "threads": r"\d{1,2}",
    "port": r"\d{2,5}",
    "size": r"\d{1,13}",
}


def llm_command_args(action: str, msg: dict) -> list[str]:
    """Builds the argv for local_model_manager.sh. Every value is validated; nothing reaches a shell."""
    import re
    if action not in LLM_ACTIONS:
        raise ValueError("Unknown llm action.")
    if not LLM_SCRIPT.exists():
        raise ValueError(f"{LLM_SCRIPT.name} is missing next to the bridge daemon.")
    bash = shutil.which("bash", path=ENV.get("PATH")) or "bash"
    args = [bash, str(LLM_SCRIPT), action.removeprefix("llm_")]
    for key, pattern in _LLM_ARG_PATTERN.items():
        value = msg.get(key)
        if value is None or value == "":
            continue
        value = str(value)
        if not re.fullmatch(pattern, value):
            raise ValueError(f"Invalid value for {key}.")
        args += [f"--{key}", value]
    return args


def parse_llm_status(text: str) -> dict:
    """Reads KEY=VALUE lines (prefixed with 'status.') printed by local_model_manager.sh."""
    status = {}
    for line in text.splitlines():
        if line.startswith("status.") and "=" in line:
            key, _, value = line[len("status."):].partition("=")
            status[key.strip()] = value.strip()
    return status


async def handle_connection(websocket):
    """Require a token for every client; receive controls while commands run."""
    session = None
    authenticated = False
    try:
        async for message in websocket:
            try:
                msg = json.loads(message)
                if not isinstance(msg, dict):
                    raise ValueError("Expected a JSON object.")
            except (ValueError, TypeError):
                if session is not None:
                    await session.send("error", error="Invalid JSON object.")
                else:
                    with suppress(websockets.exceptions.ConnectionClosed):
                        await websocket.send(json.dumps({"type": "error", "error": "Invalid JSON object."}))
                continue
            action = msg.get("action")
            if action == "auth":
                token = msg.get("token")
                if isinstance(token, str) and AUTH_TOKEN and hmac.compare_digest(
                    token.encode("utf-8"), AUTH_TOKEN.encode("utf-8")
                ):
                    if session is not None:
                        # A repeated auth keeps the session: a new one would orphan its running commands.
                        matched_session = None
                    elif msg.get("claim") == "own":
                        matched_session = pop_detached_session_for(msg.get("execution_ids"))
                    else:
                        matched_session = pop_detached_session(msg.get("execution_id"))
                    authenticated = True
                    hello = {
                        "capabilities": ["concurrent_execute", "write_append", "llm", "llm_background_install",
                                         "claim_own", "jobs"],
                        "max_frame_bytes": MAX_FRAME_BYTES,
                    }
                    if matched_session is not None:
                        session = matched_session
                        await session.attach(websocket, **hello)
                    else:
                        if session is None:
                            session = BridgeSession(websocket)
                        info = await asyncio.to_thread(get_system_info, session.cwd)
                        await session.send("auth_ok", system=info, cwd=session.cwd, **hello, reattached=[])
                else:
                    err_msg = json.dumps({"type": "auth_fail", "error": "Authentication failed: invalid token."})
                    with suppress(websockets.exceptions.ConnectionClosed):
                        await websocket.send(err_msg)
                    await websocket.close(code=1008, reason="Authentication required")
                    return
                continue
            if not authenticated or session is None:
                err_payload = {"type": "error", "error": "Authentication required."}
                if msg.get("execution_id"):
                    err_payload["execution_id"] = msg.get("execution_id")
                with suppress(websockets.exceptions.ConnectionClosed):
                    await websocket.send(json.dumps(err_payload))
                continue
            if action == "ping":
                resp = {"timestamp": msg.get("timestamp", 0)}
                if "ping_id" in msg:
                    resp["ping_id"] = msg["ping_id"]
                await session.send("pong", **resp)
            elif action == "sys_info":
                sys_data = await asyncio.to_thread(get_system_info, session.cwd)
                await session.send("sys_info", data=sys_data, system=sys_data, cwd=session.cwd)
            elif action == "execute":
                command = msg.get("command")
                raw_exec_id = msg.get("execution_id")
                execution_id = str(raw_exec_id) if raw_exec_id is not None and str(raw_exec_id).strip() else "default"
                if not isinstance(command, str) or not command.strip():
                    await session.send("error", execution_id=execution_id, error="Command must be a nonempty string.")
                    continue
                existing = session.executions.get(execution_id)
                if existing is not None and existing.is_running():
                    await session.send("error", execution_id=execution_id, error="A command with this execution_id is already running.")
                    continue
                running = sum(1 for e in session.executions.values() if e.is_running())
                if running >= MAX_CONCURRENT_EXECUTIONS:
                    await session.send("error", execution_id=execution_id,
                                       error=f"Too many commands are running at once ({running}). Wait for one to finish.")
                    continue
                raw_cwd = msg.get("cwd")
                cwd = raw_cwd if (isinstance(raw_cwd, str) and raw_cwd.strip()) else session.cwd
                if not isinstance(cwd, str):
                    await session.send("error", execution_id=execution_id, error="Invalid working directory.")
                    continue
                timeout_ms = msg.get("timeout_ms")
                if timeout_ms is None:
                    timeout_ms = 90000
                elif not isinstance(timeout_ms, (int, float)) or not 1 <= timeout_ms <= 3600000:
                    await session.send("error", execution_id=execution_id, error="Invalid command timeout.")
                    continue
                session.start_execution(command.strip(), execution_id, cwd, timeout_ms / 1000)
            elif action == "interrupt":
                requested = msg.get("execution_id")
                if requested:
                    requested = str(requested)
                    if requested not in session.executions:
                        await session.send("error", execution_id=requested, error="Execution is no longer active.")
                        continue
                    targets = [requested]
                else:
                    # No id: stop everything running on this connection (emergency stop).
                    targets = list(session.executions)
                for execution_id in targets:
                    await session.stop_execution(execution_id)
                if not targets:
                    await session.send("interrupted", execution_id="")
                for execution_id in targets:
                    await session.send("interrupted", execution_id=execution_id)
                    await session.send("completed", execution_id=execution_id, exit_code=130, cwd=session.cwd)
            elif action in ("read_file", "read_file_base64", "write_file"):
                request_id = msg.get("request_id")
                extra = {"request_id": request_id} if request_id is not None else {}
                if not isinstance(msg.get("path"), str) or not msg["path"]:
                    await session.send("error", error="A file path is required.", **extra)
                    continue
                ftask = asyncio.create_task(session.transfer_file(action, msg))
                session.file_tasks.add(ftask)
                ftask.add_done_callback(session.file_tasks.discard)
            elif action in JOB_ACTIONS:
                request_id = msg.get("request_id")
                extra = {"request_id": request_id} if request_id is not None else {}
                try:
                    if action == "job_start":
                        command = msg.get("command")
                        if not isinstance(command, str) or not command.strip():
                            raise ValueError("Command must be a nonempty string.")
                        raw_cwd = msg.get("cwd")
                        cwd = raw_cwd if isinstance(raw_cwd, str) and raw_cwd.strip() and os.path.isdir(raw_cwd) else session.cwd
                        job = await start_job(command.strip(), str(msg.get("name") or ""), cwd)
                        await session.send("job_result", ok=True, job=job.describe(), **extra)
                    elif action == "job_list":
                        await session.send("job_result", ok=True, jobs=[j.describe() for j in JOBS.values()], **extra)
                    else:
                        job = JOBS.get(str(msg.get("job_id") or ""))
                        if job is None:
                            raise ValueError("No background job with this id. Use job_list to see the jobs.")
                        if action == "job_stop":
                            await stop_job(job)
                            await session.send("job_result", ok=True, job=job.describe(job.read_new_output()), **extra)
                        else:
                            await session.send("job_result", ok=True, job=job.describe(job.read_new_output()), **extra)
                except Exception as error:
                    await session.send("job_result", ok=False, error=str(error), **extra)
            elif action in LLM_ACTIONS:
                ltask = asyncio.create_task(session.llm_action(action, msg))
                session.file_tasks.add(ltask)
                ltask.add_done_callback(session.file_tasks.discard)
            else:
                await session.send("error", error="Unknown action.")
    except websockets.exceptions.ConnectionClosed:
        pass
    finally:
        if session is not None:
            session.websocket = None
            if session.is_running():
                register_detached_session(session)
                session.grace_task = asyncio.create_task(
                    session.wait_grace_period(RECONNECT_GRACE_SECONDS)
                )
            else:
                await session.stop()


def _watchdog_sync_cycle():
    """Run wake-lock and notification update in background thread so event loop is never blocked."""
    try:
        ensure_wake_lock()
        info = get_system_info()
        batt = info.get("battery", {})
        pct = batt.get("percentage")
        status_text = f"Port {PORT} • Battery: {pct}%" if pct is not None else f"Port {PORT} • Background active"
        update_termux_notification(status_text)
    except Exception:
        pass

async def background_watchdog():
    """Background task running alongside the websocket server to keep Termux alive."""
    while True:
        try:
            if hasattr(asyncio, "to_thread"):
                await asyncio.to_thread(_watchdog_sync_cycle)
            else:
                loop = asyncio.get_running_loop()
                await loop.run_in_executor(None, _watchdog_sync_cycle)
        except Exception:
            pass
        await asyncio.sleep(45)

async def main():
    # Ignore SIGHUP and SIGPIPE so closing terminal or broken pipes do not terminate the daemon
    if hasattr(signal, "SIGHUP"):
        try:
            signal.signal(signal.SIGHUP, signal.SIG_IGN)
        except Exception:
            pass
    if hasattr(signal, "SIGPIPE"):
        try:
            signal.signal(signal.SIGPIPE, signal.SIG_IGN)
        except Exception:
            pass

    stop_event = asyncio.Event()
    loop = asyncio.get_running_loop()
    for stop_signal in (signal.SIGTERM, signal.SIGINT):
        try:
            loop.add_signal_handler(stop_signal, stop_event.set)
        except (NotImplementedError, AttributeError):
            pass

    # Acquire the listening socket before publishing service state. A duplicate
    # start must never overwrite or remove the running instance's PID file.
    async with websockets.serve(
        handle_connection, HOST, PORT, max_size=MAX_FRAME_BYTES,
        origins=[None], ping_interval=None, ping_timeout=None
    ):
        AGENT_DIR.mkdir(parents=True, exist_ok=True)
        PID_FILE.write_text(str(os.getpid()))
        watchdog_task = None
        try:
            ensure_wake_lock()
            update_termux_notification("AMC Bridge started • Port " + str(PORT))
            print(f"AMC Bridge listening on ws://{HOST}:{PORT}; PID: {os.getpid()}")
            print("Authentication required. Use 'amc token' to pair the app.")
            watchdog_task = asyncio.create_task(background_watchdog())
            await stop_event.wait()
        finally:
            if watchdog_task is not None:
                watchdog_task.cancel()
                with suppress(asyncio.CancelledError):
                    await watchdog_task
            for s in list(DETACHED_SESSIONS.values()):
                await s.stop()
            DETACHED_SESSIONS.clear()
            for job in list(JOBS.values()):
                with suppress(Exception):
                    await stop_job(job)
            remove_termux_notification()
            release_wake_lock()
            remove_owned_pid_file()


def remove_owned_pid_file():
    """Only remove service state published by this process."""
    try:
        if PID_FILE.read_text().strip() == str(os.getpid()):
            PID_FILE.unlink()
    except FileNotFoundError:
        pass


def cleanup_and_exit(signum, frame):
    remove_termux_notification()
    release_wake_lock()
    remove_owned_pid_file()
    sys.exit(0)

if __name__ == "__main__":
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        cleanup_and_exit(None, None)

