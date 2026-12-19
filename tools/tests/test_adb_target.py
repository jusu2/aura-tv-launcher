import os
import sys
import unittest
from pathlib import Path
from unittest.mock import patch
from types import SimpleNamespace

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import adb_target


class AdbTargetTest(unittest.TestCase):
    @patch.dict(os.environ, {"TV_HOST": "192.168.1.5"})
    @patch("adb_target.subprocess.run")
    def test_existing_network_device_is_selected(self, run):
        run.return_value = SimpleNamespace(returncode=0, stdout="device\n", stderr="")
        self.assertEqual("192.168.1.5:5555", adb_target.target())
        run.assert_called_once()

    @patch.dict(os.environ, {"TV_HOST": "usb-serial"})
    @patch("adb_target.subprocess.run")
    def test_usb_serial_is_not_given_network_port(self, run):
        run.return_value = SimpleNamespace(returncode=0, stdout="device\n", stderr="")
        self.assertEqual("usb-serial", adb_target.target())

    @patch.dict(os.environ, {"TV_HOST": "adb-example._adb-tls-connect._tcp"})
    @patch("adb_target.subprocess.run")
    def test_mdns_serial_is_not_given_network_port(self, run):
        run.return_value = SimpleNamespace(returncode=0, stdout="device\n", stderr="")
        self.assertEqual("adb-example._adb-tls-connect._tcp", adb_target.target())

    @patch.dict(os.environ, {"TV_HOST": "192.168.1.5"})
    @patch("adb_target.subprocess.run")
    def test_rejects_unauthorized_device(self, run):
        run.side_effect = [SimpleNamespace(returncode=1, stdout="", stderr="offline"),
                           SimpleNamespace(returncode=0, stdout="connected", stderr=""),
                           SimpleNamespace(returncode=1, stdout="", stderr="unauthorized")]
        with self.assertRaisesRegex(RuntimeError, "authorization"):
            adb_target.target()


if __name__ == "__main__":
    unittest.main()
