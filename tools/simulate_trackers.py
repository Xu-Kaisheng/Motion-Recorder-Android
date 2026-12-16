"""模拟 TCP 版 ESP 追踪器，以 50 Hz 同时测试原始 IMU 和 SlimeVR 姿态。

先用 --known-devices 显示模拟 MAC，在测试配置中合并 knownDevices 或通过 App 配对。
保留原配置，测试后恢复。脚本不会修改配置或创建端口转发。先在 App 中开始录制。

局域网
    python tools/simulate_trackers.py --host 192.168.1.123 --duration 30 --devices 10

USB 调试（默认通过 ANDROID_SERIAL 或 adb 自选手机）
    adb forward --no-rebind tcp:16970 tcp:6970
    python tools/simulate_trackers.py --adb --port 16970 --duration 30
    adb forward --remove tcp:16970

USB 模式在手机端通过 toybox nc 发 UDP 发现包，在电脑端连接已转发的 TCP 端口。
10 台、30 秒应各生成 15000 条原始 IMU、旋转与线加速度记录。以导出结果核对，
脚本统计的是发送数量。模拟器不覆盖无线干扰、设备时钟误差和真实热点容量。
"""

import argparse
import base64
import json
import math
import select
import socket
import struct
import subprocess
import sys
import time
from contextlib import ExitStack


RATE = 50
DISCOVERY = struct.pack(">IQ7I", 3, 0, 2, 13, 1, 0, 0, 0, 22)
ACK = b"\x03Hey OVR =D 5"
# 头、胸、髋、双侧大腿、小腿、脚、腰。其余模拟器只验证数据采集。
POSITIONS = (1, 4, 6, 7, 8, 9, 10, 11, 12, 5)


def mac(index):
    return bytes((2, 0x48, 0x47, 0x53, 0, index + 1))


def short_string(text):
    return bytes((len(text),)) + text


def frame(packet):
    return struct.pack(">H", len(packet)) + packet


def discover(args):
    if args.adb:
        # 保持标准输入短暂开启，等 nc 收到握手回复。只传程序生成的数据与校验后的端口。
        payload = base64.b64encode(DISCOVERY).decode("ascii")
        cmd = (f"(echo {payload} | toybox base64 -d; sleep 1) | "
               f"toybox timeout 2 toybox nc -u 127.0.0.1 {args.udp_port}")
        adb = [args.adb_path]
        if args.serial:
            adb.extend(["-s", args.serial])
        result = subprocess.run(adb + ["exec-out", cmd], capture_output=True, timeout=6)
        reply = result.stdout
        if not reply.startswith(ACK):
            detail = (result.stderr + reply)[:300].decode(errors="replace")
            raise RuntimeError(f"手机 UDP 发现失败，请检查 App 和 toybox nc -u。{detail}")
    else:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as udp:
            udp.settimeout(2)
            udp.connect((args.host, args.udp_port))
            udp.send(DISCOVERY)
            if not udp.recv(128).startswith(ACK):
                raise RuntimeError("未收到 SlimeVR 握手回复")


class Tracker:
    def __init__(self, index, sock):
        self.index = index
        self.sock = sock
        self.seq = 0
        self.buffer = bytearray()
        self.acknowledged = False
        self.heartbeats = 0
        self.mac = mac(index).hex(":").upper()

    def packet(self, kind, data=b""):
        self.seq += 1
        return frame(struct.pack(">IQ", kind, self.seq) + data)

    def connect(self):
        self.sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        hello = DISCOVERY + short_string(b"Motion-Sim") + mac(self.index) + b"\0"
        hello += b"".join(map(short_string, (b"Motion", b"", b"Sim", b"", b"", b"Unknown")))
        position = POSITIONS[self.index] if self.index < len(POSITIONS) else 0
        sensor = struct.pack(">BBBHBBBff", 0, 1, 13, 0, 1, position, 0, RATE, RATE)
        self.sock.sendall(frame(hello) + self.packet(15, sensor) + self.packet(22, b"\0"))

    def receive(self):
        chunk = self.sock.recv(4096)
        if not chunk:
            raise RuntimeError(f"{self.mac} 被断开，请检查 App 配对和转发端口")
        self.buffer.extend(chunk)
        while len(self.buffer) >= 2:
            length = struct.unpack_from(">H", self.buffer)[0]
            if not 4 <= length <= 1472:
                raise RuntimeError(f"{self.mac} 回复长度异常 {length}")
            if len(self.buffer) < length + 2:
                break
            data = self.buffer[2:length + 2]
            del self.buffer[:length + 2]
            kind = struct.unpack_from(">I", data)[0]
            if kind == 15 and data[4:6] == b"\0\x01":
                self.acknowledged = True
            elif kind == 1:
                self.heartbeats += 1
                self.sock.sendall(self.packet(0))
            elif kind == 10:
                self.sock.sendall(frame(data))

    def sample(self, n, timestamp_us):
        phase = 2 * math.pi * n / RATE + self.index * 0.47
        x, y = math.sin(phase), math.cos(phase)
        raw = struct.pack(">BBBQiiiBiiiBiiiB", 1, 0, 1, timestamp_us,
                          round(800 * y), -80, self.index, 255,
                          round(2000 * x), 50, 16384, 255, 0, 0, 0, 255)
        angle = math.pi / 4 + 0.25 * x
        rotation = struct.pack(">IBB4fB", 17, 0, 1, math.sin(angle), 0, 0, math.cos(angle), 255)
        accel = struct.pack(">I3fB", 4, x, y, 0.0, 0)
        self.sock.sendall(self.packet(105, raw) + self.packet(100, frame(rotation) + frame(accel)))


