"""Arduino build server for the PiDeck agent: sketches, arduino-cli builds, libraries, uploads.

Everything the tablet sends (sketch names, file names, board FQBNs, library names, ports) is
validated against strict patterns, and arduino-cli is always run with an argument list, never
through a shell.
"""
from __future__ import annotations

import asyncio
import itertools
import json
import os
import re
import shutil
import subprocess
import time
from pathlib import Path

import yaml
from fastapi import APIRouter, Depends, HTTPException
from fastapi.responses import FileResponse
from pydantic import BaseModel

SKETCH_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.-]{0,62}$")
FILE_RE = re.compile(r"^[A-Za-z0-9_][A-Za-z0-9_.-]{0,62}\.(ino|h|hpp|c|cpp|S|txt|csv|md)$")
FQBN_RE = re.compile(r"^[A-Za-z0-9_.-]+:[A-Za-z0-9_.-]+:[A-Za-z0-9_.-]+(:[A-Za-z0-9_=.,-]+)?$")
LIB_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9 _.+\-]{0,80}(@[0-9A-Za-z.\-]+)?$")
PORT_RE = re.compile(r"^/dev/(tty(USB|ACM)[0-9]+|serial/by-id/[A-Za-z0-9_.:\-]+)$")
MAX_FILE = 512 * 1024
ESP32_INDEX = "https://espressif.github.io/arduino-esp32/package_esp32_index.json"

TEMPLATE = """// {name} - created with PiDeck
// Open the ESP32 USB serial monitor at 115200 baud to see the output.

void setup() {{
  Serial.begin(115200);
  delay(500);
  Serial.println("Hello from PiDeck!");
}}

void loop() {{
  Serial.printf("Uptime: %lu s\\n", millis() / 1000);
  delay(2000);
}}
"""


class Job:
    """A long-running arduino-cli task whose output the tablet polls."""
    _ids = itertools.count(1)

    def __init__(self, kind: str, title: str):
        self.id = next(self._ids)
        self.kind, self.title = kind, title
        self.state = "running"
        self.lines: list[str] = []
        self.started = time.time()
        self.finished: float | None = None
        self.result: dict = {}

    def log(self, line: str):
        self.lines.append(line.rstrip("\r\n"))
        if len(self.lines) > 5000:
            del self.lines[:1000]


class SketchFiles(BaseModel):
    files: list[dict] = []
    fqbn: str | None = None


class NewSketch(BaseModel):
    name: str


class BuildReq(BaseModel):
    sketch: str
    fqbn: str | None = None


class UploadReq(BaseModel):
    build_id: int
    port: str


class LibReq(BaseModel):
    name: str


