"""Synthetic gate unit tests. No emulator result is fabricated by these tests."""
import tempfile
from pathlib import Path
import unittest
import xml.etree.ElementTree as ET

from verify_android_results import EXPECTED, GateError, load_marker, load_reports, verify_report


def fixture(scenario="V3MergeRoomTest"):
    names = EXPECTED[scenario]
    cls = f"com.polino.app.data.{scenario}"
    counters = dict(tests=str(len(names)), failures="0", errors="0", skipped="0")
    root = ET.Element("testsuites", counters)
    suite = ET.SubElement(root, "testsuite", dict(counters, name=cls))
    properties = ET.SubElement(suite, "properties")
    ET.SubElement(properties, "property", dict(name="device", value="emulator-5554"))
    for name in names:
        ET.SubElement(suite, "testcase", dict(classname=cls, name=name))
    return root, suite


def reports(root):
    return {"TEST-emulator.xml": ET.tostring(root, encoding="utf-8")}


class EvidenceGateTest(unittest.TestCase):
    def assert_rejects(self, root, api=26, scenario="V3MergeRoomTest"):
        with self.assertRaises(GateError):
            verify_report(api, scenario, reports(root), str(api).encode(), str(api).encode())

    def test_exact_sets_all_classes_both_apis(self):
        for api in (26, 35):
            for scenario, expected in EXPECTED.items():
                with self.subTest(api=api, scenario=scenario):
                    root, _ = fixture(scenario)
                    self.assertEqual(tuple(sorted(expected)),
                                     verify_report(api, scenario, reports(root),
                                                   f"{api}\r\n".encode(), f"{api}\n".encode()))

    def test_missing_extra_and_malformed_report(self):
        root, _ = fixture()
        for files in ({}, {"a": ET.tostring(root), "b": ET.tostring(root)},
                      {"TEST-a.xml": b""}, {"TEST-a.xml": b"<not-xml"}):
            with self.subTest(files=list(files)):
                with self.assertRaises(GateError):
                    verify_report(26, "V3MergeRoomTest", files, b"26", b"26")

    def test_false_green_zero_cases_and_missing_counters(self):
        root, suite = fixture()
        for case in suite.findall("testcase"):
            suite.remove(case)
        root.set("tests", "0")
        suite.set("tests", "0")
        self.assert_rejects(root)
        root, suite = fixture()
        del suite.attrib["skipped"]
        self.assert_rejects(root)

    def test_wrong_class_or_device(self):
        root, suite = fixture()
        suite.set("name", "com.polino.app.data.Other")
        self.assert_rejects(root)
        root, suite = fixture()
        suite.find("testcase").set("classname", "Other")
        self.assert_rejects(root)
        root, suite = fixture()
        suite.find("properties/property").set("value", "wrong-device")
        self.assert_rejects(root)

    def test_duplicate_unexpected_missing_methods(self):
        root, suite = fixture()
        cases = suite.findall("testcase")
        cases[1].set("name", cases[0].get("name"))
        self.assert_rejects(root)
        root, suite = fixture()
        suite.find("testcase").set("name", "unreviewedNewMethod")
        self.assert_rejects(root)
        root, suite = fixture()
        suite.remove(suite.find("testcase"))
        self.assert_rejects(root)

    def test_failure_error_skip_even_when_counters_lie(self):
        for tag in ("failure", "error", "skipped"):
            root, suite = fixture()
            ET.SubElement(suite.find("testcase"), tag)
            self.assert_rejects(root)
            root, suite = fixture()
            suite.set({"failure": "failures", "error": "errors", "skipped": "skipped"}[tag], "1")
            self.assert_rejects(root)
        root, suite = fixture()
        root.set("errors", "1")
        self.assert_rejects(root)

    def test_wrong_api_missing_marker_and_unknown_scenario(self):
        root, _ = fixture()
        for api, scenario, before, after in (
            (26, "V3MergeRoomTest", None, b"26"),
            (26, "V3MergeRoomTest", b"26", None),
            (26, "V3MergeRoomTest", b"35", b"26"),
            (35, "V3MergeRoomTest", b"35", b"26"),
            (26, "V3MergeRoomTest", b"", b"26"),
            (25, "V3MergeRoomTest", b"25", b"25"),
            (26, "UnknownScenario", b"26", b"26"),
        ):
            with self.assertRaises(GateError):
                verify_report(api, scenario, reports(root), before, after)

    def test_extra_suite_or_nested_case_rejected(self):
        root, suite = fixture()
        ET.SubElement(root, "testsuite", suite.attrib)
        self.assert_rejects(root)
        root, suite = fixture()
        ET.SubElement(suite, "testsuite")
        self.assert_rejects(root)
        root, suite = fixture()
        ET.SubElement(root, "testcase", {"classname": suite.get("name"), "name": "extra"})
        self.assert_rejects(root)

    def test_actual_filesystem_missing_or_extra_and_marker_bounds(self):
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            with self.assertRaises(GateError):
                load_reports(directory)
            root, _ = fixture()
            (directory / "TEST-one.xml").write_bytes(ET.tostring(root))
            self.assertEqual(1, len(load_reports(directory)))
            (directory / "TEST-two.xml").write_bytes(ET.tostring(root))
            with self.assertRaises(GateError):
                load_reports(directory)
            marker = directory / "api.txt"
            self.assertIsNone(load_marker(marker))
            marker.write_bytes(b"26\r\n")
            self.assertEqual(b"26\r\n", load_marker(marker))
            marker.write_bytes(b"0" * 65)
            with self.assertRaises(GateError):
                load_marker(marker)


if __name__ == "__main__":
    unittest.main()
