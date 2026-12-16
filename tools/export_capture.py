"""按流导出 Android 采集的 HGC1 文件，仅依赖 Python 3 标准库。"""

import argparse
import csv
import json
import math
import random
import struct
import sys
import zipfile
from bisect import bisect_left
from collections import defaultdict
from contextlib import ExitStack
from pathlib import Path

PREFIX = "elapsed_ns,device,sensor,sequence,source,packet"
COLUMNS = {
    "raw_imu": PREFIX + ",device_us,format,gx,gy,gz,g_accuracy,ax,ay,az,a_accuracy,mx,my,mz,m_accuracy",
    "rotations": PREFIX + ",data_type,qx,qy,qz,qw,accuracy",
    "linear_acceleration": PREFIX + ",ax,ay,az",
    "magnetic_field": PREFIX + ",mx,my,mz",
    "other": PREFIX + ",quantity,x,y,z",
    "skeleton": "elapsed_ns,frame,paused,bone,head_x,head_y,head_z,tail_x,tail_y,tail_z,qx,qy,qz,qw",
    "trackers": "elapsed_ns,frame,tracker_id,qx,qy,qz,qw,device,sensor,body_part",
    "mapping": "elapsed_ns,tracker_id,device,sensor,origin,body_part,status,imu",
}
RECORD = struct.Struct(">BQI")
BONE = struct.Struct(">10f")
TRACKER = struct.Struct(">i4f")
PAIR_NS = 20_000_000


