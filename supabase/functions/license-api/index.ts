// Supabase Edge Function: supabase/functions/license-api/index.ts
// Deploy with: supabase functions deploy license-api --no-verify-jwt
// Required Secrets:
//   SUPABASE_URL, SUPABASE_SERVICE_ROLE_KEY, SUPABASE_ANON_KEY, LICENSE_SIGNING_SECRET, ADMIN_EMAIL

import { serve } from "https://deno.land/std@0.208.0/http/server.ts";
import { createClient } from "https://esm.sh/@supabase/supabase-js@2.45.0";

const corsHeaders = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "authorization, x-client-info, apikey, content-type",
  "Access-Control-Allow-Methods": "POST, OPTIONS",
};

function jsonResp(body: Record<string, unknown>, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { ...corsHeaders, "Content-Type": "application/json" },
  });
}

async function signLicensePayload(payload: Record<string, unknown>, secret: string): Promise<string> {
  const enc = new TextEncoder();
  const key = await crypto.subtle.importKey(
    "raw",
    enc.encode(secret),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"],
  );
  const rawJson = JSON.stringify(payload);
  const b64Payload = btoa(unescape(encodeURIComponent(rawJson)));
  const sigBuf = await crypto.subtle.sign("HMAC", key, enc.encode(b64Payload));
  const sigHex = Array.from(new Uint8Array(sigBuf))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
  return `${b64Payload}.${sigHex}`;
}

