"""Check the cross-store fallback and fail closed on incorrect images."""
import hashlib
from io import BytesIO
import json
from pathlib import Path
import runpy
import tarfile
import unittest
from unittest.mock import patch

verify = runpy.run_path(str(Path(__file__).with_name("image-config.py")))["verify"]


class ImageTest(unittest.TestCase):
    @patch("subprocess.check_output", return_value="sha256:" + "0" * 64)
    @patch("subprocess.Popen")
    def test_manifest_id_requires_the_exact_configuration(self, command, inspect):
        config = b'{"architecture":"amd64","rootfs":{"diff_ids":["sha256:123"]}}'
        manifest = [{"Config": "config.json", "Layers": ["layer.tar"]}]
        saved = BytesIO()
        with tarfile.open(fileobj=saved, mode="w") as archive:
            for name, body in [("config.json", config), ("manifest.json", json.dumps(manifest).encode())]:
                info = tarfile.TarInfo(name)
                info.size = len(body)
                archive.addfile(info, BytesIO(body))
        child = command.return_value.__enter__.return_value
        child.wait.return_value = 0
        child.stdout = BytesIO(saved.getvalue())
        verify("image", "sha256:" + hashlib.sha256(config).hexdigest())
        child.stdout = BytesIO(saved.getvalue())
        with self.assertRaisesRegex(SystemExit, "configuration mismatch"):
            verify("image", "sha256:" + "1" * 64)
        child.stdout = BytesIO(saved.getvalue())
        child.wait.return_value = 1
        with self.assertRaisesRegex(SystemExit, "configuration mismatch"):
            verify("image", "sha256:" + hashlib.sha256(config).hexdigest())


if __name__ == "__main__":
    unittest.main()