class TimeStats:
    """在线计算均值和总体标准差，分位数仅保留有界的均匀抽样。"""

    def __init__(self):
        self.count = 0
        self.mean = self.m2 = 0.0
        self.minimum = math.inf
        self.maximum = -math.inf
        self.sample = []
        self.rng = random.Random(0)

    def add(self, value):
        self.count += 1
        delta = value - self.mean
        self.mean += delta / self.count
        self.m2 += delta * (value - self.mean)
        self.minimum = min(self.minimum, value)
        self.maximum = max(self.maximum, value)
        if len(self.sample) < 4096:
            self.sample.append(value)
        else:
            index = self.rng.randrange(self.count)
            if index < len(self.sample):
                self.sample[index] = value

    def report(self):
        if not self.count:
            return None
        values = sorted(self.sample)
        return dict(count=self.count, min=round(self.minimum, 3), max=round(self.maximum, 3),
                    mean=round(self.mean, 3), std=round(math.sqrt(self.m2 / self.count), 3),
                    p50=round(values[(len(values) - 1) // 2], 3),
                    p95=round(values[int((len(values) - 1) * 0.95)], 3),
                    percentile_samples=len(values))


def stamp_kind(stamp):
    if stamp == "":
        return "missing"
    if 1_609_459_200_000_000 <= stamp < 4_102_444_800_000_000:
        return "unix_like"
    if 0 < stamp < 10 * 366 * 86400 * 1_000_000:
        return "relative_like"
    return "unknown"


class DeviceTiming:
    def __init__(self, device, start_ms, estimate):
        self.device = device
        self.start_us = start_ms * 1000
        self.estimate = estimate
        self.kinds = {}
        self.previous = {}
        self.pending = {}
        self.jumps = self.matched = self.rotations = 0
        self.device_interval = TimeStats()
        self.phone_interval = TimeStats()
        self.phone_minus_device = TimeStats()

    def raw(self, sensor, seq, ns, stamp):
        kind = stamp_kind(stamp)
        self.kinds[kind] = self.kinds.get(kind, 0) + 1
        if kind == "unix_like":
            self.phone_minus_device.add(((self.start_us - stamp) * 1000 + ns) / 1e6)
        usable = kind in ("unix_like", "relative_like")
        previous = self.previous.get(sensor)
        self.previous[sensor] = (seq, ns, stamp, kind)
        self.pending.pop(sensor, None)
        if previous:
            old_seq, old_ns, old_stamp, old_kind = previous
            phone_delta = (ns - old_ns) / 1e6
            self.phone_interval.add(phone_delta)
            if usable and old_kind in ("unix_like", "relative_like"):
                delta = (stamp - old_stamp) / 1000
                if kind != old_kind or delta <= 0 or abs(delta - phone_delta) > 500:
                    self.jumps += 1
                    usable = False
                else:
                    self.device_interval.add(delta)
            if seq <= old_seq:
                usable = False
        if self.estimate and usable:
            self.pending[sensor] = (seq, ns, stamp)

    def rotation(self, write, row):
        self.rotations += 1
        if not self.estimate:
            write(row)
            return
        ns, _, sensor, seq, source, packet, subtype = row[:7]
        estimate = ""
        if source == "network":
            candidate = self.pending.pop(sensor, None)
            if candidate and packet == 17 and subtype == 1:
                old_seq, old_ns, stamp = candidate
                if seq == old_seq + 1 and 0 <= ns - old_ns <= PAIR_NS:
                    estimate = stamp
                    self.matched += 1
        write((*row, estimate))

    def report(self):
        present = [kind for kind in self.kinds if kind != "missing"]
        kind = "missing" if not present else present[0] if len(present) == 1 else "mixed"
        return dict(device=self.device, timestamp_kind=kind, raw_counts=self.kinds,
                    possible_jumps=self.jumps, rotations=self.rotations,
                    estimated_rotations=self.matched if self.estimate else None,
                    device_interval_ms=self.device_interval.report(),
                    phone_interval_ms=self.phone_interval.report(),
                    phone_minus_device_ms=self.phone_minus_device.report())


def network(rows, ns, device, seq, kind, data, timing):
    if kind == 4:
        sensor = data[12] if len(data) > 12 else 0
    elif kind in (1, 16):
        sensor = int(kind == 16)
    elif kind == 105:
        if len(data) not in (42, 50) or data[0] != 1 or data[2] not in (1, 2):
            return
        sensor = data[1]
    else:
        sensor = data[0]

    prefix = (ns, device, sensor, seq, "network", kind)
    if kind == 105:
        stamp = struct.unpack_from(">Q", data, 3)[0] if len(data) == 50 else ""
        timing.raw(sensor, seq, ns, stamp)
        fmt = "3iB" if data[2] == 1 else "3fB"
        values = struct.unpack_from(">" + fmt * 3, data, len(data) - 39)
        rows["raw_imu"]((*prefix, stamp, "int32" if data[2] == 1 else "float32", *values))
    elif kind in (1, 16, 17):
        xyzw = struct.unpack_from(">4f", data, 2 if kind == 17 else 0)
        timing.rotation(rows["rotations"], (*prefix, data[1] if kind == 17 else 1, *xyzw,
                                            data[18] if kind == 17 else ""))
    elif kind == 23:
        values = struct.unpack_from(">7h", data, 1)
        timing.rotation(rows["rotations"], (*prefix, 1, *(v / 32768 for v in values[:4]), ""))
        rows["linear_acceleration"]((*prefix, *(v / 128 for v in values[4:])))
    elif kind == 4:
        rows["linear_acceleration"]((*prefix, *struct.unpack_from(">3f", data)))
    elif kind in (18, 20, 26):
        name = {18: "mag_accuracy", 20: "temperature_c", 26: "flex"}[kind]
        rows["other"]((*prefix, name, struct.unpack_from(">f", data, 1)[0], "", ""))
    elif kind == 27:
        rows["other"]((*prefix, "position_m", *struct.unpack_from(">3f", data, 1)))


def hid(rows, ns, device, data, timing):
    kind = data[0]
    prefix = (ns, device, 0, "", "hid", kind)
    if kind in (0, 2) and data[4]:
        rows["other"]((*prefix, "temperature_c", data[4] / 2 - 39, "", ""))
    if kind in (1, 4):
        xyzw = tuple(v / 32768 for v in struct.unpack_from("<4h", data, 2))
    elif kind in (2, 7):
        # 与官方 HIDCommon 的压缩指数映射一致，保留设备轴系。
        packed = struct.unpack_from("<I", data, 5)[0]
        x = (packed & 1023) / 512 - 1
        y = ((packed >> 10) & 2047) / 1024 - 1
        z = (packed >> 21) / 1024 - 1
        d = x * x + y * y + z * z
        inv = 1 / math.sqrt(d + 1e-6)
        angle = math.pi * 0.5 * d * inv
        k = math.sin(angle) * inv
        xyzw = (x * k, y * k, z * k, math.cos(angle))
    else:
        return
    timing.rotation(rows["rotations"], (*prefix, 1, *xyzw, ""))
    vector = struct.unpack_from("<3h", data, 9 if kind in (2, 7) else 10)
    if kind == 4:
        rows["magnetic_field"]((*prefix, *(v * 1000 / 1024 for v in vector)))
    else:
        rows["linear_acceleration"]((*prefix, *(v / 128 for v in vector)))


def records(stream):
    while True:
        header = stream.read(RECORD.size)
        if len(header) != RECORD.size:
            break
        tag, ns, size = RECORD.unpack(header)
        if size > 4 * 1024 * 1024:
            raise ValueError("记录长度异常")
        data = stream.read(size)
        if len(data) != size:
            break
        yield tag, ns, data
        if tag == 255:
            break


def read_assignments(stream):
    # 网络和解算线程的入队顺序可能与时间戳不同。只索引映射，不缓存高频样本。
    assignments = defaultdict(list)
    for tag, ns, data in records(stream):
        if tag == 5:
            tracker, key, sensor = struct.unpack_from(">iii", data)
            part = data[12:].decode().split(",")[1]
            assignments[key, sensor].append((ns, tracker, part))
    for changes in assignments.values():
        changes.sort(key=lambda change: change[0])
    return assignments


def sensor_writer(write, assignments, device_keys):
    def with_position(row):
        ns, device, sensor = row[:3]
        changes = assignments.get((device_keys[device], sensor), ())
        index = bisect_left(changes, (ns + 1,)) - 1
        if index < 0:
            write((*row, "", "UNKNOWN"))
        else:
            _, tracker, part = changes[index]
            write((*row, tracker, part))
    return with_position


def decode(stream, rows, estimate_rotation_time=False):
    magic, start = struct.unpack(">4sQ", stream.read(12))
    if magic != b"HGC1":
        raise ValueError("未识别的文件头")
    assignments = read_assignments(stream)
    stream.seek(12)
    devices = {}
    device_keys = {}
    trackers = {}
    rows = {name: sensor_writer(write, assignments, device_keys) if COLUMNS[name].startswith(PREFIX) else write
            for name, write in rows.items()}
    timing = {}
    bones = []
    frames = 0
    summary = {"start_unix_ms": start, "complete": False, "devices": devices}
    for tag, ns, data in records(stream):
        if tag == 1:
            key = struct.unpack_from(">i", data)[0]
            name = data[4:].decode()
            # 设备标识可能来自外部，避免表格软件将其当公式执行。
            devices[key] = "'" + name if name.lstrip().startswith(("=", "+", "-", "@")) else name
            device_keys[devices[key]] = key
            timing[key] = DeviceTiming(devices[key], start, estimate_rotation_time)
        elif tag == 2:
            key, seq, packet = struct.unpack_from(">iQB", data)
            network(rows, ns, devices[key], seq, packet, data[13:], timing[key])
        elif tag == 3:
            key = struct.unpack_from(">i", data)[0]
            hid(rows, ns, devices[key], data[4:], timing[key])
        elif tag == 4:
            bones = data.decode().split(",")
        elif tag == 5:
            tracker, key, sensor = struct.unpack_from(">iii", data)
            metadata = data[12:].decode().split(",")
            # 每个姿态快照都在本帧的映射变更之后写入。
            trackers[tracker] = (devices[key], sensor, metadata[1])
            rows["mapping"]((ns, tracker, devices[key], sensor, *metadata))
        elif tag == 6:
            pos = 1
            for bone in bones:
                rows["skeleton"]((ns, frames, data[0], bone, *BONE.unpack_from(data, pos)))
                pos += BONE.size
            for tracker in TRACKER.iter_unpack(data[pos:]):
                rows["trackers"]((ns, frames, *tracker, *trackers.get(tracker[0], ("", "", "UNKNOWN"))))
            frames += 1
        elif tag == 255:
            raw, rotations, expected, dropped, malformed = struct.unpack(">5Q", data)
            summary.update(complete=True, duration_ns=ns, raw=raw, rotations=rotations,
                           frames=expected, dropped=dropped, malformed=malformed)
            break
    summary["device_timing"] = {key: clock.report() for key, clock in timing.items()}
    return summary


def convert(source, target=None, estimate_rotation_time=False):
    if source.is_dir():
        source = source / "capture.hgc"
    if target is None:
        target = source.with_name(source.stem + "_csv")
    with ExitStack() as stack:
        if source.suffix.lower() == ".zip":
            archive = stack.enter_context(zipfile.ZipFile(source))
            captures = [entry for entry in archive.namelist() if entry.lower().endswith(".hgc")]
            if len(captures) != 1:
                raise ValueError("每个 ZIP 需要包含一段 HGC 录制")
            stream = stack.enter_context(archive.open(captures[0]))
        else:
            stream = stack.enter_context(source.open("rb"))
        target.mkdir(parents=True, exist_ok=True)
        paths = [target / (name + ".csv") for name in COLUMNS]
        manifest = target / "summary.json"
        if any(path.exists() for path in paths + [manifest]):
            raise FileExistsError(f"输出已存在，请使用 -o 指定一个新目录 {target}")
        rows = {}
        for name, path in zip(COLUMNS, paths):
            output = stack.enter_context(path.open("x", encoding="utf-8", newline=""))
            rows[name] = csv.writer(output).writerow
            columns = COLUMNS[name].split(",")
            if name == "rotations" and estimate_rotation_time:
                columns.append("estimated_device_us")
            if COLUMNS[name].startswith(PREFIX):
                columns.extend(("tracker_id", "body_part"))
            rows[name](columns)
        info = decode(stream, rows, estimate_rotation_time)
        with manifest.open("x", encoding="utf-8") as output:
            json.dump(info, output, ensure_ascii=False, indent=2)
    print(target)
    if not info["complete"]:
        print("警告：文件缺少完整结束标记，已导出可读取的完整记录。", file=sys.stderr)
    if info.get("dropped", 0) or info.get("malformed", 0):
        print("警告：检测到丢弃或异常数据，请查看 summary.json。", file=sys.stderr)
    return info


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("source", type=Path, nargs="+", help="录制目录、HGC 文件或 ZIP 文件，可传多个")
    cli.add_argument("-o", "--output", type=Path, help="单个输入的输出目录")
    cli.add_argument("--estimate-rotation-time", action="store_true",
                     help="根据相邻原始包估算四元数的设备时间，不匹配时留空")
    args = cli.parse_args()
    if args.output and len(args.source) > 1:
        cli.error("-o 仅限单个录制文件")
    failed = False
    for source in args.source:
        try:
            convert(source, args.output, args.estimate_rotation_time)
        except (OSError, ValueError, struct.error, zipfile.BadZipFile, KeyError, IndexError) as error:
            print(f"{source} 转换失败：{error}", file=sys.stderr)
            failed = True
    return int(failed)


if __name__ == "__main__":
    sys.exit(main())