def drain(trackers, deadline):
    while (remaining := deadline - time.monotonic()) > 0:
        readable, _, _ = select.select(list(trackers), [], [], remaining)
        for sock in readable:
            trackers[sock].receive()


def simulate(args):
    discover(args)
    trackers = {}
    with ExitStack() as stack:
        for index in range(args.devices):
            sock = stack.enter_context(socket.create_connection((args.host, args.port), timeout=3))
            tracker = Tracker(index, sock)
            tracker.connect()
            trackers[sock] = tracker
        drain(trackers, time.monotonic() + 0.75)
        missing = [t.mac for t in trackers.values() if not t.acknowledged]
        if missing:
            raise RuntimeError(f"未收到传感器确认，请先配对 {', '.join(missing)}")
        frames = round(args.duration * RATE)
        print(f"已确认 {args.devices} 台，开始发送 {frames} 帧/台，每台 {RATE} Hz", flush=True)
        start = time.monotonic()
        start_us = time.time_ns() // 1000
        for n in range(frames):
            stamp = start_us + n * (1_000_000 // RATE)
            for tracker in trackers.values():
                tracker.sample(n, stamp)
            drain(trackers, start + (n + 1) / RATE)
        elapsed = time.monotonic() - start
        drain(trackers, time.monotonic() + 0.25)
        print(f"用时 {elapsed:.3f}s，原始 IMU、四元数、线加速度各发送 {frames * args.devices} 条")
        print("各设备心跳数", [t.heartbeats for t in trackers.values()])
        if args.duration >= 2 and not all(t.heartbeats for t in trackers.values()):
            raise RuntimeError("部分设备未收到心跳")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--host", default="127.0.0.1", help="手机 IPv4 或 ADB 转发地址")
    parser.add_argument("--port", type=int, default=6970, help="TCP 端口")
    parser.add_argument("--udp-port", type=int, default=6969, help="手机 UDP 发现端口")
    parser.add_argument("--duration", type=float, default=30, help="持续秒数")
    parser.add_argument("--devices", type=int, default=10, help="追踪器数，1 至 24")
    parser.add_argument("--adb", action="store_true", help="在手机本地发送 UDP 发现包")
    parser.add_argument("--adb-path", default="adb", help="adb 可执行文件")
    parser.add_argument("--serial", help="adb 手机序列号")
    parser.add_argument("--known-devices", action="store_true", help="只打印配对配置示例")
    args = parser.parse_args()
    if not 1 <= args.devices <= 24 or not 0.02 <= args.duration <= 86400:
        parser.error("设备数需为 1 至 24，时长需为 0.02 至 86400 秒")
    if not all(1 <= port <= 65535 for port in (args.port, args.udp_port)):
        parser.error("端口需为 1 至 65535")
    if args.known_devices:
        print("knownDevices:", json.dumps([mac(i).hex(":").upper() for i in range(args.devices)]))
        return
    try:
        simulate(args)
    except (OSError, RuntimeError, subprocess.TimeoutExpired) as exc:
        sys.exit(f"模拟失败，{exc}")


if __name__ == "__main__":
    main()