def make_router(cfg: dict, check_token) -> APIRouter:
    acfg = cfg.get("arduino") or {}
    cli = acfg.get("cli", "arduino-cli")
    sketches = Path(os.path.expanduser(acfg.get("sketches_dir", "~/pideck-sketches")))
    builds = Path(os.path.expanduser(acfg.get("builds_dir", "~/.cache/pideck/builds")))
    jobs_n = int(acfg.get("jobs", 0))
    keep_builds = int(acfg.get("keep_builds", 5))

    jobs: dict[int, Job] = {}
    lock = asyncio.Lock()
    boards_cache: list[dict] | None = None

    router = APIRouter(prefix="/api/arduino", dependencies=[Depends(check_token)])

    # ------------------------------------------------------------ helpers
    def cli_path() -> str | None:
        return shutil.which(os.path.expanduser(cli))

    def cli_env() -> dict:
        env = dict(os.environ)
        env.setdefault("ARDUINO_BOARD_MANAGER_ADDITIONAL_URLS", ESP32_INDEX)
        return env

    def run_json(*args: str, timeout: float = 60) -> dict:
        exe = cli_path()
        if not exe:
            raise HTTPException(503, "arduino-cli is not installed - run install-arduino.sh on the Pi")
        r = subprocess.run([exe, *args, "--format", "json"], capture_output=True, text=True,
                           timeout=timeout, env=cli_env())
        if r.returncode != 0:
            raise HTTPException(500, (r.stderr or r.stdout).strip()[-2000:])
        return json.loads(r.stdout or "{}")

    def sketch_dir(name: str) -> Path:
        if not SKETCH_RE.match(name) or ".." in name:
            raise HTTPException(400, "Sketch names: letters, numbers, _ . - (max 63), starting with a letter or number")
        return sketches / name

    def existing_sketch(name: str) -> Path:
        d = sketch_dir(name)
        if not (d / f"{name}.ino").exists():
            raise HTTPException(404, f"No sketch named {name}")
        return d

    def sketch_fqbn(d: Path) -> str | None:
        y = d / "sketch.yaml"
        if y.exists():
            try:
                return (yaml.safe_load(y.read_text()) or {}).get("default_fqbn")
            except yaml.YAMLError:
                return None
        return None

    def set_sketch_fqbn(d: Path, fqbn: str):
        if not FQBN_RE.match(fqbn):
            raise HTTPException(400, f"Bad board id: {fqbn}")
        y = d / "sketch.yaml"
        data = {}
        if y.exists():
            try:
                data = yaml.safe_load(y.read_text()) or {}
            except yaml.YAMLError:
                data = {}
        data["default_fqbn"] = fqbn
        y.write_text(yaml.safe_dump(data, sort_keys=False))

    def busy_check():
        if lock.locked():
            running = next((j for j in jobs.values() if j.state == "running"), None)
            raise HTTPException(409, f"Busy: {running.title if running else 'another job'} is still running")

    def start_job(kind: str, title: str, coro_factory) -> dict:
        # Must be called from an async endpoint (needs the running event loop).
        busy_check()
        job = Job(kind, title)
        jobs[job.id] = job
        for old in sorted(jobs)[:-20]:
            jobs.pop(old, None)

        async def runner():
            async with lock:
                try:
                    ok = await coro_factory(job)
                    job.state = "success" if ok else "failed"
                except Exception as e:  # noqa: BLE001
                    job.log(f"[agent] {type(e).__name__}: {e}")
                    job.state = "failed"
                finally:
                    job.finished = time.time()
                    job.log(f"[agent] {job.state} in {job.finished - job.started:.1f}s")

        job.task = asyncio.get_running_loop().create_task(runner())  # keep a reference
        return {"id": job.id}

    async def stream(job: Job, *args: str, cwd: Path | None = None) -> int:
        exe = cli_path()
        if not exe:
            job.log("arduino-cli is not installed - run install-arduino.sh on the Pi")
            return 127
        job.log("$ arduino-cli " + " ".join(args))
        proc = await asyncio.create_subprocess_exec(
            exe, *args, cwd=cwd, env=cli_env(),
            stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.STDOUT)
        assert proc.stdout
        async for raw in proc.stdout:
            job.log(raw.decode(errors="replace"))
        return await proc.wait()

    def job_view(job: Job, since: int) -> dict:
        since = max(0, min(since, len(job.lines)))
        return {"id": job.id, "kind": job.kind, "title": job.title, "state": job.state,
                "lines": job.lines[since:], "next": len(job.lines), "result": job.result}

    # ------------------------------------------------------------ status, boards
    @router.get("/status")
    def status():
        exe = cli_path()
        if not exe:
            return {"available": False, "error": "arduino-cli not found - run install-arduino.sh on the Pi"}
        version = run_json("version").get("VersionString", "?")
        cores = [{"id": p.get("id"), "version": p.get("installed_version")}
                 for p in run_json("core", "list").get("platforms", [])]
        busy = next((j.title for j in jobs.values() if j.state == "running"), None)
        return {"available": True, "version": version, "cores": cores, "busy": busy}

    @router.get("/boards")
    def boards(q: str = ""):
        nonlocal boards_cache
        if boards_cache is None:
            data = run_json("board", "listall", timeout=120)
            boards_cache = sorted(({"name": b["name"], "fqbn": b["fqbn"]} for b in data.get("boards", [])
                                   if b.get("fqbn")), key=lambda b: b["name"].lower())
        ql = q.lower().strip()
        out = [b for b in boards_cache if not ql or ql in b["name"].lower() or ql in b["fqbn"].lower()]
        return {"boards": out[:300], "total": len(out)}

    @router.post("/core/install")
    async def core_install():
        nonlocal boards_cache
        boards_cache = None

        async def work(job: Job):
            if await stream(job, "core", "update-index") != 0:
                return False
            return await stream(job, "core", "install", "esp32:esp32") == 0
        return start_job("core", "Install/update ESP32 core", work)

    # ------------------------------------------------------------ sketches
    @router.get("/sketches")
    def list_sketches():
        sketches.mkdir(parents=True, exist_ok=True)
        out = []
        for d in sorted(sketches.iterdir(), key=lambda p: p.name.lower()):
            if d.is_dir() and (d / f"{d.name}.ino").exists():
                out.append({"name": d.name, "fqbn": sketch_fqbn(d),
                            "modified": int(max(f.stat().st_mtime for f in d.iterdir()))})
        return {"sketches": out}

    @router.post("/sketches")
    def new_sketch(body: NewSketch):
        d = sketch_dir(body.name)
        if d.exists():
            raise HTTPException(409, f"{body.name} already exists")
        d.mkdir(parents=True)
        (d / f"{body.name}.ino").write_text(TEMPLATE.format(name=body.name))
        return {"name": body.name}

    @router.get("/sketches/{name}")
    def get_sketch(name: str):
        d = existing_sketch(name)
        files = []
        main = f"{name}.ino"
        for f in sorted(d.iterdir(), key=lambda p: (p.name != main, p.name.lower())):
            if f.is_file() and FILE_RE.match(f.name) and f.stat().st_size <= MAX_FILE:
                files.append({"name": f.name, "content": f.read_text(errors="replace")})
        return {"name": name, "fqbn": sketch_fqbn(d), "files": files}

    @router.put("/sketches/{name}")
    def save_sketch(name: str, body: SketchFiles):
        d = existing_sketch(name)
        for f in body.files:
            fname, content = str(f.get("name", "")), str(f.get("content", ""))
            if not FILE_RE.match(fname):
                raise HTTPException(400, f"Bad file name: {fname}")
            if len(content.encode()) > MAX_FILE:
                raise HTTPException(400, f"{fname} is larger than 512 KB")
        for f in body.files:
            (d / f["name"]).write_text(f["content"])
        if body.fqbn:
            set_sketch_fqbn(d, body.fqbn)
        return {"saved": [f["name"] for f in body.files], "fqbn": sketch_fqbn(d)}

    # ------------------------------------------------------------ builds
    def flash_plan(out: Path, props: dict) -> dict:
        """Which files to flash where, from the build output and the board's build properties."""
        bins = {p.name: p for p in out.glob("*.bin")}
        app = next((n for n in bins if n.endswith(".ino.bin")), None)
        merged = next((n for n in bins if n.endswith(".merged.bin")), None)
        boot = next((n for n in bins if n.endswith(".bootloader.bin")), None)
        parts = next((n for n in bins if n.endswith(".partitions.bin")), None)
        bl_addr = int(props.get("build.bootloader_addr", "0x1000"), 16)
        plan_full = []
        if merged:
            plan_full = [{"name": merged, "offset": 0}]
        elif boot and parts and app:
            plan_full = [{"name": boot, "offset": bl_addr}, {"name": parts, "offset": 0x8000}]
            if "boot_app0.bin" in bins:
                plan_full.append({"name": "boot_app0.bin", "offset": 0xE000})
            plan_full.append({"name": app, "offset": 0x10000})
        sizes = {n: p.stat().st_size for n, p in bins.items()}
        add = lambda plan: [{**i, "size": sizes[i["name"]]} for i in plan]
        return {"chip": props.get("build.mcu"), "full": add(plan_full),
                "app": add([{"name": app, "offset": 0x10000}] if app else [])}

    @router.post("/builds")
    async def build(body: BuildReq):
        d = existing_sketch(body.sketch)
        if body.fqbn:
            set_sketch_fqbn(d, body.fqbn)
        fqbn = sketch_fqbn(d)
        if not fqbn:
            raise HTTPException(400, "Pick a board for this sketch first")
        busy_check()

        async def work(job: Job):
            out = builds / f"job-{job.id}"
            cache = builds / "cache" / re.sub(r"[^A-Za-z0-9_.-]", "_", f"{body.sketch}-{fqbn}")
            out.mkdir(parents=True, exist_ok=True)
            cache.mkdir(parents=True, exist_ok=True)
            args = ["compile", "--fqbn", fqbn, "--build-path", str(cache), "--output-dir", str(out),
                    "--warnings", "default"]
            if jobs_n:
                args += ["--jobs", str(jobs_n)]
            if await stream(job, *args, str(d)) != 0:
                return False
            props_raw = await asyncio.to_thread(
                subprocess.run, [cli_path(), "compile", "--fqbn", fqbn, "--show-properties", str(d)],
                capture_output=True, text=True, env=cli_env())
            props = dict(l.split("=", 1) for l in props_raw.stdout.splitlines() if "=" in l)
            boot_app0 = Path(props.get("runtime.platform.path", "/nonexistent")) / "tools/partitions/boot_app0.bin"
            if boot_app0.exists() and not any(out.glob("*.merged.bin")):
                shutil.copy(boot_app0, out / "boot_app0.bin")
            job.result = {"build_id": job.id, "sketch": body.sketch, "fqbn": fqbn, **flash_plan(out, props)}
            # Prune old build outputs (the incremental cache is kept).
            olds = sorted((p for p in builds.glob("job-*") if p.is_dir()), key=lambda p: p.stat().st_mtime)
            for p in olds[:-keep_builds]:
                shutil.rmtree(p, ignore_errors=True)
            return True
        return start_job("build", f"Build {body.sketch} for {fqbn}", work)

    @router.get("/jobs/{job_id}")
    def get_job(job_id: int, since: int = 0):
        job = jobs.get(job_id)
        if job is None:
            raise HTTPException(404, "No such job (the agent may have restarted)")
        return job_view(job, since)

    @router.get("/builds/{build_id}/files/{fname}")
    def build_file(build_id: int, fname: str):
        if not re.match(r"^[A-Za-z0-9_.-]+\.bin$", fname):
            raise HTTPException(400, "Bad file name")
        p = builds / f"job-{build_id}" / fname
        if not p.is_file():
            raise HTTPException(404, "Build output not found (old builds are pruned)")
        return FileResponse(p, media_type="application/octet-stream", filename=fname)

    # ------------------------------------------------------------ upload via the Pi's USB
    @router.get("/ports")
    def ports():
        data = run_json("board", "list", timeout=30)
        out = []
        for e in data.get("detected_ports", []):
            p = e.get("port", {})
            if p.get("protocol") == "serial" and PORT_RE.match(p.get("address", "")):
                props = p.get("properties", {})
                out.append({"address": p["address"], "label": p.get("protocol_label", ""),
                            "vid": props.get("vid"), "pid": props.get("pid")})
        return {"ports": out}

    @router.post("/uploads")
    async def upload(body: UploadReq):
        if not PORT_RE.match(body.port):
            raise HTTPException(400, "Bad port")
        src = jobs.get(body.build_id)
        out = builds / f"job-{body.build_id}"
        if src is None or src.state != "success" or not out.is_dir():
            raise HTTPException(404, "Build not found - build again")
        sketch, fqbn = src.result["sketch"], src.result["fqbn"]
        d = existing_sketch(sketch)

        async def work(job: Job):
            return await stream(job, "upload", "-p", body.port, "--fqbn", fqbn, "--input-dir", str(out), str(d)) == 0
        return start_job("upload", f"Upload {sketch} to {body.port}", work)

    # ------------------------------------------------------------ libraries
    @router.get("/libraries")
    def libraries():
        data = run_json("lib", "list")
        libs = [{"name": l["library"]["name"], "version": l["library"].get("version")}
                for l in data.get("installed_libraries", []) if "library" in l]
        return {"libraries": sorted(libs, key=lambda l: l["name"].lower())}

    @router.post("/libraries")
    async def install_library(body: LibReq):
        if not LIB_RE.match(body.name):
            raise HTTPException(400, "Bad library name")

        async def work(job: Job):
            return await stream(job, "lib", "install", body.name) == 0
        return start_job("library", f"Install library {body.name}", work)

    return router
