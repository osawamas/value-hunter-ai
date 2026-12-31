import hashlib
import io
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch
import xml.etree.ElementTree as ET
from zipfile import ZipFile

import collect_titan_diagnostics as collector


class DiagnosticsTest(unittest.TestCase):
    when = 1798695286
    revision = "f" * 40

    def payload(self, digest=collector.CERT, content="診断", captured="2026-12-31T05:34:46Z"):
        binary = io.BytesIO()
        with ZipFile(binary, "w") as output:
            output.writestr("manifest.json", json.dumps({"schema": "vh-development-diagnostics-v1",
                "captured_at": captured, "app_version": "0.6.24-test-wp100trial4（ビルド 69）",
                "signer_sha256": digest, "build_revision": self.revision}))
            output.writestr("summary.txt", content)
        report = f"診断\nアプリ: 0.6.24-test-wp100trial4（ビルド 69） · {collector.PACKAGE} · {self.revision}\n".encode()
        return binary.getvalue(), report

    def test_explicit_device_and_ambiguous_unauthorized_or_emulator(self):
        report = "List of devices attached\na\tdevice\nb\tunauthorized\nemulator-5554\tdevice\n"
        self.assertEqual(collector.select_serial(report, "a"), "a")
        for serial in [None, "b", "emulator-5554"]:
            with self.assertRaises(collector.CollectError):
                collector.select_serial(report, serial)

    def test_wrong_model_sdk_and_build_stop_before_ui(self):
        for answers in (["MediaPad M5 lite", "28"], ["WP100 TITAN", "34"], ["WP100 TITAN", "35", "versionCode=67"]):
            with self.subTest(answers=answers), patch.object(collector.Titan, "shell", side_effect=answers):
                with self.assertRaises(collector.CollectError):
                    collector.Titan("test-device").package_info()

    def test_old_and_multiple_file_detection(self):
        old = {"vh-dev-1.zip"}
        self.assertIsNone(collector.newest_name(old, old, ".zip"))
        self.assertEqual(collector.newest_name(old, old | {"vh-dev-2.zip"}, ".zip"), "vh-dev-2.zip")
        with self.assertRaises(collector.CollectError):
            collector.newest_name(old, old | {"vh-dev-2.zip", "vh-dev-3.zip"}, ".zip")

    def test_version_time_corruption_and_credentials(self):
        data, report = self.payload()
        self.assertEqual(collector.validate_reports(data, report, 69, self.when, self.when + 5).timestamp(), self.when)
        for invalid, txt, stamp in [(data[:-12], report, self.when), (data, b"old txt", self.when),
                                    (data, report, self.when + 300),
                                    (*self.payload(digest="b" * 64), self.when),
                                    (*self.payload(content='{"api_key":"1234567890token12345"}'), self.when)]:
            with self.assertRaises(collector.CollectError):
                collector.validate_reports(invalid, txt, 69, stamp, stamp + 5)
        corrupted = bytearray(data)
        index = corrupted.index("診断".encode())
        corrupted[index] ^= 1
        with self.assertRaises(collector.CollectError):
            collector.validate_reports(corrupted, report, 69, self.when, self.when + 5)

    def test_only_actionable_titan_nodes_can_be_tapped(self):
        root = ET.fromstring(f'<hierarchy><node package="{collector.PACKAGE}" text="共有" clickable="true" '
                             'bounds="[20,100][120,160]"/><node package="outside" text="診断" clickable="true" '
                             'bounds="[1,2][5,6]"/></hierarchy>')
        self.assertEqual(collector.target_for(root, ("共有",)), (20, 100, 120, 160))
        self.assertIsNone(collector.target_for(root, ("診断",)))

    def test_locked_device_and_interrupted_transfer(self):
        phone = collector.Titan("safe")
        with patch.object(phone, "shell", side_effect=["mWakefulness=Awake", "mKeyguardShowing=true"]):
            with self.assertRaises(collector.CollectError):
                phone.unlocked()
        payload = b"a new report"
        with patch.object(phone, "stat", return_value=(len(payload), self.when)), \
                patch.object(phone, "sha", return_value=hashlib.sha256(payload).hexdigest()), \
                patch.object(phone, "adb", return_value=b"truncated"):
            with self.assertRaises(collector.CollectError):
                phone.transfer("valuehunter-2.txt", self.when)

    def test_chooser_waits_for_new_file_and_times_out_without_sending(self):
        phone = collector.Titan("safe")
        root = ET.fromstring(f'<hierarchy><node package="{collector.PACKAGE}" text="開発用完全診断ZIPを共有" '
                             'clickable="true" bounds="[20,100][120,160]"/></hierarchy>')
        with patch.object(phone, "ui", return_value=root), patch.object(phone, "tap") as tap, \
                patch.object(phone, "files", side_effect=[set(), set(), {"vh-dev-2.zip"}, {"vh-dev-2.zip"}]), \
                patch.object(phone, "focus", return_value="ChooserActivity"), patch.object(phone, "stat", return_value=(20, self.when)), \
                patch.object(phone, "shell") as shell, patch.object(collector.time, "sleep"):
            self.assertEqual(phone.generate(".zip", 120), "vh-dev-2.zip")
            tap.assert_called_once()
            shell.assert_called_once_with("input", "keyevent", "KEYCODE_BACK")
        with patch.object(phone, "ui", return_value=root), patch.object(phone, "tap"), \
                patch.object(phone, "files", return_value={"vh-dev-1.zip"}), patch.object(phone, "focus", return_value="ChooserActivity"), \
                patch.object(phone, "shell") as shell, patch.object(collector.time, "sleep"), \
                patch.object(collector.time, "monotonic", side_effect=[0, 0, 0, 1, 50]):
            with self.assertRaises(collector.CollectError):
                phone.generate(".zip", 30)
            shell.assert_not_called()

    def test_publishes_both_or_nothing(self):
        archive, text = self.payload()
        phone = unittest.mock.MagicMock()
        phone.package_info.return_value = 69
        phone.now.return_value = self.when
        phone.generate.side_effect = ["vh-dev-1.zip", "valuehunter-1.txt"]
        phone.transfer.side_effect = [text, archive]
        with TemporaryDirectory() as tmp:
            destination = Path(tmp)
            target = collector.collect(phone, destination, 120)
            self.assertEqual({file.name for file in target.iterdir()}, {"report.txt", "diagnostics.zip"})
            phone.generate.side_effect = ["vh-dev-2.zip", "valuehunter-2.txt"]
            phone.transfer.side_effect = [text, b"bad zip"]
            with self.assertRaises(collector.CollectError):
                collector.collect(phone, destination, 120)
            self.assertEqual(list(destination.iterdir()), [target])


if __name__ == "__main__":
    unittest.main()
