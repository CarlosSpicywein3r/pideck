#!/usr/bin/env python3
"""Pretends to be an ESP32 with ArduinoOTA, for the cases a healthy board can't show on demand.

Checked against Espressif's own uploader, e.g.
  python3 tools/fake_ota_board.py --port 3333 --mode md5 --password pw --out got.bin &
  python3 espota.py -i 127.0.0.1 -p 3333 -a pw -f sketch.bin

Modes: open (no password), md5 (login used before ESP32 core 3.3.1), reject (reports an error after
the transfer), silent (accepts but never connects back), drop (hangs up halfway),
lossy (ignores the first invitation and the first login).
"""
import argparse, hashlib, os, socket

ap = argparse.ArgumentParser()
ap.add_argument("--port", type=int, required=True)
ap.add_argument("--mode", default="open", choices=["open", "md5", "reject", "silent", "drop", "lossy"])
ap.add_argument("--password", default="")
ap.add_argument("--out")
a = ap.parse_args()

md5 = lambda s: hashlib.md5(s.encode()).hexdigest()
u = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
u.bind(("127.0.0.1", a.port))
print("ready", flush=True)
nonce, invite, lose = None, None, {"invite", "auth"} if a.mode == "lossy" else set()
while True:
    data, peer = u.recvfrom(512)
    f = data.decode().split()
    if nonce is None:
        if f[0] != "0":
            continue
        if "invite" in lose:
            lose.discard("invite")
            continue
        invite = (int(f[1]), int(f[2]), f[3])
        if a.password:
            nonce = md5(os.urandom(8).hex())
            u.sendto(f"AUTH {nonce}".encode(), peer)
            continue
        u.sendto(b"OK", peer)
    else:
        n, nonce = nonce, None                 # like the real library: anything ends the wait
        if f[0] != "200" or len(f) < 3 or len(f[1]) != 32:
            continue
        if "auth" in lose:
            lose.discard("auth")
            continue
        if f[2] != md5(f"{md5(a.password)}:{n}:{f[1]}"):
            u.sendto(b"Authentication Failed", peer)
            continue
        u.sendto(b"OK", peer)
    if a.mode == "silent":
        continue
    port, size, digest = invite
    c = socket.create_connection((peer[0], port), 5)
    got = b""
    while len(got) < size:
        chunk = c.recv(1460)
        if not chunk:
            break
        got += chunk
        c.sendall(str(len(chunk)).encode())    # counts run together, as on the real board
        if a.mode == "drop" and len(got) > size // 2:
            c.close()
            break
    else:
        good = hashlib.md5(got).hexdigest() == digest
        if a.mode == "reject":
            c.sendall(b"Could Not Activate The Firmware\r\n")
        else:
            c.sendall(b"OK" if good else b"MD5 Check Failed\r\n")
            if good and a.out:
                open(a.out, "wb").write(got)
        c.close()
