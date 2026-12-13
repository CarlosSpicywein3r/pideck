#!/usr/bin/env python3
"""PiDeck agent: a small HTTP/WebSocket API the PiDeck tablet app talks to.

Endpoints (all need the header  X-PiDeck-Token: <token>  or ?token=<token> on the WebSocket):
  GET  /api/ping                 -> {"ok": true, "version": ...}   (no token needed)
  GET  /api/status               -> system stats
  GET  /api/gpio                 -> configured pins and their state
  POST /api/gpio/{name}          -> body {"value": 0|1}  (outputs only)
  GET  /api/actions              -> whitelisted actions from config
  POST /api/actions/{id}         -> run an action, returns exit code + output
  WS   /ws                       -> pushes {"status":..., "gpio":...} every couple of seconds
  /api/arduino/...               -> Arduino build server, see arduino_build.py

Config lives in /etc/pideck/config.yaml (override with PIDECK_CONFIG).
"""
from __future__ import annotations

import asyncio
import os
import secrets
import socket
import subprocess
import time
from pathlib import Path

import psutil
import yaml
from fastapi import Depends, FastAPI, Header, HTTPException, Query, WebSocket, WebSocketDisconnect
from pydantic import BaseModel

VERSION = "0.3.0"
CONFIG_PATH = Path(os.environ.get("PIDECK_CONFIG", "/etc/pideck/config.yaml"))


def load_config() -> dict:
    if not CONFIG_PATH.exists():
        raise SystemExit(f"Config not found: {CONFIG_PATH} (run install.sh first)")
    cfg = yaml.safe_load(CONFIG_PATH.read_text()) or {}
    if not cfg.get("token"):
        raise SystemExit("Config has no 'token' - refusing to start without auth")
    cfg.setdefault("port", 8765)
    cfg.setdefault("push_interval", 2.0)
    cfg.setdefault("gpio", [])
    cfg.setdefault("actions", [])
    return cfg


CFG = load_config()

# ---------------------------------------------------------------- GPIO ----
class Gpio:
    """Wraps gpiozero. If gpiozero/lgpio aren't usable (e.g. not on a Pi), GPIO is disabled
    rather than crashing the agent - unless PIDECK_MOCK_GPIO=1, which uses fake pins for testing."""

    def __init__(self, pins: list[dict]):
        self.devices: dict[str, object] = {}
        self.meta: dict[str, dict] = {}
        self.error: str | None = None
        try:
            if os.environ.get("PIDECK_MOCK_GPIO") == "1":
                from gpiozero import Device
                from gpiozero.pins.mock import MockFactory
                Device.pin_factory = MockFactory()
            from gpiozero import DigitalInputDevice, DigitalOutputDevice
        except Exception as e:  # noqa: BLE001
            self.error = f"GPIO unavailable: {e}"
            return
        for p in pins:
            name, pin, mode = str(p["name"]), int(p["pin"]), p.get("mode", "out")
            try:
                if mode == "out":
                    dev = DigitalOutputDevice(pin, active_high=p.get("active_high", True),
                                              initial_value=bool(p.get("initial", 0)))
                else:
                    dev = DigitalInputDevice(pin, pull_up=p.get("pull_up", True))
                self.devices[name] = dev
                self.meta[name] = {"name": name, "pin": pin, "mode": mode}
            except Exception as e:  # noqa: BLE001
                self.error = f"Pin {name} (GPIO{pin}): {e}"

    def state(self) -> list[dict]:
        return [{**self.meta[n], "value": int(d.value)} for n, d in self.devices.items()]

    def set(self, name: str, value: int) -> dict:
        dev = self.devices.get(name)
        if dev is None:
            raise HTTPException(404, f"No pin named {name}")
        if self.meta[name]["mode"] != "out":
            raise HTTPException(400, f"{name} is an input")
        dev.on() if value else dev.off()
        return {**self.meta[name], "value": int(dev.value)}


GPIO = Gpio(CFG["gpio"])

