from __future__ import annotations

import hashlib
import logging
import re
import time
from dataclasses import dataclass
from datetime import datetime, timezone
from typing import Any, Optional
from zoneinfo import ZoneInfo

import httpx

from status_logic import TelemetrySlice

logger = logging.getLogger("smartess.dessmonitor")

DEFAULT_COMPANY_KEY = "bnrl_frRFjEz8Mkn"
ERR_SUCCESS = 0
AUTH_ERROR_CODES = {12, 13, 260, 261}  # Token invalid / expired in Dessmonitor API


class DessmonitorError(RuntimeError):
    """Raised when Dessmonitor API fails or returns unexpected payload."""


@dataclass
class DeviceIdentifier:
    pn: str
    sn: str
    devcode: str
    devaddr: str
    alias: str = ""


def _sha1_hex(value: str) -> str:
    return hashlib.sha1(value.encode("utf-8")).hexdigest()


def build_auth_signature(
    *,
    salt: str,
    password_sha1: str,
    username: str,
    company_key: str = DEFAULT_COMPANY_KEY,
    source: str = "1",
) -> tuple[str, str]:
    """
    Builds Dessmonitor `authSource` action string and SHA-1 signature.
    Formula: SHA1(salt + SHA1(password) + "&action=authSource&usr=...&source=1&company-key=...")
    """
    action_tail = (
        f"&action=authSource&usr={username}&source={source}&company-key={company_key}"
    )
    sign = _sha1_hex(f"{salt}{password_sha1}{action_tail}")
    return sign, action_tail


def build_api_signature(
    *,
    salt: str,
    secret: str,
    token: str,
    params: dict[str, Any],
) -> tuple[str, str]:
    """
    Builds SHA-1 signature and exact query tail for authenticated Dessmonitor actions.
    Formula: SHA1(salt + secret + token + "&action=...&key2=val2...")
    """
    ordered_items: list[tuple[str, str]] = []
    if "action" in params and params["action"] is not None:
        ordered_items.append(("action", str(params["action"])))
    for k, v in params.items():
        if k != "action" and v is not None and str(v) != "":
            ordered_items.append((k, str(v)))

    action_tail = "&" + "&".join(f"{k}={v}" for k, v in ordered_items)
    sign = _sha1_hex(f"{salt}{secret}{token}{action_tail}")
    return sign, action_tail


def _parse_numeric(raw_val: Any, unit: str = "") -> Optional[float]:
    if raw_val is None:
        return None
    if isinstance(raw_val, (int, float)):
        val = float(raw_val)
    else:
        text = str(raw_val).strip().replace(",", ".")
        if not text or text.lower() in {"null", "none", "n/a", "--", "-"}:
            return None
        match = re.search(r"[-+]?\d+(?:\.\d+)?", text)
        if not match:
            return None
        val = float(match.group(0))

    unit_norm = unit.strip().lower()
    if unit_norm in {"kw", "kva"}:
        val *= 1000.0
    return val


def _parse_timestamp(raw_ts: Any, tz: ZoneInfo) -> Optional[datetime]:
    if raw_ts is None:
        return None
    if isinstance(raw_ts, (int, float)):
        epoch = float(raw_ts)
        if epoch > 1e12:
            epoch /= 1000.0
        return datetime.fromtimestamp(epoch, tz=tz)

    text = str(raw_ts).strip()
    if not text:
        return None

    if text.isdigit():
        epoch = float(text)
        if epoch > 1e12:
            epoch /= 1000.0
        return datetime.fromtimestamp(epoch, tz=tz)

    for fmt in (
        "%Y-%m-%d %H:%M:%S",
        "%Y-%m-%d %H:%M",
        "%Y/%m/%d %H:%M:%S",
        "%Y-%m-%dT%H:%M:%S",
    ):
        try:
            naive = datetime.strptime(text, fmt)
            return naive.replace(tzinfo=tz)
        except ValueError:
            continue

    try:
        parsed = datetime.fromisoformat(text.replace("Z", "+00:00"))
        if parsed.tzinfo is None:
            return parsed.replace(tzinfo=tz)
        return parsed.astimezone(tz)
    except ValueError:
        return None


@dataclass
class _ParamEntry:
    par_id: str
    title: str
    value: float
    unit: str


