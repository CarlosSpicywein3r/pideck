#!/usr/bin/env python3
"""Creates the network link 'pdtap0' (10.77.0.1/24) that lets OtaQemuTest check board discovery with
real multicast. Needs root. Remove it with: sudo ip link del pdtap0"""
import fcntl, socket, struct

NAME = b"pdtap0"
tun = open("/dev/net/tun", "r+b", buffering=0)
fcntl.ioctl(tun, 0x400454CA, struct.pack("16sH22x", NAME, 0x0002 | 0x1000))   # TUNSETIFF: TAP, no header
fcntl.ioctl(tun, 0x400454CB, 1)                                               # TUNSETPERSIST
s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
addr = lambda ip: struct.pack("16sHH4s8x", NAME, socket.AF_INET, 0, socket.inet_aton(ip))
fcntl.ioctl(s, 0x8916, addr("10.77.0.1"))                                     # address
fcntl.ioctl(s, 0x891C, addr("255.255.255.0"))                                 # netmask
fcntl.ioctl(s, 0x8914, struct.pack("16sH14x", NAME, 0x1 | 0x2 | 0x40 | 0x1000))   # up, broadcast, running, multicast
print("pdtap0 is up")