serve(async (req) => {
  if (req.method === "OPTIONS") {
    return new Response("ok", { headers: corsHeaders });
  }
  if (req.method !== "POST") {
    return jsonResp({ ok: false, code: "METHOD_NOT_ALLOWED", message: "POST required" }, 405);
  }

  const sbUrl = Deno.env.get("SUPABASE_URL") ?? "";
  const serviceKey = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY") ?? "";
  const signingSecret = Deno.env.get("LICENSE_SIGNING_SECRET") ?? "";
  const anonKey = Deno.env.get("SUPABASE_ANON_KEY") ?? "";
  const adminEmail = (Deno.env.get("ADMIN_EMAIL") ?? "").trim().toLowerCase();

  if (!sbUrl || !serviceKey || !signingSecret) {
    return jsonResp({ ok: false, code: "SERVER_MISCONFIG", message: "Server secrets not configured" }, 500);
  }

  const supabase = createClient(sbUrl, serviceKey);
  const url = new URL(req.url);
  const action = url.pathname.split("/").pop() || "";
  const body = await req.json().catch(() => ({}));
  const now = new Date();
  const nowTs = Math.floor(now.getTime() / 1000);

  // ---------------- PUBLIC CLIENT ENDPOINTS ----------------
  if (action === "activate") {
    const token = String(body.token || "").trim().toUpperCase();
    const deviceId = String(body.device_id || "").trim();
    const deviceName = String(body.device_name || "Android").trim().slice(0, 80);

    if (!token || !deviceId) {
      return jsonResp({ ok: false, code: "INVALID_INPUT", message: "Token and device_id required" }, 400);
    }

    const { data: row, error } = await supabase
      .from("app_licenses")
      .select("*")
      .eq("token", token)
      .maybeSingle();

    if (error || !row) {
      return jsonResp({ ok: false, code: "INVALID_TOKEN", message: "Invalid license token" }, 404);
    }
    if (row.is_revoked) {
      return jsonResp({ ok: false, code: "TOKEN_REVOKED", message: "Token has been revoked by admin" }, 403);
    }
    if (row.device_id && row.device_id !== deviceId) {
      return jsonResp({
        ok: false,
        code: "DEVICE_LOCKED",
        message: `Token is already locked to another device (${row.device_name || "registered phone"})`,
      }, 403);
    }

    let expTs = 0;
    let expIso: string | null = row.expires_at;
    if (row.device_id === deviceId) {
      expTs = expIso ? Math.floor(new Date(expIso).getTime() / 1000) : 0;
      if (expTs > 0 && nowTs >= expTs) {
        return jsonResp({ ok: false, code: "TOKEN_EXPIRED", message: "License token has expired" }, 403);
      }
      await supabase
        .from("app_licenses")
        .update({ last_checked_at: now.toISOString(), reset_requested: false })
        .eq("token", token);
    } else {
      const durHours = Number(row.duration_hours || 0);
      if (durHours > 0) {
        const expDate = new Date(now.getTime() + durHours * 3600 * 1000);
        expIso = expDate.toISOString();
        expTs = Math.floor(expDate.getTime() / 1000);
      } else {
        expIso = null;
        expTs = 0;
      }

      // Free any old row bound to this same device_id before locking new token
      await supabase
        .from("app_licenses")
        .update({ device_id: null, device_name: "" })
        .eq("device_id", deviceId);

      const { data: updated, error: upErr } = await supabase
        .from("app_licenses")
        .update({
          device_id: deviceId,
          device_name: deviceName,
          activated_at: now.toISOString(),
          last_checked_at: now.toISOString(),
          expires_at: expIso,
          reset_requested: false,
        })
        .eq("token", token)
        .is("device_id", null)
        .select()
        .maybeSingle();

      if (upErr || !updated) {
        return jsonResp({ ok: false, code: "LOCK_CONFLICT", message: "Token locked by another device" }, 409);
      }
    }

    const graceUntil = nowTs + 48 * 3600; // 48h offline grace window
    const signedBlob = await signLicensePayload(
      {
        token,
        device_id: deviceId,
        label: row.label || "Pro Plan",
        exp_ts: expTs,
        iat_ts: nowTs,
        grace_until: graceUntil,
      },
      signingSecret,
    );

    return jsonResp({
      ok: true,
      code: "ACTIVATED",
      message: "Device activated",
      data: {
        signed_license: signedBlob,
        expiry: expTs,
        label: row.label || "Pro Plan",
        grace_until: graceUntil,
      },
    });
  }

  if (action === "check") {
    const token = String(body.token || "").trim().toUpperCase();
    const deviceId = String(body.device_id || "").trim();
    if (!deviceId) {
      return jsonResp({ ok: false, code: "INVALID_INPUT", message: "device_id required" }, 400);
    }

    let query = supabase.from("app_licenses").select("*").eq("device_id", deviceId);
    if (token) {
      query = query.eq("token", token);
    }
    const { data: rows } = await query;
    const valid = (rows || []).find((r) => {
      if (r.is_revoked) return false;
      const e = r.expires_at ? Math.floor(new Date(r.expires_at).getTime() / 1000) : 0;
      return e === 0 || nowTs < e;
    });

    if (!valid) {
      return jsonResp({ ok: false, code: "LICENSE_INVALID", message: "No active license for this device" }, 403);
    }

    const expTs = valid.expires_at ? Math.floor(new Date(valid.expires_at).getTime() / 1000) : 0;
    const graceUntil = nowTs + 48 * 3600;
    await supabase
      .from("app_licenses")
      .update({ last_checked_at: now.toISOString() })
      .eq("token", valid.token);

    const signedBlob = await signLicensePayload(
      {
        token: valid.token,
        device_id: deviceId,
        label: valid.label || "Pro Plan",
        exp_ts: expTs,
        iat_ts: nowTs,
        grace_until: graceUntil,
      },
      signingSecret,
    );

    return jsonResp({
      ok: true,
      code: "ACTIVE",
      message: "License active",
      data: {
        signed_license: signedBlob,
        expiry: expTs,
        label: valid.label || "Pro Plan",
        grace_until: graceUntil,
      },
    });
  }

  if (action === "request-reset") {
    const token = String(body.token || "").trim().toUpperCase();
    const deviceId = String(body.device_id || "").trim();
    if (!token) {
      return jsonResp({ ok: false, code: "INVALID_INPUT", message: "Token required" }, 400);
    }
    await supabase
      .from("app_licenses")
      .update({ reset_requested: true })
      .eq("token", token);
    return jsonResp({ ok: true, code: "RESET_REQUESTED", message: "Device reset request logged for admin" });
  }

  // ---------------- ADMIN-ONLY ENDPOINTS (Separate Web Panel) ----------------
  if (action.startsWith("admin-")) {
    const authHdr = req.headers.get("authorization") || "";
    const bearer = authHdr.replace(/^Bearer\s+/i, "").trim();
    if (!bearer || !anonKey || !adminEmail) {
      return jsonResp({ ok: false, code: "ADMIN_AUTH_NOT_CONFIGURED", message: "Admin authentication is not configured" }, 503);
    }
    const authClient = createClient(sbUrl, anonKey, { auth: { persistSession: false, autoRefreshToken: false } });
    const { data: authData, error: authError } = await authClient.auth.getUser(bearer);
    const signedInEmail = (authData.user?.email ?? "").trim().toLowerCase();
    if (authError || !authData.user || signedInEmail !== adminEmail) {
      return jsonResp({ ok: false, code: "UNAUTHORIZED", message: "This Supabase account is not authorized as app admin" }, 403);
    }

    if (action === "admin-create") {
      const hours = Number(body.duration_hours || 0);
      const label = String(body.label || (hours === 0 ? "Lifetime" : `${hours}h Plan`)).trim();
      const chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
      let rand = "";
      const arr = new Uint8Array(8);
      crypto.getRandomValues(arr);
      for (const b of arr) rand += chars[b % chars.length];
      const newTok = `OTG-${rand}`;

      const { data, error } = await supabase
        .from("app_licenses")
        .insert({ token: newTok, duration_hours: hours, label, is_revoked: false })
        .select()
        .single();
      if (error) return jsonResp({ ok: false, code: "DB_ERROR", message: error.message }, 500);
      return jsonResp({ ok: true, code: "CREATED", message: `Created ${newTok}`, data });
    }

    if (action === "admin-list") {
      const { data, error } = await supabase
        .from("app_licenses")
        .select("*")
        .order("created_at", { ascending: false })
        .limit(100);
      if (error) return jsonResp({ ok: false, code: "DB_ERROR", message: error.message }, 500);
      return jsonResp({ ok: true, code: "OK", message: "Loaded", data });
    }

    if (action === "admin-manage") {
      const token = String(body.token || "").trim().toUpperCase();
      const op = String(body.op || "").trim().toLowerCase();
      if (!token) return jsonResp({ ok: false, code: "INVALID_INPUT", message: "Token required" }, 400);

      if (op === "reset_device") {
        await supabase
          .from("app_licenses")
          .update({ device_id: null, device_name: "", reset_requested: false })
          .eq("token", token);
      } else if (op === "revoke") {
        await supabase.from("app_licenses").update({ is_revoked: true }).eq("token", token);
      } else if (op === "unrevoke") {
        await supabase.from("app_licenses").update({ is_revoked: false }).eq("token", token);
      } else if (op === "delete") {
        await supabase.from("app_licenses").delete().eq("token", token);
      } else {
        return jsonResp({ ok: false, code: "INVALID_OP", message: "Unknown op" }, 400);
      }
      return jsonResp({ ok: true, code: "UPDATED", message: `Updated ${token} (${op})` });
    }
  }

  return jsonResp({ ok: false, code: "NOT_FOUND", message: "Unknown endpoint" }, 404);
});