def extract_telemetry_from_payload(
    payload_dat: Any,
    *,
    fallback_ts: Optional[datetime] = None,
    tz: Optional[ZoneInfo] = None,
) -> TelemetrySlice:
    """
    Parses Dessmonitor `querySPDeviceLastData` or `queryDeviceLastData` `dat` object
    for Voltronic / Eybond / Daxtromn / Anenji (AGH-8.2KW-PLUS Dual MPPT) hybrid inverters.
    """
    target_tz = tz or ZoneInfo("Europe/Kyiv")
    entries: list[_ParamEntry] = []
    detected_ts: Optional[datetime] = None

    def _collect_item(item: dict[str, Any], category_prefix: str = "") -> None:
        nonlocal detected_ts
        for ts_key in ("gts", "ts", "time", "updateTime", "lastUpdateTime"):
            if ts_key in item and detected_ts is None:
                detected_ts = _parse_timestamp(item.get(ts_key), target_tz)

        par_id = str(item.get("id") or item.get("key") or category_prefix).strip().lower()
        title = str(
            item.get("par") or item.get("title") or item.get("name") or par_id
        ).strip().lower()
        unit = str(item.get("unit") or "").strip()
        num = _parse_numeric(item.get("val"), unit)
        if num is not None:
            entries.append(_ParamEntry(par_id=par_id, title=title, value=num, unit=unit.lower()))

    if isinstance(payload_dat, dict):
        for ts_key in ("gts", "ts", "time", "updateTime", "lastUpdateTime"):
            if ts_key in payload_dat and detected_ts is None:
                detected_ts = _parse_timestamp(payload_dat.get(ts_key), target_tz)

        pars = payload_dat.get("pars")
        if isinstance(pars, dict):
            for cat_key, cat_items in pars.items():
                if isinstance(cat_items, list):
                    for item in cat_items:
                        if isinstance(item, dict):
                            _collect_item(item, category_prefix=str(cat_key))
        elif isinstance(pars, list):
            for item in pars:
                if isinstance(item, dict):
                    _collect_item(item)
        else:
            # Flat key-value fallback
            for k, v in payload_dat.items():
                if isinstance(v, (int, float, str)):
                    num = _parse_numeric(v)
                    if num is not None:
                        entries.append(_ParamEntry(par_id=k.lower(), title=k.lower(), value=num, unit=""))
    elif isinstance(payload_dat, list):
        for item in payload_dat:
            if isinstance(item, dict):
                _collect_item(item)

    grid_v: Optional[float] = None
    pv_total_w: Optional[float] = None
    pv_channels: dict[str, float] = {}
    load_active_w: Optional[float] = None
    load_apparent_va: Optional[float] = None
    bat_v: Optional[float] = None
    bat_soc: Optional[float] = None

    for e in entries:
        label = f"{e.par_id} {e.title}"

        # 1. Grid Voltage (V)
        if grid_v is None and (
            any(
                kw in label
                for kw in (
                    "grid voltage",
                    "ac input voltage",
                    "mains voltage",
                    "utility voltage",
                    "line voltage",
                    "input voltage",
                    "gd_ac_input_voltage",
                    "grid_v",
                )
            )
            and "pv" not in label
            and "output" not in label
            and "battery" not in label
            and e.unit in ("", "v", "в")
        ):
            grid_v = e.value

        # 2. PV Power (W) - handles single total AND Dual MPPT (PV1 + PV2)
        if "pv" in label or "solar" in label:
            is_power = ("power" in label or "pv_w" in label or e.unit in ("w", "kw", "вт", "квт")) and (
                "voltage" not in label
                and "current" not in label
                and "energy" not in label
                and "today" not in label
                and "total energy" not in label
                and e.unit not in ("v", "a", "kwh", "wh")
            )
            if is_power:
                ch_match = re.search(r"pv\s*([1234])", label)
                if ch_match:
                    ch_key = ch_match.group(1)
                    pv_channels[ch_key] = max(pv_channels.get(ch_key, 0.0), e.value)
                else:
                    pv_total_w = max(pv_total_w or 0.0, e.value)

        # 3. Load Active Power (W)
        if (
            any(
                kw in label
                for kw in (
                    "output active power",
                    "ac output active power",
                    "load active power",
                    "load power",
                    "active load",
                    "consumption power",
                    "bc_load_active_power",
                    "load_w",
                )
            )
            and "percent" not in label
            and e.unit not in ("%", "v", "a", "hz", "kwh")
        ):
            load_active_w = e.value
        elif (
            load_apparent_va is None
            and any(
                kw in label
                for kw in (
                    "output apparent power",
                    "ac output apparent power",
                    "load apparent power",
                    "ac output power",
                )
            )
            and e.unit in ("", "va", "kva", "w", "kw")
        ):
            load_apparent_va = e.value

        # 4. Battery Voltage (V)
        if bat_v is None and (
            any(
                kw in label
                for kw in (
                    "battery voltage",
                    "batt voltage",
                    "bat voltage",
                    "bt_battery_voltage",
                    "bat_v",
                )
            )
            and "scc" not in label
            and e.unit in ("", "v", "в")
        ):
            bat_v = e.value

        # 5. Battery SOC (%)
        if bat_soc is None and (
            any(
                kw in label
                for kw in (
                    "battery capacity",
                    "battery soc",
                    "state of charge",
                    "batt capacity",
                    "bt_battery_capacity",
                    "bat_soc",
                )
            )
            and e.unit in ("", "%")
            and "ah" not in e.unit
        ):
            bat_soc = e.value

    pv_sum_channels = sum(pv_channels.values()) if pv_channels else 0.0
    pv_w = max(pv_total_w or 0.0, pv_sum_channels)
    load_w = load_active_w if load_active_w is not None else (load_apparent_va or 0.0)

    final_ts = (
        detected_ts
        or fallback_ts
        or datetime.now(tz=target_tz)
    )
    if final_ts.tzinfo is None:
        final_ts = final_ts.replace(tzinfo=target_tz)

    return TelemetrySlice(
        grid_v=grid_v or 0.0,
        pv_w=pv_w,
        load_w=load_w,
        bat_v=bat_v or 0.0,
        bat_soc=bat_soc,
        last_update_ts=final_ts,
    )