# --------------------------------------------------------------- stats ----
def cpu_temp() -> float | None:
    try:
        return round(int(Path("/sys/class/thermal/thermal_zone0/temp").read_text()) / 1000, 1)
    except Exception:  # noqa: BLE001
        return None


def local_ip() -> str:
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("10.255.255.255", 1))  # no packets sent; just picks the outbound interface
        return s.getsockname()[0]
    except Exception:  # noqa: BLE001
        return "127.0.0.1"
    finally:
        s.close()


def status() -> dict:
    vm, du = psutil.virtual_memory(), psutil.disk_usage("/")
    return {
        "hostname": socket.gethostname(),
        "ip": local_ip(),
        "uptime_s": int(time.time() - psutil.boot_time()),
        "cpu_percent": psutil.cpu_percent(interval=None),
        "cpu_temp_c": cpu_temp(),
        "load": [round(x, 2) for x in os.getloadavg()],
        "mem_used_mb": vm.used // 2**20,
        "mem_total_mb": vm.total // 2**20,
        "disk_used_gb": round(du.used / 2**30, 1),
        "disk_total_gb": round(du.total / 2**30, 1),
    }


# ----------------------------------------------------------------- API ----
app = FastAPI(title="PiDeck agent", version=VERSION)


def check_token(x_pideck_token: str = Header(default="")) -> None:
    if not secrets.compare_digest(x_pideck_token, CFG["token"]):
        raise HTTPException(401, "Bad or missing X-PiDeck-Token")


# Arduino build server (sketches, compile, libraries, uploads) - see arduino_build.py
import sys as _sys
_sys.path.insert(0, str(Path(__file__).resolve().parent))
from arduino_build import make_router  # noqa: E402

app.include_router(make_router(CFG, check_token))


@app.get("/api/ping")
def ping():
    return {"ok": True, "version": VERSION, "hostname": socket.gethostname()}


@app.get("/api/status", dependencies=[Depends(check_token)])
def get_status():
    return status()


@app.get("/api/gpio", dependencies=[Depends(check_token)])
def get_gpio():
    return {"pins": GPIO.state(), "error": GPIO.error}


class GpioWrite(BaseModel):
    value: int


@app.post("/api/gpio/{name}", dependencies=[Depends(check_token)])
def set_gpio(name: str, body: GpioWrite):
    return GPIO.set(name, body.value)


def _public_action(a: dict) -> dict:
    return {"id": a["id"], "label": a.get("label", a["id"]), "confirm": bool(a.get("confirm", False))}


@app.get("/api/actions", dependencies=[Depends(check_token)])
def get_actions():
    return {"actions": [_public_action(a) for a in CFG["actions"]]}


@app.post("/api/actions/{action_id}", dependencies=[Depends(check_token)])
async def run_action(action_id: str):
    action = next((a for a in CFG["actions"] if a["id"] == action_id), None)
    if action is None:
        raise HTTPException(404, f"No action {action_id}")
    timeout = float(action.get("timeout", 60))

    def _run():
        # Commands come only from the root-owned config file, never from the client.
        return subprocess.run(action["command"], shell=True, capture_output=True,
                              text=True, timeout=timeout)

    try:
        res = await asyncio.to_thread(_run)
    except subprocess.TimeoutExpired:
        return {"id": action_id, "exit_code": -1, "output": f"Timed out after {timeout:.0f}s"}
    out = (res.stdout + res.stderr)[-8000:]
    return {"id": action_id, "exit_code": res.returncode, "output": out}


@app.websocket("/ws")
async def ws(websocket: WebSocket, token: str = Query(default="")):
    if not secrets.compare_digest(token, CFG["token"]):
        await websocket.close(code=4401)
        return
    await websocket.accept()
    try:
        while True:
            await websocket.send_json({"status": status(), "gpio": GPIO.state()})
            await asyncio.sleep(float(CFG["push_interval"]))
    except (WebSocketDisconnect, RuntimeError):
        pass


if __name__ == "__main__":
    import uvicorn
    psutil.cpu_percent(interval=None)  # prime the CPU counter
    uvicorn.run(app, host=CFG.get("host", "0.0.0.0"), port=int(CFG["port"]), log_level="info")
