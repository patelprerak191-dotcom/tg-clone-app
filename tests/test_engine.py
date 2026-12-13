import base64
import hashlib
import hmac
import json
import os
import sys
import tempfile
import time
import unittest

sys.path.insert(0, os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "python")))

from utils import (
    apply_caption_rules,
    apply_filename_template,
    mask_sensitive,
    sanitize_filename,
)
from storage import AppStorage
from license import LicenseManager


def _sign(payload: dict, secret: str) -> str:
    b64 = base64.b64encode(json.dumps(payload).encode("utf-8")).decode("utf-8")
    sig = hmac.new(secret.encode("utf-8"), b64.encode("utf-8"), hashlib.sha256).hexdigest()
    return f"{b64}.{sig}"


class TestOTGramEngine(unittest.TestCase):
    def test_caption_cleaner_and_branding(self):
        rules = {
            "strip_mentions": True,
            "strip_links": True,
            "find_text": "OldBrand",
            "replace_text": "oT gram",
            "footer": "Join @MyOfficialChannel",
        }
        raw = "Lecture 01 by @teacher https://t.me/secret/123 OldBrand Notes"
        cleaned = apply_caption_rules(raw, rules, is_media=True)
        self.assertNotIn("@teacher", cleaned)
        self.assertNotIn("https://t.me", cleaned)
        self.assertIn("oT gram Notes", cleaned)
        self.assertTrue(cleaned.endswith("Join @MyOfficialChannel"))

    def test_filename_template_and_sanitizer(self):
        name = apply_filename_template("{chat}_{id}_{name}", "Physics: Part 1?.mkv", "JEE Batch", 42, ".mp4")
        self.assertEqual(name, "JEE Batch_42_Physics_ Part 1_.mkv")
        safe = sanitize_filename("bad/name*with|chars", "fallback.mp4", ".mp4")
        self.assertEqual(safe, "bad_name_with_chars.mp4")

    def test_pii_masking(self):
        raw = "User +919876543210 activated token OTG-AB12CD34"
        masked = mask_sensitive(raw)
        self.assertNotIn("9876543", masked)
        self.assertNotIn("AB12CD34", masked)
        self.assertIn("+91****210", masked)
        self.assertIn("OTG-****", masked)

    def test_sqlite_storage_dedupe_and_tasks(self):
        with tempfile.TemporaryDirectory() as tmp:
            db_file = os.path.join(tmp, "test.db")
            st = AppStorage(db_file)
            self.assertFalse(st.is_media_seen("doc_999"))
            st.mark_media_seen("doc_999", "-100123")
            self.assertTrue(st.is_media_seen("doc_999"))
            self.assertEqual(st.count_seen_media("-100123"), 1)
            st.clear_seen_media("-100123")
            self.assertFalse(st.is_media_seen("doc_999"))

            st.upsert_task({
                "id": "t1",
                "title": "Test Clone",
                "source_id": -1001,
                "dest_id": -1002,
                "dest_title": "Dest",
                "status": "running",
                "total_count": 10,
                "copied_count": 4,
                "failed_ids": [5, 6],
                "last_msg_id": 6,
                "payload": {"mode": "no_topics"},
            })
            loaded = st.get_task("t1")
            self.assertEqual(loaded["copied_count"], 4)
            self.assertEqual(loaded["failed_ids"], [5, 6])

    def test_signed_license_and_offline_grace(self):
        with tempfile.TemporaryDirectory() as tmp:
            st = AppStorage(os.path.join(tmp, "lic.db"))
            secret = "unit_test_signing_secret_2026"
            lm = LicenseManager(st, "", secret, "DEV-123456", "Pixel")

            now = int(time.time())
            valid_blob = _sign(
                {
                    "token": "OTG-TEST1234",
                    "device_id": "DEV-123456",
                    "label": "30 Days",
                    "exp_ts": now + 86400,
                    "iat_ts": now,
                    "grace_until": now + 48 * 3600,
                },
                secret,
            )
            st.set_setting("signed_license_blob", valid_blob)
            self.assertTrue(lm.is_licensed())

            tampered = valid_blob[:-4] + "0000"
            st.set_setting("signed_license_blob", tampered)
            self.assertFalse(lm.is_licensed())

            wrong_dev = _sign(
                {
                    "token": "OTG-TEST1234",
                    "device_id": "DEV-OTHER",
                    "label": "30 Days",
                    "exp_ts": now + 86400,
                    "iat_ts": now,
                    "grace_until": now + 48 * 3600,
                },
                secret,
            )
            st.set_setting("signed_license_blob", wrong_dev)
            self.assertFalse(lm.is_licensed())


if __name__ == "__main__":
    unittest.main()
