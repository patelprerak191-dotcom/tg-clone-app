import base64
import hashlib
import hmac
import json
import time
import urllib.error
import urllib.request
from email.utils import parsedate_to_datetime


class LicenseManager:
    def __init__(self, storage, api_url: str, signing_secret: str, device_id: str, device_name: str):
        self.storage = storage
        self.api_url = (api_url or "").strip().rstrip("/")
        self.signing_secret = (signing_secret or "").strip()
        self.device_id = (device_id or "").strip()
        self.device_name = (device_name or "Android").strip()
        self.server_time_offset = 0.0

    def now_ts(self) -> int:
        return int(time.time() + self.server_time_offset)

    def verify_signed_blob(self, signed_blob: str):
        """
        Verifies HMAC-SHA256 signed license blob (`<b64_payload>.<hex_sig>`).
        Ensures token is bound to `self.device_id` and checks expiry + 48h offline grace.
        """
        if not signed_blob or "." not in signed_blob or not self.signing_secret:
            return False, None, "Invalid signature"
        try:
            b64_part, sig_hex = signed_blob.split(".", 1)
            expected_sig = hmac.new(
                self.signing_secret.encode("utf-8"),
                b64_part.encode("utf-8"),
                hashlib.sha256,
            ).hexdigest()
            if not hmac.compare_digest(expected_sig, sig_hex.strip().lower()):
                return False, None, "License signature tamper detected"

            raw_json = base64.b64decode(b64_part).decode("utf-8")
            payload = json.loads(raw_json)
            if payload.get("device_id") != self.device_id:
                return False, None, "Device ID mismatch"

            now = self.now_ts()
            exp_ts = int(payload.get("exp_ts") or 0)
            if exp_ts > 0 and now >= exp_ts:
                return False, payload, "License expired"

            grace_until = int(payload.get("grace_until") or 0)
            if grace_until > 0 and now >= grace_until:
                return False, payload, "Offline grace period expired — connect to internet"

            return True, payload, "Valid"
        except Exception as e:
            return False, None, f"Blob parse error: {e}"

    def is_licensed(self) -> bool:
        blob = self.storage.get_setting("signed_license_blob", "")
        ok, _, _ = self.verify_signed_blob(blob)
        return ok

    def get_license_summary(self) -> dict:
        blob = self.storage.get_setting("signed_license_blob", "")
        ok, payload, reason = self.verify_signed_blob(blob)
        if not ok or not payload:
            return {
                "licensed": False,
                "status_text": f"Locked ({reason})",
                "plan_label": "Unactivated",
                "expiry_ts": 0,
                "expiring_soon": False,
                "offline_grace_hours": 0,
                "token": "",
            }
        now = self.now_ts()
        exp_ts = int(payload.get("exp_ts") or 0)
        grace_until = int(payload.get("grace_until") or 0)
        grace_rem_h = max(0, (grace_until - now) // 3600) if grace_until > 0 else 48
        expiring_soon = bool(exp_ts > 0 and (exp_ts - now) <= 3 * 86400)

        if exp_ts <= 0:
            rem_txt = "Lifetime Active"
        else:
            rem = max(0, exp_ts - now)
            days = rem // 86400
            hours = (rem % 86400) // 3600
            mins = (rem % 3600) // 60
            if days > 0:
                rem_txt = f"{days}d {hours}h left"
            elif hours > 0:
                rem_txt = f"{hours}h {mins}m left"
            else:
                rem_txt = f"{mins}m left"

        return {
            "licensed": True,
            "status_text": f"{payload.get('label', 'Pro')} • {rem_txt}",
            "plan_label": payload.get("label", "Pro Plan"),
            "expiry_ts": exp_ts,
            "expiring_soon": expiring_soon,
            "offline_grace_hours": int(grace_rem_h),
            "token": payload.get("token", ""),
        }

    def _post_api(self, endpoint: str, body: dict) -> dict:
        if not self.api_url:
            raise RuntimeError("LICENSE_API_URL not configured in build")
        url = f"{self.api_url}/{endpoint.lstrip('/')}"
        req = urllib.request.Request(
            url,
            data=json.dumps(body).encode("utf-8"),
            headers={"Content-Type": "application/json"},
            method="POST",
        )
        try:
            with urllib.request.urlopen(req, timeout=15) as resp:
                date_hdr = resp.headers.get("Date")
                if date_hdr:
                    try:
                        srv_dt = parsedate_to_datetime(date_hdr)
                        self.server_time_offset = srv_dt.timestamp() - time.time()
                    except Exception:
                        pass
                return json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as e:
            raw = e.read().decode("utf-8", errors="ignore")
            try:
                return json.loads(raw)
            except Exception:
                raise RuntimeError(f"License server error ({e.code})")

    def activate_token(self, token_str: str):
        token = (token_str or "").strip().upper()
        if not token:
            return False, "INVALID_INPUT", "Please enter your license key"
        try:
            resp = self._post_api(
                "activate",
                {
                    "token": token,
                    "device_id": self.device_id,
                    "device_name": self.device_name,
                },
            )
            if not resp.get("ok"):
                return False, resp.get("code", "ACTIVATE_FAILED"), resp.get("message", "Activation failed")

            signed_blob = (resp.get("data") or {}).get("signed_license", "")
            ok, _, reason = self.verify_signed_blob(signed_blob)
            if not ok:
                return False, "BAD_SIGNATURE", f"Server signature verification failed: {reason}"

            self.storage.set_setting("signed_license_blob", signed_blob)
            summary = self.get_license_summary()
            self.storage.add_log(f"License activated: {summary['status_text']}")
            return True, "ACTIVATED", f"Activated! {summary['status_text']}"
        except Exception as e:
            return False, "NETWORK_ERROR", str(e)

    def sync_with_server(self):
        blob = self.storage.get_setting("signed_license_blob", "")
        ok, payload, reason = self.verify_signed_blob(blob)
        tok = payload.get("token", "") if payload else ""
        if not self.api_url:
            return ("active", "") if ok else ("none", "")
        try:
            resp = self._post_api("check", {"token": tok, "device_id": self.device_id})
            if resp.get("ok"):
                new_blob = (resp.get("data") or {}).get("signed_license", "")
                v_ok, _, _ = self.verify_signed_blob(new_blob)
                if v_ok:
                    self.storage.set_setting("signed_license_blob", new_blob)
                    return "active", self.get_license_summary()["status_text"]
            code = resp.get("code", "")
            if code in ("LICENSE_INVALID", "TOKEN_REVOKED", "TOKEN_EXPIRED"):
                self.storage.set_setting("signed_license_blob", "")
                return "expired", resp.get("message", "License revoked or expired")
        except Exception:
            # Offline: honor 48h signed grace period
            if ok:
                return "offline_grace", self.get_license_summary()["status_text"]
        return ("expired", reason) if blob else ("none", "")

    def request_device_reset(self, token_str: str):
        tok = (token_str or "").strip().upper()
        if not tok:
            summary = self.get_license_summary()
            tok = summary.get("token", "")
        if not tok:
            return False, "Enter your token first"
        try:
            resp = self._post_api("request-reset", {"token": tok, "device_id": self.device_id})
            return bool(resp.get("ok")), resp.get("message", "Request submitted")
        except Exception as e:
            return False, str(e)
