#!/usr/bin/env python3
"""A strict fake of the ESP32 / ESP32-C3 ROM serial bootloader, served over TCP.

Used to test PiDeck's Kotlin flasher without hardware. To check the fake itself is faithful,
flash it with Espressif's real esptool first:

    python3 tools/fake_esp_rom.py --chip esp32 --port 5555 --dump out.bin &
    esptool.py --port socket://127.0.0.1:5555 --before no_reset --after no_reset --no-stub \
        write_flash --flash_size 4MB 0x10000 app.bin

It validates parameter lengths, block sequence numbers, data checksums and the deflate stream,
and answers with an error (as the real ROM does) when anything is off.
"""
import argparse
import hashlib
import socket
import struct
import sys
import zlib

MAGIC = {"esp32": 0x00F01D83, "esp32c3": 0x1B31506F}
CHIP_ID = {"esp32": None, "esp32c3": 5}          # None: GET_SECURITY_INFO unsupported (ESP32 ROM)
EXTRA_ENC_PARAM = {"esp32": False, "esp32c3": True}
FLASH_SIZE = 4 * 1024 * 1024


def checksum(data, seed=0xEF):
    for b in data:
        seed ^= b
    return seed


class Rom:
    def __init__(self, chip, dump):
        self.chip, self.dump = chip, dump
        self.flash = bytearray(b"\xff" * FLASH_SIZE)
        self.defl = None
        self.log = []

    # ---------------------------------------------------------------- framing
    @staticmethod
    def slip(pkt):
        return b"\xc0" + pkt.replace(b"\xdb", b"\xdb\xdd").replace(b"\xc0", b"\xdb\xdc") + b"\xc0"

    def reply(self, op, val=0, data=b"", err=None):
        status = bytes([1, err, 0, 0]) if err is not None else b"\x00\x00\x00\x00"
        body = data + status
        return self.slip(struct.pack("<BBHI", 1, op, len(body), val) + body)

    # --------------------------------------------------------------- commands
    def handle(self, pkt):
        if len(pkt) < 8 or pkt[0] != 0:
            return b""
        _, op, size, chk = struct.unpack("<BBHI", pkt[:8])
        data = pkt[8:]
        if len(data) != size:
            return self.reply(op, err=0x05)
        self.log.append(op)
        bad = lambda code=0x05: self.reply(op, err=code)

        if op == 0x08:  # SYNC
            if data != b"\x07\x07\x12\x20" + b"\x55" * 32:
                return bad()
            return self.reply(op, 0x20120707) * 8
        if op == 0x0A:  # READ_REG
            if len(data) != 4:
                return bad()
            (addr,) = struct.unpack("<I", data)
            return self.reply(op, MAGIC[self.chip] if addr == 0x40001000 else 0)
        if op == 0x09:  # WRITE_REG
            return self.reply(op) if len(data) == 16 else bad()
        if op == 0x14:  # GET_SECURITY_INFO
            cid = CHIP_ID[self.chip]
            if cid is None:
                return bad()
            return self.reply(op, data=struct.pack("<IB7BII", 0, 0, *([0] * 7), cid, 1))
        if op == 0x0D:  # SPI_ATTACH (ROM form: 8 bytes)
            return self.reply(op) if len(data) == 8 else bad()
        if op == 0x0B:  # SPI_SET_PARAMS
            if len(data) != 24:
                return bad()
            fl_id, total, block, sector, page, mask = struct.unpack("<6I", data)
            ok = total in (1 << 20, 2 << 20, 4 << 20, 8 << 20, 16 << 20) and block == 65536 \
                and sector == 4096 and page == 256
            return self.reply(op) if ok else bad()
        if op == 0x0F:  # CHANGE_BAUDRATE (ROM: second arg 0)
            if len(data) != 8:
                return bad()
            return self.reply(op)
        if op == 0x10:  # FLASH_DEFL_BEGIN
            want = 20 if EXTRA_ENC_PARAM[self.chip] else 16
            if len(data) != want:
                print(f"[fake] DEFL_BEGIN wrong length {len(data)} (want {want})", file=sys.stderr)
                return bad()
            write_size, nblocks, bsize, offset = struct.unpack("<4I", data[:16])
            if bsize != 0x400 or write_size % bsize or offset % 0x1000 or offset + write_size > FLASH_SIZE:
                print(f"[fake] DEFL_BEGIN bad params {data[:16].hex()}", file=sys.stderr)
                return bad()
            self.flash[offset:offset + write_size] = b"\xff" * write_size   # ROM erases up front
            self.defl = {"obj": zlib.decompressobj(), "off": offset, "pos": 0, "size": write_size,
                         "seq": 0, "nblocks": nblocks}
            return self.reply(op)
        if op == 0x11:  # FLASH_DEFL_DATA
            d = self.defl
            if d is None or len(data) < 16:
                return bad()
            dlen, seq, z1, z2 = struct.unpack("<4I", data[:16])
            block = data[16:]
            if dlen != len(block) or seq != d["seq"] or z1 or z2 or seq >= d["nblocks"]:
                print(f"[fake] DEFL_DATA bad header len={dlen}/{len(block)} seq={seq}/{d['seq']}", file=sys.stderr)
                return bad()
            if chk != checksum(block):
                return bad(0x07)
            try:
                out = d["obj"].decompress(block)
            except zlib.error:
                return bad(0x0B)
            if d["pos"] + len(out) > d["size"]:
                return bad(0x0B)
            s = d["off"] + d["pos"]
            self.flash[s:s + len(out)] = out
            d["pos"] += len(out)
            d["seq"] += 1
            return self.reply(op)
        if op == 0x12:  # FLASH_DEFL_END
            return self.reply(op)
        if op == 0x13:  # SPI_FLASH_MD5 -> 32 hex chars from ROM
            if len(data) != 16:
                return bad()
            addr, sz, _, _ = struct.unpack("<4I", data)
            return self.reply(op, data=hashlib.md5(self.flash[addr:addr + sz]).hexdigest().encode())
        return bad()

    # ------------------------------------------------------------- serve once
    def serve(self, port):
        srv = socket.socket()
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind(("127.0.0.1", port))
        srv.listen(1)
        print(f"[fake] {self.chip} ROM listening on {port}", flush=True)
        conn, _ = srv.accept()
        # Boot log text before the first frame, like a real chip in download mode.
        conn.sendall(b"rst:0x1 (POWERON_RESET),boot:0x3 (DOWNLOAD_BOOT(UART0/UART1/SDIO_REI_REO_V2))\r\n"
                     b"waiting for download\r\n")
        buf, frame, esc, inframe = b"", bytearray(), False, False
        while True:
            chunk = conn.recv(65536)
            if not chunk:
                break
            for b in chunk:
                if b == 0xC0:
                    if inframe and frame:
                        resp = self.handle(bytes(frame))
                        if resp:
                            conn.sendall(resp)
                        frame = bytearray()
                        inframe = False
                    else:
                        inframe = True
                        frame = bytearray()
                elif inframe:
                    if esc:
                        frame.append({0xDC: 0xC0, 0xDD: 0xDB}[b]); esc = False
                    elif b == 0xDB:
                        esc = True
                    else:
                        frame.append(b)
        conn.close()
        if self.dump:
            open(self.dump, "wb").write(self.flash)
        print(f"[fake] done, ops seen: {sorted(set(self.log))}", flush=True)


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--chip", choices=list(MAGIC), default="esp32")
    ap.add_argument("--port", type=int, default=5555)
    ap.add_argument("--dump", help="write the final 4 MB flash contents here")
    a = ap.parse_args()
    Rom(a.chip, a.dump).serve(a.port)
