"""用已知传感器值验证 HGC1 到 CSV 的转换。"""

import csv
import struct
import tempfile
import unittest
import zipfile
from pathlib import Path

from export_capture import convert


def event(tag, data, ns=12345678):
    return struct.pack(">BQI", tag, ns, len(data)) + data


def network(kind, payload, seq=10, ns=12345678, key=0):
    return event(2, struct.pack(">iQB", key, seq, kind) + payload, ns)


def raw_packet(stamp, seq, ms, key=0, sensor=0):
    time = struct.pack(">Q", stamp) if stamp is not None else b""
    return network(105, bytes([1, sensor, 1]) + time + bytes(39), seq, ms * 1_000_000, key)


def rotation_packet(seq, ms, key=0, sensor=0, subtype=1):
    return network(17, bytes([sensor, subtype]) + bytes(17), seq, ms * 1_000_000, key)


def assignment(ms, tracker, part, key=0, sensor=0):
    data = struct.pack(">iii", tracker, key, sensor) + f"UDP,{part},OK,LSM6DSV".encode()
    return event(5, data, ms * 1_000_000)


class ExportCaptureTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.head = struct.pack(">4sQ", b"HGC1", 12345) + event(1, struct.pack(">i", 0) + b"ABC")

    def rows(self, key):
        with (self.root / "out" / (key + ".csv")).open(encoding="utf-8") as stream:
            return list(csv.DictReader(stream))

    def test_archive(self):
        path = self.root / "test.zip"
        raw = struct.pack(">BBBQ", 1, 7, 1, 1777777777000000) + struct.pack(">3iB", -4, 5, 6, 255) * 3
        standard = bytes([1, 0, 2]) + struct.pack(">3fB", -1.5, 2.5, 3.5, 42) * 3
        rotation = struct.pack(">BB4fB", 7, 1, 0, 1, 2, 3, 128)
        packed = struct.pack(">B7h", 7, -32768, 0, 0, 0, 64, 0, 0)
        hid = struct.pack(">i", 0) + struct.pack("<BB7h", 1, 0, 16384, 0, 0, 0, -128, 128, 0)
        mapping = struct.pack(">iii", 42, 0, 7) + b"UDP,LEFT_HAND,OK,LSM6DSV"
        pose = struct.pack(">B10fi4f", 0, *range(10), 42, 0, 1, 2, 3)
        end = struct.pack(">5Q", 2, 3, 1, 0, 0)
        with zipfile.ZipFile(path, "w") as archive:
            archive.writestr(
                "run/capture.hgc",
                self.head + network(105, raw) + network(105, standard) + network(17, rotation)
                + network(23, packed) + event(3, hid) + event(4, b"HEAD") + event(5, mapping)
                + event(6, pose) + event(255, end),
            )
        info = convert(path, self.root / "out")
        self.assertTrue(info["complete"])
        self.assertEqual(info["raw"], 2)
        self.assertEqual(info["frames"], 1)
        first, second = self.rows("raw_imu")
        self.assertEqual(first["device_us"], "1777777777000000")
        self.assertEqual(first["gx"], "-4")
        self.assertEqual(first["m_accuracy"], "255")
        self.assertEqual(second["device_us"], "")
        self.assertEqual(second["ax"], "-1.5")
        self.assertNotIn("estimated_device_us", self.rows("rotations")[0])
        self.assertEqual([row["qx"] for row in self.rows("rotations")], ["0.0", "-1.0", "0.5"])
        self.assertEqual([row["ax"] for row in self.rows("linear_acceleration")], ["0.5", "-1.0"])
        self.assertEqual(self.rows("mapping")[0]["body_part"], "LEFT_HAND")
        self.assertEqual(self.rows("trackers")[0]["tracker_id"], "42")
        self.assertEqual(self.rows("skeleton")[0]["tail_z"], "5.0")
        self.assertEqual(self.rows("skeleton")[0]["qw"], "9.0")
        with self.assertRaises(FileExistsError):
            convert(path, self.root / "out")

    def test_assignment_by_time_across_threads(self):
        path = self.root / "capture.hgc"
        # 模拟网络线程先入队、映射后入队，以及带有早期时间戳的迟到包。
        path.write_bytes(
            self.head + raw_packet(9000, 1, 9) + raw_packet(10000, 2, 10)
            + assignment(10, 11, "UNASSIGNED")
            + raw_packet(20000, 3, 20) + rotation_packet(4, 21)
            + assignment(20, 11, "LEFT_FOOT") + assignment(30, 11, "RIGHT_FOOT")
            + raw_packet(29000, 5, 29) + rotation_packet(6, 30)
            + raw_packet(31000, 7, 31) + event(255, struct.pack(">5Q", 5, 2, 0, 0, 0))
        )
        convert(path, self.root / "out", estimate_rotation_time=True)
        self.assertEqual([(r["tracker_id"], r["body_part"]) for r in self.rows("raw_imu")],
                         [("", "UNKNOWN"), ("11", "UNASSIGNED"), ("11", "LEFT_FOOT"),
                          ("11", "LEFT_FOOT"), ("11", "RIGHT_FOOT")])
        self.assertEqual([(r["estimated_device_us"], r["tracker_id"], r["body_part"])
                          for r in self.rows("rotations")],
                         [("20000", "11", "LEFT_FOOT"), ("29000", "11", "RIGHT_FOOT")])

    def test_assignment_by_device_and_sensor(self):
        path = self.root / "capture.hgc"
        path.write_bytes(
            self.head + event(1, struct.pack(">i", 1) + b"DEF")
            + assignment(1, 11, "HIP") + assignment(1, 12, "CHEST", sensor=1)
            + assignment(1, 13, "LEFT_HAND", key=1)
            + raw_packet(None, 1, 2) + raw_packet(None, 2, 3, sensor=1)
            + raw_packet(None, 3, 4, key=1) + raw_packet(None, 4, 5, key=1, sensor=1)
            + network(4, struct.pack(">3fB", 1, 2, 3, 1))
            + network(20, struct.pack(">Bf", 0, 25), key=1)
            + event(3, struct.pack(">i", 0) + bytes([4]) + bytes(15))
            + event(255, struct.pack(">5Q", 4, 1, 0, 0, 0))
        )
        convert(path, self.root / "out")
        self.assertEqual([(r["tracker_id"], r["body_part"]) for r in self.rows("raw_imu")],
                         [("11", "HIP"), ("12", "CHEST"), ("13", "LEFT_HAND"), ("", "UNKNOWN")])
        for table, tracker, part in (("linear_acceleration", "12", "CHEST"),
                                     ("other", "13", "LEFT_HAND"), ("magnetic_field", "11", "HIP"),
                                     ("rotations", "11", "HIP")):
            with self.subTest(table=table):
                row = self.rows(table)[0]
                self.assertEqual((row["tracker_id"], row["body_part"]), (tracker, part))

    def test_tracker_assignments_follow_pose_frames(self):
        path = self.root / "capture.hgc"
        pose = bytes(41) + b"".join(struct.pack(">i4f", n, 0, 0, 0, 1) for n in (11, 12))
        path.write_bytes(
            self.head + event(4, b"HEAD") + assignment(10, 11, "UNASSIGNED", sensor=7)
            + event(6, pose, 10_000_000) + assignment(20, 11, "CHEST", sensor=7)
            + assignment(20, 12, "HIP") + event(6, pose, 20_000_000)
            + event(255, struct.pack(">5Q", 0, 0, 2, 0, 0))
        )
        convert(path, self.root / "out")
        self.assertEqual([(r["frame"], r["tracker_id"], r["device"], r["sensor"], r["body_part"])
                          for r in self.rows("trackers")],
                         [("0", "11", "ABC", "7", "UNASSIGNED"), ("0", "12", "", "", "UNKNOWN"),
                          ("1", "11", "ABC", "7", "CHEST"), ("1", "12", "ABC", "0", "HIP")])
        self.assertEqual(len(self.rows("mapping")), 3)
        self.assertNotIn("body_part", self.rows("skeleton")[0])

    def test_time_sources_and_matching(self):
        path = self.root / "capture.hgc"
        start = 1797433258000
        stamp = start * 1000
        path.write_bytes(
            struct.pack(">4sQ", b"HGC1", start) + event(1, struct.pack(">i", 0) + b"ABC")
            + event(1, struct.pack(">i", 1) + b"DEF") + event(1, struct.pack(">i", 2) + b"GHI")
            + raw_packet(stamp, 10, 10) + raw_packet(9000, 10, 11, key=1)
            + rotation_packet(11, 12, key=2) + rotation_packet(11, 13, sensor=1)
            + rotation_packet(11, 14) + rotation_packet(11, 15, key=1)
            + rotation_packet(11, 16) + raw_packet(stamp + 20000, 12, 33)
            + rotation_packet(13, 54) + raw_packet(None, 12, 33, key=2)
            + rotation_packet(13, 34, key=2) + raw_packet(500, 14, 55)
            + rotation_packet(15, 56) + raw_packet(400, 16, 76) + rotation_packet(17, 77)
            + event(255, struct.pack(">5Q", 6, 9, 0, 0, 0))
        )
        info = convert(path, self.root / "out", estimate_rotation_time=True)
        timing = info["device_timing"]
        self.assertEqual(timing[0]["timestamp_kind"], "mixed")
        self.assertEqual(timing[0]["possible_jumps"], 2)
        self.assertEqual(timing[0]["phone_minus_device_ms"]["mean"], 11.5)
        self.assertEqual(timing[0]["device_interval_ms"]["mean"], 20)
        self.assertEqual(timing[0]["estimated_rotations"], 1)
        self.assertEqual(timing[1]["timestamp_kind"], "relative_like")
        self.assertIsNone(timing[1]["phone_minus_device_ms"])
        self.assertEqual(timing[2]["timestamp_kind"], "missing")
        self.assertEqual(timing[2]["raw_counts"], {"missing": 1})
        self.assertEqual([r["estimated_device_us"] for r in self.rows("rotations")],
                         ["", "", str(stamp), "9000", "", "", "", "", ""])

    def test_reject_ambiguous_pairs(self):
        path = self.root / "capture.hgc"
        path.write_bytes(
            self.head + raw_packet(20, 10, 1) + rotation_packet(12, 3)
            + raw_packet(20020, 13, 21) + rotation_packet(14, 23, subtype=2)
            + raw_packet(40020, 15, 41) + rotation_packet(16, 40)
            + raw_packet(60020, 17, 61) + raw_packet(60020, 17, 62) + rotation_packet(18, 63)
            + raw_packet(0, 19, 81) + rotation_packet(20, 82)
            + event(3, struct.pack(">i", 0) + bytes([1]) + bytes(15))
            + event(255, struct.pack(">5Q", 6, 6, 0, 0, 0))
        )
        convert(path, self.root / "out", estimate_rotation_time=True)
        self.assertEqual([row["estimated_device_us"] for row in self.rows("rotations")], [""] * 6)

    def test_partial(self):
        path = self.root / "capture.hgc"
        record = network(4, struct.pack(">3fB", 1, 2, 3, 10))
        path.write_bytes(self.head + record + record[:-3])
        self.assertFalse(convert(path, self.root / "out")["complete"])
        self.assertEqual(len(self.rows("linear_acceleration")), 1)


if __name__ == "__main__":
    unittest.main()
