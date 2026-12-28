"""Windows DPAPI round-trip and envelope tests for local collector state."""
from pathlib import Path
import sys
import unittest

if __name__ == "__main__":
    sys.path.insert(0, str(Path(__file__).resolve().parent))

import local_protection


@unittest.skipUnless(sys.platform == "win32", "Windows DPAPI required")
class LocalProtectionTests(unittest.TestCase):
    def test_bytes_roundtrip_is_user_and_entropy_bound(self):
        entropy = b"PoolGuardCollector/test/v1"
        sealed = local_protection.protect("群消息 body\u0000".encode(), entropy)
        self.assertEqual(local_protection.unprotect(sealed, entropy), "群消息 body\u0000".encode())
        with self.assertRaises(OSError):
            local_protection.unprotect(sealed, b"wrong-entropy")
        tampered = bytearray(sealed)
        tampered[len(tampered) // 2] ^= 1
        with self.assertRaises(OSError):
            local_protection.unprotect(bytes(tampered), entropy)

    def test_text_envelope_accepts_legacy_plaintext(self):
        entropy = b"PoolGuardCollector/test/v1"
        sealed = local_protection.seal_text("测试正文", entropy)
        self.assertTrue(local_protection.is_sealed_text(sealed))
        self.assertEqual(local_protection.unseal_text(sealed, entropy), "测试正文")
        self.assertFalse(local_protection.is_sealed_text("legacy-json"))
        self.assertEqual(local_protection.unseal_text("legacy-json", entropy), "legacy-json")
        with self.assertRaises(ValueError):
            local_protection.unseal_text(local_protection.MAGIC + "not-base64!", entropy)


if __name__ == "__main__":
    unittest.main()
