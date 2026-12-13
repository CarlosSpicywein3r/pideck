#!/usr/bin/env python3
"""Smoke test for the PiDeck agent's Arduino build server.

    python3 tools/smoke_arduino_api.py http://<pi>:8765 <token> [fqbn ...]

Creates a sketch called PiDeckSmoke, builds it for each FQBN (default: ESP32 and ESP32-C3),
downloads the flash files, and checks the input validation. Prints the flash plans.
"""
import json
import sys
import time
import urllib.error
import urllib.request

BASE, TOKEN = sys.argv[1].rstrip("/"), sys.argv[2]
FQBNS = sys.argv[3:] or ["esp32:esp32:esp32", "esp32:esp32:esp32c3"]
SKETCH = "PiDeckSmoke"


def call(method, path, body=None, raw=False, expect=200):
    req = urllib.request.Request(BASE + path, method=method,
                                 data=json.dumps(body).encode() if body is not None else None,
                                 headers={"X-PiDeck-Token": TOKEN, "Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            code, data = r.status, r.read()
    except urllib.error.HTTPError as e:
        code, data = e.code, e.read()
    assert code == expect, f"{method} {path}: HTTP {code} (wanted {expect}): {data[:300]!r}"
    return data if raw else json.loads(data or b"{}")


def wait_job(job_id):
    since = 0
    while True:
        j = call("GET", f"/api/arduino/jobs/{job_id}?since={since}")
        for line in j["lines"]:
            if "Sketch uses" in line or "Global variables" in line or line.startswith("[agent]") or "rror" in line:
                print("   ", line)
        since = j["next"]
        if j["state"] != "running":
            return j
        time.sleep(1)


st = call("GET", "/api/arduino/status")
print("status:", st)
assert st["available"], "arduino-cli missing"
b = call("GET", "/api/arduino/boards?q=esp32c3")
print(f"boards matching 'esp32c3': {b['total']}, e.g. {b['boards'][:2]}")

names = [s["name"] for s in call("GET", "/api/arduino/sketches")["sketches"]]
if SKETCH not in names:
    call("POST", "/api/arduino/sketches", {"name": SKETCH})
call("POST", "/api/arduino/sketches", {"name": SKETCH}, expect=409)
sk = call("GET", f"/api/arduino/sketches/{SKETCH}")
assert sk["files"][0]["name"] == f"{SKETCH}.ino"

# Input validation
call("POST", "/api/arduino/sketches", {"name": "../evil"}, expect=400)
call("GET", "/api/arduino/sketches/..%2F..%2Fetc", expect=404)
call("PUT", f"/api/arduino/sketches/{SKETCH}", {"files": [{"name": "../x.ino", "content": ""}]}, expect=400)
call("PUT", f"/api/arduino/sketches/{SKETCH}", {"files": [], "fqbn": "esp32:esp32:esp32 --foo"}, expect=400)
call("POST", "/api/arduino/libraries", {"name": "x; rm -rf /"}, expect=400)
call("POST", "/api/arduino/uploads", {"build_id": 1, "port": "/etc/passwd"}, expect=400)
call("GET", "/api/arduino/builds/1/files/..%2Fx.bin", expect=404)
print("validation: ok")

# A helper file in a second tab, used by the main sketch
call("PUT", f"/api/arduino/sketches/{SKETCH}", {"files": [
    {"name": "greeting.h", "content": '#pragma once\n#define GREETING "Hello from PiDeck!"\n'},
    {"name": f"{SKETCH}.ino", "content": sk["files"][0]["content"].replace(
        '"Hello from PiDeck!"', 'GREETING').replace("void setup()", '#include "greeting.h"\n\nvoid setup()', 1)},
]})

results = {}
for fqbn in FQBNS:
    call("PUT", f"/api/arduino/sketches/{SKETCH}", {"files": [], "fqbn": fqbn})
    t = time.time()
    job = call("POST", "/api/arduino/builds", {"sketch": SKETCH})
    call("POST", "/api/arduino/builds", {"sketch": SKETCH}, expect=409)   # one job at a time
    j = wait_job(job["id"])
    assert j["state"] == "success", f"build failed for {fqbn}"
    r = j["result"]
    print(f"{fqbn}: built in {time.time() - t:.0f}s, chip={r['chip']}")
    print("   full:", [(i["name"], hex(i["offset"]), i["size"]) for i in r["full"]])
    print("   app: ", [(i["name"], hex(i["offset"]), i["size"]) for i in r["app"]])
    for item in r["full"] + r["app"]:
        data = call("GET", f"/api/arduino/builds/{r['build_id']}/files/{item['name']}", raw=True)
        assert len(data) == item["size"]
    results[fqbn] = r

print("libraries:", call("GET", "/api/arduino/libraries")["libraries"][:5])
print("ports:", call("GET", "/api/arduino/ports")["ports"])
print("SMOKE TEST PASSED")
json.dump(results, open("/tmp/pideck_smoke_results.json", "w"), indent=1)