class DessmonitorClient:
    """
    Async client for SmartESS / Dessmonitor public API.
    Handles SHA-1 session authentication, device discovery, and latest telemetry retrieval.
    """

    def __init__(
        self,
        *,
        base_url: str = "https://api.dessmonitor.com/public/",
        username: str = "",
        password: str = "",
        company_key: str = DEFAULT_COMPANY_KEY,
        token: Optional[str] = None,
        secret: Optional[str] = None,
        pn: Optional[str] = None,
        sn: Optional[str] = None,
        devcode: Optional[str] = None,
        devaddr: Optional[str] = None,
        tz_name: str = "Europe/Kyiv",
        timeout_seconds: float = 12.0,
        http_client: Optional[httpx.AsyncClient] = None,
    ) -> None:
        self.base_url = base_url if base_url.endswith("/") else f"{base_url}/"
        self.username = username.strip()
        self.password = password
        self.company_key = company_key.strip() or DEFAULT_COMPANY_KEY
        self._token: Optional[str] = token.strip() if token else None
        self._secret: Optional[str] = secret.strip() if secret else None
        self._token_expires_at: float = float("inf") if (self._token and self._secret) else 0.0

        self._configured_device: Optional[DeviceIdentifier] = (
            DeviceIdentifier(
                pn=pn.strip(),
                sn=sn.strip(),
                devcode=str(devcode).strip(),
                devaddr=str(devaddr or "1").strip(),
            )
            if (pn and sn and devcode)
            else None
        )
        self._target_sn: Optional[str] = sn.strip() if sn else None
        self._target_pn: Optional[str] = pn.strip() if pn else None

        try:
            self.tz = ZoneInfo(tz_name)
        except Exception:
            self.tz = ZoneInfo("UTC")

        self.timeout_seconds = timeout_seconds
        self._external_client = http_client

    def _get_salt(self) -> str:
        return str(int(time.time() * 1000))

    async def authenticate(self, client: httpx.AsyncClient) -> None:
        if not self.username or not self.password:
            raise DessmonitorError(
                "Missing DESS_USERNAME / DESS_PASSWORD (or DESS_TOKEN / DESS_SECRET) credentials."
            )

        salt = self._get_salt()
        pwd_sha1 = _sha1_hex(self.password)
        sign, action_tail = build_auth_signature(
            salt=salt,
            password_sha1=pwd_sha1,
            username=self.username,
            company_key=self.company_key,
        )
        url = f"{self.base_url}?sign={sign}&salt={salt}{action_tail}"
        resp = await client.get(url)
        resp.raise_for_status()
        body = resp.json()

        err = body.get("err")
        if err != ERR_SUCCESS:
            desc = body.get("desc") or "Unknown auth error"
            raise DessmonitorError(f"Dessmonitor authSource failed (err={err}): {desc}")

        dat = body.get("dat") or {}
        token = dat.get("token")
        secret = dat.get("secret")
        if not token or not secret:
            raise DessmonitorError("Dessmonitor authSource response did not include token/secret.")

        expire_sec = int(dat.get("expire") or 604800)
        self._token = str(token)
        self._secret = str(secret)
        self._token_expires_at = time.time() + max(60, expire_sec - 120)
        logger.info("Authenticated with Dessmonitor API successfully.")

    async def _ensure_authenticated(self, client: httpx.AsyncClient) -> None:
        if not self._token or not self._secret or time.time() >= self._token_expires_at:
            await self.authenticate(client)

    async def _signed_request(
        self,
        client: httpx.AsyncClient,
        params: dict[str, Any],
        *,
        allow_reauth: bool = True,
    ) -> dict[str, Any]:
        await self._ensure_authenticated(client)
        assert self._token and self._secret

        salt = self._get_salt()
        sign, action_tail = build_api_signature(
            salt=salt,
            secret=self._secret,
            token=self._token,
            params=params,
        )
        url = f"{self.base_url}?sign={sign}&salt={salt}&token={self._token}{action_tail}"
        resp = await client.get(url)
        resp.raise_for_status()
        body = resp.json()

        err = body.get("err")
        if err in AUTH_ERROR_CODES and allow_reauth and self.username and self.password:
            logger.warning("Dessmonitor token expired (err=%s); re-authenticating...", err)
            await self.authenticate(client)
            return await self._signed_request(client, params, allow_reauth=False)

        if err != ERR_SUCCESS:
            desc = body.get("desc") or "API error"
            raise DessmonitorError(
                f"Dessmonitor action '{params.get('action')}' failed (err={err}): {desc}"
            )
        return body

    async def _discover_device_and_timestamp(
        self, client: httpx.AsyncClient
    ) -> tuple[DeviceIdentifier, Optional[datetime]]:
        body = await self._signed_request(
            client,
            {
                "action": "webQueryDeviceEs",
                "page": "0",
                "pagesize": "20",
                "source": "1",
            },
        )
        dat = body.get("dat") or {}
        devices = dat.get("device") if isinstance(dat, dict) else None
        if not isinstance(devices, list) or not devices:
            if self._configured_device:
                return self._configured_device, None
            raise DessmonitorError("No inverter devices found on this SmartESS/Dessmonitor account.")

        selected: Optional[dict[str, Any]] = None
        for dev in devices:
            if not isinstance(dev, dict):
                continue
            if self._target_sn and str(dev.get("sn")) == self._target_sn:
                selected = dev
                break
            if self._target_pn and str(dev.get("pn")) == self._target_pn:
                selected = dev
                break

        if selected is None:
            # Prefer online devices (status == 0 or 1 depending on firmware, non-offline)
            online_devs = [d for d in devices if isinstance(d, dict) and d.get("status") != 1]
            selected = online_devs[0] if online_devs else devices[0]

        device = DeviceIdentifier(
            pn=str(selected.get("pn") or ""),
            sn=str(selected.get("sn") or ""),
            devcode=str(selected.get("devcode") or ""),
            devaddr=str(selected.get("devaddr") or "1"),
            alias=str(selected.get("devalias") or ""),
        )
        if not (device.pn and device.sn and device.devcode):
            raise DessmonitorError(f"Incomplete device identifiers from webQueryDeviceEs: {selected}")

        dev_ts: Optional[datetime] = None
        for ts_field in ("gts", "lastUpdateTime", "updateTime", "ts"):
            if ts_field in selected:
                dev_ts = _parse_timestamp(selected.get(ts_field), self.tz)
                if dev_ts:
                    break

        return device, dev_ts

    async def fetch_latest_telemetry(self) -> TelemetrySlice:
        if self._external_client is not None:
            return await self._fetch_with_client(self._external_client)

        async with httpx.AsyncClient(timeout=self.timeout_seconds, follow_redirects=True) as client:
            return await self._fetch_with_client(client)

    async def _fetch_with_client(self, client: httpx.AsyncClient) -> TelemetrySlice:
        device: Optional[DeviceIdentifier] = self._configured_device
        device_ts: Optional[datetime] = None

        try:
            discovered_device, device_ts = await self._discover_device_and_timestamp(client)
            if device is None:
                device = discovered_device
        except DessmonitorError:
            if device is None:
                raise

        assert device is not None

        # Primary query: categorized SP device telemetry (`querySPDeviceLastData`)
        base_device_params = {
            "devaddr": device.devaddr,
            "devcode": device.devcode,
            "i18n": "en_US",
            "pn": device.pn,
            "sn": device.sn,
            "source": "1",
        }

        try:
            body = await self._signed_request(
                client,
                {"action": "querySPDeviceLastData", **base_device_params},
            )
            dat = body.get("dat")
        except DessmonitorError as exc:
            logger.warning("querySPDeviceLastData failed (%s), trying queryDeviceLastData...", exc)
            body = await self._signed_request(
                client,
                {"action": "queryDeviceLastData", **base_device_params},
            )
            dat = body.get("dat")

        return extract_telemetry_from_payload(dat, fallback_ts=device_ts, tz=self.tz)
