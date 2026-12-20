from __future__ import annotations

import asyncio
import base64
import hashlib
import logging
import os
import re
import time
from collections import OrderedDict
from dataclasses import dataclass
from datetime import datetime
from pathlib import Path
from typing import Any, Optional
from zoneinfo import ZoneInfo

import httpx
from dotenv import load_dotenv
from fastapi import FastAPI, Header, Query
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import HTMLResponse, PlainTextResponse
from pydantic import BaseModel, Field

from dessmonitor import DEFAULT_COMPANY_KEY, DessmonitorClient, DessmonitorError
from loe_outages import LoeOutageService, normalize_loe_group
from status_logic import PowerStatus, STATUS_META, TelemetrySlice, evaluate_status

load_dotenv()

_SENSITIVE_QUERY_RE = re.compile(r"((?:^|[?&])(?:pass|password)=)([^&\s]+)", re.IGNORECASE)


class RedactQueryPasswordFilter(logging.Filter):
    """Masks `pass=` / `password=` query parameters in Uvicorn access logs."""

    def filter(self, record: logging.LogRecord) -> bool:
        if record.args and isinstance(record.args, tuple):
            record.args = tuple(
                _SENSITIVE_QUERY_RE.sub(r"\1***", arg) if isinstance(arg, str) else arg
                for arg in record.args
            )
        if isinstance(record.msg, str):
            record.msg = _SENSITIVE_QUERY_RE.sub(r"\1***", record.msg)
        return True


logging.basicConfig(
    level=os.getenv("LOG_LEVEL", "INFO").upper(),
    format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
)
for _logger_name in ("uvicorn.access", "smartess.api", "httpx"):
    logging.getLogger(_logger_name).addFilter(RedactQueryPasswordFilter())

logger = logging.getLogger("smartess.api")


@dataclass(frozen=True)
class Settings:
    dess_username: str
    dess_password: str
    dess_base_url: str
    dess_company_key: str
    dess_token: Optional[str]
    dess_secret: Optional[str]
    dess_pn: Optional[str]
    dess_sn: Optional[str]
    dess_devcode: Optional[str]
    dess_devaddr: Optional[str]
    stale_timeout_minutes: int
    grid_voltage_threshold: float
    api_cache_ttl_seconds: int
    tz_name: str
    default_loe_group: Optional[str] = None

    @classmethod
    def from_env(cls) -> "Settings":
        return cls(
            dess_username=os.getenv("DESS_USERNAME", ""),
            dess_password=os.getenv("DESS_PASSWORD", ""),
            dess_base_url=os.getenv("DESS_BASE_URL", "https://api.dessmonitor.com/public/"),
            dess_company_key=os.getenv("DESS_COMPANY_KEY", DEFAULT_COMPANY_KEY),
            dess_token=os.getenv("DESS_TOKEN") or None,
            dess_secret=os.getenv("DESS_SECRET") or None,
            dess_pn=os.getenv("DESS_PN") or None,
            dess_sn=os.getenv("DESS_SN") or None,
            dess_devcode=os.getenv("DESS_DEVCODE") or None,
            dess_devaddr=os.getenv("DESS_DEVADDR") or None,
            stale_timeout_minutes=int(os.getenv("STALE_TIMEOUT_MINUTES", "15")),
            grid_voltage_threshold=float(os.getenv("GRID_VOLTAGE_THRESHOLD", "180")),
            api_cache_ttl_seconds=int(os.getenv("API_CACHE_TTL_SECONDS", "60")),
            tz_name=os.getenv("TZ", "Europe/Kyiv"),
            default_loe_group=normalize_loe_group(os.getenv("LOE_GROUP")),
        )


@dataclass(frozen=True)
class ResolvedCredentials:
    username: str
    password: str
    use_server_defaults: bool
    sn_override: Optional[str] = None

    @property
    def cache_key(self) -> str:
        raw = f"{self.username.strip().lower()}:{self.password}:{self.sn_override or ''}"
        return hashlib.sha256(raw.encode("utf-8")).hexdigest()


def parse_basic_auth(auth_header: Optional[str]) -> tuple[Optional[str], Optional[str]]:
    if not auth_header or not auth_header.lower().startswith("basic "):
        return None, None
    encoded = auth_header[6:].strip()
    try:
        decoded = base64.b64decode(encoded).decode("utf-8")
        if ":" in decoded:
            u, p = decoded.split(":", 1)
            return u.strip(), p
    except Exception:
        return None, None
    return None, None


class OutageIntervalModel(BaseModel):
    start: str
    end: str
    start_h: float
    today_end_h: float
    label: str
    continues_tomorrow: bool


class OutageScheduleModel(BaseModel):
    group: str
    date: str
    updated_time: str
    has_outages: bool
    total_minutes_today: int
    total_hours_text: str
    has_spillover: bool
    intervals: list[OutageIntervalModel]


class StatusResponse(BaseModel):
    status: PowerStatus = Field(description="Код стану: GRID | BATTERY | OFFLINE")
    label: str = Field(description="Людиночитаний статус живлення")
    color: str = Field(description="HEX-колір індикатора стану")
    grid_v: float = Field(description="Напруга зовнішньої мережі, В")
    pv_w: int = Field(description="Поточна генерація сонячних панелей, Вт")
    load_w: int = Field(description="Поточне споживання будинку, Вт")
    bat_v: float = Field(description="Напруга акумулятора, В")
    bat_soc: Optional[int] = Field(
        default=None,
        description="Рівень заряду АКБ у % або null, якщо BMS неактивний",
    )
    is_stale: bool = Field(description="Прапорець застарілих / кешованих даних при збої API")
    updated_at: str = Field(description="ISO-8601 час останнього зрізу даних")
    updated_time_short: str = Field(description="Короткий час оновлення (HH:MM)")
    outages: Optional[OutageScheduleModel] = Field(
        default=None,
        description="Опціональний графік відключень Львівобленерго для вибраної групи",
    )


class HealthResponse(BaseModel):
    status: str
    active_accounts_cached: int
    cache_warm: bool
    cache_age_seconds: Optional[int]
    last_error: Optional[str]


class AccountCacheEntry:
    """Per-account Dessmonitor client + in-memory telemetry cache."""

    MIN_FORCE_REFRESH_COOLDOWN = 10.0

    def __init__(self, settings: Settings, client: DessmonitorClient) -> None:
        self.settings = settings
        self.client = client
        self._lock = asyncio.Lock()
        self._cached_slice: Optional[TelemetrySlice] = None
        self._fetched_at_mono: Optional[float] = None
        self._last_error: Optional[str] = None
        try:
            self._tz = ZoneInfo(settings.tz_name)
        except Exception:
            self._tz = ZoneInfo("UTC")

    @property
    def cache_warm(self) -> bool:
        return self._cached_slice is not None

    @property
    def last_error(self) -> Optional[str]:
        return self._last_error

    @property
    def cache_age_seconds(self) -> Optional[int]:
        if self._fetched_at_mono is None:
            return None
        return max(0, int(time.monotonic() - self._fetched_at_mono))

    def _is_cache_fresh(self, force_refresh: bool = False) -> bool:
        if self._cached_slice is None or self._fetched_at_mono is None:
            return False
        age = time.monotonic() - self._fetched_at_mono
        if force_refresh:
            return age < self.MIN_FORCE_REFRESH_COOLDOWN
        return age < self.settings.api_cache_ttl_seconds

    async def get_status(self, *, force_refresh: bool = False) -> dict[str, object]:
        if self._is_cache_fresh(force_refresh=force_refresh):
            assert self._cached_slice is not None
            return evaluate_status(
                self._cached_slice,
                stale_timeout_minutes=self.settings.stale_timeout_minutes,
                grid_voltage_threshold=self.settings.grid_voltage_threshold,
                force_stale=False,
            ).to_dict()

        async with self._lock:
            if self._is_cache_fresh(force_refresh=force_refresh):
                assert self._cached_slice is not None
                return evaluate_status(
                    self._cached_slice,
                    stale_timeout_minutes=self.settings.stale_timeout_minutes,
                    grid_voltage_threshold=self.settings.grid_voltage_threshold,
                    force_stale=False,
                ).to_dict()

            try:
                slice_data = await self.client.fetch_latest_telemetry()
                self._cached_slice = slice_data
                self._fetched_at_mono = time.monotonic()
                self._last_error = None

                return evaluate_status(
                    slice_data,
                    stale_timeout_minutes=self.settings.stale_timeout_minutes,
                    grid_voltage_threshold=self.settings.grid_voltage_threshold,
                    force_stale=False,
                ).to_dict()
            except (DessmonitorError, httpx.HTTPError, Exception) as exc:
                self._last_error = str(exc)
                logger.warning("Upstream Dessmonitor fetch failed: %s", exc)

                if self._cached_slice is not None:
                    return evaluate_status(
                        self._cached_slice,
                        stale_timeout_minutes=self.settings.stale_timeout_minutes,
                        grid_voltage_threshold=self.settings.grid_voltage_threshold,
                        force_stale=True,
                    ).to_dict()

                now_dt = datetime.now(tz=self._tz)
                err_text = str(exc).lower()
                is_auth_err = "authsource failed" in err_text or "password" in err_text
                label = "Помилка входу" if is_auth_err else STATUS_META[PowerStatus.OFFLINE]["label"]

                return {
                    "status": PowerStatus.OFFLINE.value,
                    "label": label,
                    "color": STATUS_META[PowerStatus.OFFLINE]["color"],
                    "grid_v": 0.0,
                    "pv_w": 0,
                    "load_w": 0,
                    "bat_v": 0.0,
                    "bat_soc": None,
                    "is_stale": True,
                    "updated_at": now_dt.isoformat(timespec="seconds"),
                    "updated_time_short": now_dt.strftime("%H:%M"),
                }


class MultiAccountStatusService:
    """
    Manages isolated in-memory caches and Dessmonitor sessions per account,
    supporting both client-supplied credentials (from mobile widgets) and `.env` defaults.
    """

    MAX_CACHED_ACCOUNTS = 64

    def __init__(
        self,
        settings: Settings,
        default_client: Optional[DessmonitorClient] = None,
    ) -> None:
        self.settings = settings
        self._default_client_override = default_client
        self._entries: OrderedDict[str, AccountCacheEntry] = OrderedDict()
        try:
            self._tz = ZoneInfo(settings.tz_name)
        except Exception:
            self._tz = ZoneInfo("UTC")

    @property
    def active_accounts_count(self) -> int:
        return len(self._entries)

    @property
    def primary_entry(self) -> Optional[AccountCacheEntry]:
        if not self._entries:
            return None
        return next(reversed(self._entries.values()))

    def _build_missing_credentials_response(self) -> dict[str, object]:
        now_dt = datetime.now(tz=self._tz)
        return {
            "status": PowerStatus.OFFLINE.value,
            "label": "Вкажіть логін",
            "color": STATUS_META[PowerStatus.OFFLINE]["color"],
            "grid_v": 0.0,
            "pv_w": 0,
            "load_w": 0,
            "bat_v": 0.0,
            "bat_soc": None,
            "is_stale": True,
            "updated_at": now_dt.isoformat(timespec="seconds"),
            "updated_time_short": now_dt.strftime("%H:%M"),
        }

    def get_or_create_entry(self, creds: ResolvedCredentials) -> AccountCacheEntry:
        key = "default" if (creds.use_server_defaults and self._default_client_override) else creds.cache_key
        if key in self._entries:
            self._entries.move_to_end(key)
            return self._entries[key]

        if creds.use_server_defaults and self._default_client_override is not None:
            client = self._default_client_override
        elif creds.use_server_defaults:
            client = DessmonitorClient(
                base_url=self.settings.dess_base_url,
                username=creds.username,
                password=creds.password,
                company_key=self.settings.dess_company_key,
                token=self.settings.dess_token,
                secret=self.settings.dess_secret,
                pn=self.settings.dess_pn,
                sn=creds.sn_override or self.settings.dess_sn,
                devcode=self.settings.dess_devcode,
                devaddr=self.settings.dess_devaddr,
                tz_name=self.settings.tz_name,
            )
        else:
            client = DessmonitorClient(
                base_url=self.settings.dess_base_url,
                username=creds.username,
                password=creds.password,
                company_key=self.settings.dess_company_key,
                sn=creds.sn_override,
                tz_name=self.settings.tz_name,
            )

        entry = AccountCacheEntry(settings=self.settings, client=client)
        self._entries[key] = entry
        while len(self._entries) > self.MAX_CACHED_ACCOUNTS:
            self._entries.popitem(last=False)
        return entry

    async def get_status(
        self,
        creds: Optional[ResolvedCredentials],
        *,
        force_refresh: bool = False,
    ) -> dict[str, object]:
        if creds is None:
            return self._build_missing_credentials_response()
        entry = self.get_or_create_entry(creds)
        return await entry.get_status(force_refresh=force_refresh)


def resolve_request_credentials(
    settings: Settings,
    *,
    header_user: Optional[str],
    header_pass: Optional[str],
    auth_header: Optional[str],
    query_user: Optional[str],
    query_pass: Optional[str],
    sn_override: Optional[str],
) -> Optional[ResolvedCredentials]:
    if header_user and header_pass:
        return ResolvedCredentials(
            username=header_user.strip(),
            password=header_pass,
            use_server_defaults=False,
            sn_override=sn_override,
        )

    basic_user, basic_pass = parse_basic_auth(auth_header)
    if basic_user and basic_pass:
        return ResolvedCredentials(
            username=basic_user,
            password=basic_pass,
            use_server_defaults=False,
            sn_override=sn_override,
        )

    if query_user and query_pass:
        return ResolvedCredentials(
            username=query_user.strip(),
            password=query_pass,
            use_server_defaults=False,
            sn_override=sn_override,
        )

    has_env_login = bool(settings.dess_username.strip() and settings.dess_password)
    has_env_token = bool(settings.dess_token and settings.dess_secret)
    if has_env_login or has_env_token:
        return ResolvedCredentials(
            username=settings.dess_username,
            password=settings.dess_password,
            use_server_defaults=True,
            sn_override=sn_override,
        )

    return None


def _load_ios_scriptable_template() -> str:
    here = Path(__file__).resolve().parent
    candidates = [
        here.parent / "clients" / "ios_scriptable.js",
        here / "ios_scriptable_template.js",
    ]
    for p in candidates:
        if p.is_file():
            return p.read_text(encoding="utf-8")
    return "// Error: iOS template file not found on server.\n"


def create_app(
    settings: Optional[Settings] = None,
    dess_client: Optional[DessmonitorClient] = None,
    loe_service: Optional[LoeOutageService] = None,
) -> FastAPI:
    cfg = settings or Settings.from_env()
    cache_service = MultiAccountStatusService(settings=cfg, default_client=dess_client)
    outage_service = loe_service or LoeOutageService(tz_name=cfg.tz_name)

    app = FastAPI(
        title="SmartESS / Dessmonitor Inverter Status API",
        description="Уніфікований сервіс моніторингу інвертора та графіків відключень для мобільних віджетів.",
        version="1.7.0",
    )
    app.state.cache_service = cache_service
    app.state.outage_service = outage_service

    app.add_middleware(
        CORSMiddleware,
        allow_origins=["*"],
        allow_methods=["GET", "HEAD"],
        allow_headers=["*"],
    )

    @app.get("/api/status", response_model=StatusResponse, tags=["Widget"])
    async def get_inverter_status(
        refresh: bool = Query(
            default=False,
            description="Примусово оновити кеш (із захисним cooldown 10 с)",
        ),
        user: Optional[str] = Query(
            default=None,
            description="Логін SmartESS / Dessmonitor",
        ),
        username: Optional[str] = Query(default=None, include_in_schema=False),
        password: Optional[str] = Query(default=None, include_in_schema=False),
        pass_param: Optional[str] = Query(
            default=None,
            alias="pass",
            description="Пароль SmartESS / Dessmonitor",
        ),
        group: Optional[str] = Query(
            default=None,
            description="Опціональна група відключень Львівобленерго (1.1..6.2)",
        ),
        sn: Optional[str] = Query(
            default=None,
            description="Опціональний серійний номер інвертора",
        ),
        x_dess_username: Optional[str] = Header(default=None),
        x_dess_password: Optional[str] = Header(default=None),
        x_loe_group: Optional[str] = Header(default=None),
        authorization: Optional[str] = Header(default=None),
    ) -> dict[str, Any]:
        creds = resolve_request_credentials(
            cfg,
            header_user=x_dess_username,
            header_pass=x_dess_password,
            auth_header=authorization,
            query_user=user or username,
            query_pass=pass_param or password,
            sn_override=sn.strip() if sn else None,
        )
        effective_group = normalize_loe_group(group or x_loe_group) or cfg.default_loe_group

        if effective_group:
            status_dict, outages_dict = await asyncio.gather(
                cache_service.get_status(creds, force_refresh=refresh),
                outage_service.get_group_schedule(effective_group, force_refresh=refresh),
            )
        else:
            status_dict = await cache_service.get_status(creds, force_refresh=refresh)
            outages_dict = None

        result = dict(status_dict)
        result["outages"] = outages_dict
        return result

    @app.get("/api/outages", tags=["Widget"])
    async def get_loe_outages(
        group: str = Query(..., description="Група відключень Львівобленерго (1.1..6.2)"),
        refresh: bool = Query(default=False),
    ) -> dict[str, Any]:
        norm = normalize_loe_group(group)
        if not norm:
            return {"error": "Некоректна група. Доступні: 1.1..6.2"}
        sched = await outage_service.get_group_schedule(norm, force_refresh=refresh)
        return sched or {"group": norm, "has_outages": False, "intervals": []}

    @app.get("/api/ios-template.js", response_class=PlainTextResponse, include_in_schema=False)
    async def get_ios_scriptable_template() -> str:
        return _load_ios_scriptable_template()

    @app.get("/api/debug", tags=["System"])
    async def debug_inverter_telemetry(
        user: Optional[str] = Query(default=None),
        username: Optional[str] = Query(default=None, include_in_schema=False),
        password: Optional[str] = Query(default=None, include_in_schema=False),
        pass_param: Optional[str] = Query(default=None, alias="pass"),
        sn: Optional[str] = Query(default=None),
        x_dess_username: Optional[str] = Header(default=None),
        x_dess_password: Optional[str] = Header(default=None),
        authorization: Optional[str] = Header(default=None),
    ) -> dict[str, object]:
        creds = resolve_request_credentials(
            cfg,
            header_user=x_dess_username,
            header_pass=x_dess_password,
            auth_header=authorization,
            query_user=user or username,
            query_pass=pass_param or password,
            sn_override=sn.strip() if sn else None,
        )
        if creds is None:
            return {"error": "Missing credentials"}
        entry = cache_service.get_or_create_entry(creds)
        return await entry.client.fetch_debug_snapshot()

    @app.api_route("/health", methods=["GET", "HEAD"], response_model=HealthResponse, tags=["System"])
    async def health_check() -> HealthResponse:
        return HealthResponse(
            status="ok",
            active_accounts_cached=cache_service.active_accounts_count,
            cache_warm=primary.cache_warm if (primary := cache_service.primary_entry) else False,
            cache_age_seconds=primary.cache_age_seconds if primary else None,
            last_error=primary.last_error if primary else None,
        )

    @app.api_route("/", methods=["GET", "HEAD"], response_class=HTMLResponse, include_in_schema=False)
    async def web_panel() -> str:
        return WEB_PANEL_HTML

    return app


WEB_PANEL_HTML = """<!DOCTYPE html>
<html lang="uk">
<head>
  <meta charset="UTF-8" />
  <meta name="viewport" content="width=device-width, initial-scale=1.0" />
  <title>SmartESS Моніторинг</title>
  <style>
    :root { color-scheme: dark; }
    * { box-sizing: border-box; margin: 0; padding: 0; }
    body {
      min-height: 100vh;
      display: flex;
      flex-direction: column;
      align-items: center;
      justify-content: center;
      background: #0B0F19;
      color: #F9FAFB;
      font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
      padding: 20px;
      gap: 14px;
    }
    .panel-wrap {
      width: 100%;
      max-width: 370px;
      display: flex;
      flex-direction: column;
      gap: 12px;
    }
    .widget-viewport {
      position: relative;
      width: 100%;
      height: 204px;
      background: #111827;
      border: 1px solid #1F2937;
      border-radius: 25px;
      box-shadow: 0 20px 40px rgba(0, 0, 0, 0.45);
      overflow: hidden;
      user-select: none;
      -webkit-user-select: none;
      touch-action: none;
    }
    .widget-viewport.swipeable { cursor: grab; }
    .widget-viewport.swipeable:active { cursor: grabbing; }
    .pages-track {
      width: 100%;
      height: 100%;
      display: flex;
      flex-direction: column;
      transition: transform 0.35s cubic-bezier(0.22, 1, 0.36, 1);
      will-change: transform;
    }
    .pages-track.dragging { transition: none; }
    .w-page {
      flex: 0 0 100%;
      width: 100%;
      height: 100%;
      padding: 16px 24px 16px 18px;
      display: flex;
      flex-direction: column;
      justify-content: space-between;
      overflow: hidden;
    }
    .widget-viewport.no-group .w-page { padding: 16px 18px; }
    .page-dots {
      position: absolute;
      right: 8px;
      top: 50%;
      transform: translateY(-50%);
      display: flex;
      flex-direction: column;
      gap: 7px;
      z-index: 8;
    }
    .widget-viewport.no-group .page-dots { display: none; }
    .p-dot {
      width: 6px;
      height: 6px;
      border-radius: 999px;
      background: rgba(156, 163, 175, 0.35);
      cursor: pointer;
      transition: all 0.22s ease;
    }
    .p-dot.active {
      background: #F9FAFB;
      box-shadow: 0 0 8px rgba(249, 250, 251, 0.75);
      transform: scale(1.22);
    }
    .top-row {
      display: flex;
      align-items: center;
      justify-content: space-between;
    }
    .status-pill {
      display: flex;
      align-items: center;
      gap: 10px;
      font-size: 1.25rem;
      font-weight: 700;
    }
    .dot {
      width: 12px;
      height: 12px;
      border-radius: 50%;
      background: #6B7280;
      box-shadow: 0 0 12px currentColor;
    }
    .stale-badge {
      font-size: 0.72rem;
      padding: 2px 8px;
      border-radius: 999px;
      background: rgba(245, 158, 11, 0.15);
      color: #FBBF24;
      display: none;
    }
    .metrics {
      display: grid;
      grid-template-columns: 1fr 1fr;
      gap: 10px;
      flex: 1;
      margin-top: 11px;
    }
    .metric {
      background: #1F2937;
      border-radius: 14px;
      padding: 9px 13px;
      display: flex;
      flex-direction: column;
      justify-content: center;
      gap: 2px;
    }
    .metric-label { font-size: 0.74rem; color: #9CA3AF; }
    .metric-val { font-size: 0.98rem; font-weight: 700; }

    /* Сторінка 2: Львівобленерго */
    .w-page.loe-page { padding-bottom: 20px; }
    .w-page.loe-page.dense { padding-top: 12px; padding-bottom: 13px; }
    .group-badge {
      background: rgba(37, 99, 235, 0.2);
      color: #93C5FD;
      border: 1px solid rgba(59, 130, 246, 0.35);
      font-size: 0.74rem;
      font-weight: 700;
      padding: 2px 8px;
      border-radius: 999px;
    }
    .hours-off {
      display: flex;
      align-items: center;
      gap: 7px;
      font-size: 0.96rem;
      font-weight: 700;
      color: #FCA5A5;
    }
    .w-page.loe-page.dense .hours-off { font-size: 0.88rem; }
    .red-dot {
      width: 8px;
      height: 8px;
      border-radius: 50%;
      background: #EF4444;
      box-shadow: 0 0 8px #EF4444;
    }
    .tl-track {
      position: relative;
      width: 100%;
      height: 11px;
      background: rgba(16, 185, 129, 0.16);
      border: 1px solid rgba(16, 185, 129, 0.28);
      border-radius: 999px;
      overflow: visible;
    }
    .w-page.loe-page.dense .tl-track { height: 9px; }
    .tl-tick {
      position: absolute;
      top: 2px;
      bottom: 2px;
      width: 1px;
      background: rgba(255, 255, 255, 0.13);
    }
    .tl-seg {
      position: absolute;
      top: -1px;
      bottom: -1px;
      background: linear-gradient(90deg, #EF4444, #DC2626);
      border-radius: 999px;
      box-shadow: 0 0 9px rgba(239, 68, 68, 0.45);
    }
    .tl-seg.open-end {
      border-top-right-radius: 0;
      border-bottom-right-radius: 0;
      right: -26px !important;
      width: auto !important;
      background: linear-gradient(90deg, #EF4444 0%, #EF4444 72%, rgba(239, 68, 68, 0.2) 100%);
    }
    .tl-now {
      position: absolute;
      top: -4px;
      bottom: -4px;
      width: 2px;
      background: #F9FAFB;
      border-radius: 2px;
      box-shadow: 0 0 6px #FFF;
    }
    .tl-labels {
      display: flex;
      justify-content: space-between;
      font-size: 0.68rem;
      color: #6B7280;
      margin-top: 5px;
      font-variant-numeric: tabular-nums;
    }
    .chips-row { display: flex; align-items: flex-start; gap: 6px; }
    .chips-cap { font-size: 0.73rem; color: #9CA3AF; line-height: 23px; flex-shrink: 0; }
    .chips-grid {
      flex: 1;
      display: grid;
      grid-template-columns: repeat(2, minmax(0, 1fr));
      gap: 5px;
    }
    .chips-grid.single { display: flex; }
    .w-page.loe-page.dense .chips-grid { gap: 3.5px 5px; }
    .chip {
      background: rgba(239, 68, 68, 0.14);
      border: 1px solid rgba(239, 68, 68, 0.32);
      color: #FECACA;
      font-size: 0.72rem;
      font-weight: 600;
      padding: 3px 6px;
      border-radius: 8px;
      text-align: center;
      white-space: nowrap;
      font-variant-numeric: tabular-nums;
    }
    .w-page.loe-page.dense .chip { font-size: 0.66rem; padding: 1.5px 5px; }
    .no-out-box {
      flex: 1;
      display: flex;
      flex-direction: column;
      align-items: center;
      justify-content: center;
      text-align: center;
      gap: 5px;
      background: rgba(16, 185, 129, 0.08);
      border: 1px solid rgba(16, 185, 129, 0.22);
      border-radius: 15px;
      margin-top: 10px;
      padding: 10px;
    }

    .offline-overlay {
      position: absolute;
      inset: 0;
      display: none;
      flex-direction: column;
      align-items: center;
      justify-content: center;
      text-align: center;
      padding: 24px;
      background: rgba(11, 15, 25, 0.62);
      backdrop-filter: blur(9px);
      -webkit-backdrop-filter: blur(9px);
      border-radius: 25px;
      z-index: 10;
      cursor: pointer;
    }
    .offline-overlay.active { display: flex; }
    .offline-title { font-size: 1.12rem; font-weight: 700; color: #F9FAFB; margin-top: 10px; }
    .offline-sub { font-size: 0.82rem; color: #CBD5E1; margin-top: 4px; }

    /* Форма налаштування + генератор iOS віджета */
    .controls-bar {
      background: #111827;
      border: 1px solid #1F2937;
      border-radius: 18px;
      padding: 12px 16px;
      display: flex;
      flex-direction: column;
      gap: 12px;
    }
    .footer-row {
      display: flex;
      align-items: center;
      justify-content: space-between;
      font-size: 0.8rem;
      color: #9CA3AF;
      gap: 8px;
    }
    .auth-box {
      display: none;
      flex-direction: column;
      gap: 9px;
      padding-top: 10px;
      border-top: 1px solid #1F2937;
    }
    .auth-box.open { display: flex; }
    .auth-box input, .auth-box select {
      width: 100%;
      background: #1F2937;
      border: 1px solid #374151;
      border-radius: 10px;
      padding: 9px 12px;
      color: #F9FAFB;
      font-size: 0.86rem;
    }
    .field-lbl { font-size: 0.74rem; color: #9CA3AF; margin-bottom: -4px; }
    .auth-actions { display: flex; gap: 8px; justify-content: flex-end; flex-wrap: wrap; }
    .ios-gen-btn {
      width: 100%;
      background: #10B981;
      color: #FFFFFF;
      border: none;
      border-radius: 10px;
      padding: 9px 12px;
      font-size: 0.83rem;
      font-weight: 700;
      cursor: pointer;
      margin-top: 2px;
    }
    .btn-group { display: flex; gap: 6px; }
    button {
      background: #2563EB;
      color: #FFF;
      border: none;
      border-radius: 10px;
      padding: 7px 12px;
      font-size: 0.81rem;
      font-weight: 600;
      cursor: pointer;
    }
    button.secondary { background: #374151; }
    button:active { opacity: 0.86; }
  </style>
</head>
<body>
  <div class="panel-wrap">
    <div id="viewport" class="widget-viewport no-group">
      <div id="track" class="pages-track">
        <!-- Сторінка 1: Інвертор -->
        <div class="w-page">
          <div class="top-row">
            <div class="status-pill">
              <span id="dot" class="dot"></span>
              <span id="label">Завантаження...</span>
            </div>
            <span id="stale" class="stale-badge">Кеш</span>
          </div>
          <div class="metrics">
            <div class="metric">
              <div class="metric-label">Споживання</div>
              <div id="load" class="metric-val">⚡ — Вт</div>
            </div>
            <div class="metric">
              <div class="metric-label">Акумулятор</div>
              <div id="bat" class="metric-val">🔋 —</div>
            </div>
            <div class="metric">
              <div class="metric-label">Мережа</div>
              <div id="grid" class="metric-val">🔌 — В</div>
            </div>
            <div class="metric">
              <div class="metric-label">Панелі</div>
              <div id="pv" class="metric-val">☀️ — Вт</div>
            </div>
          </div>
        </div>

        <!-- Сторінка 2: Відключення Львівобленерго -->
        <div id="loePage" class="w-page loe-page"></div>
      </div>

      <div class="page-dots">
        <div id="pDot0" class="p-dot active" onclick="goPage(0)"></div>
        <div id="pDot1" class="p-dot" onclick="goPage(1)"></div>
      </div>

      <div id="offlineOverlay" class="offline-overlay" onclick="loadStatus(true)">
        <svg id="iconNoWifi" width="40" height="40" viewBox="0 0 24 24" fill="none">
          <path d="M2.72 9.05 A13.6 13.6 0 0 1 21.28 9.05 M5.52 12.05 A9.5 9.5 0 0 1 18.48 12.05 M8.32 15.05 A5.4 5.4 0 0 1 15.68 15.05" stroke="#F9FAFB" stroke-opacity="0.95" stroke-width="2.15" stroke-linecap="round"/>
          <circle cx="12" cy="19" r="1.55" fill="#F9FAFB" fill-opacity="0.95"/>
          <path d="M4.2 3.6 L19.8 20.4" stroke="#F87171" stroke-width="2.25" stroke-linecap="round"/>
        </svg>
        <svg id="iconServerDown" width="40" height="40" viewBox="0 0 24 24" fill="none" style="display:none;">
          <rect x="2.2" y="4.5" width="19.6" height="6.5" rx="1.8" stroke="#F9FAFB" stroke-opacity="0.95" stroke-width="1.9"/>
          <circle cx="6" cy="7.75" r="1.15" fill="#F9FAFB" fill-opacity="0.95"/>
          <rect x="2.2" y="13.5" width="19.6" height="6.5" rx="1.8" stroke="#F9FAFB" stroke-opacity="0.95" stroke-width="1.9"/>
          <circle cx="6" cy="16.75" r="1.15" fill="#F9FAFB" fill-opacity="0.95"/>
          <path d="M3.8 3.2 L20.2 21.2" stroke="#F59E0B" stroke-width="2.25" stroke-linecap="round"/>
        </svg>
        <div id="offlineTitle" class="offline-title">Немає з’єднання</div>
        <div id="offlineSub" class="offline-sub">Немає підключення до інтернету</div>
      </div>
    </div>

    <div class="controls-bar">
      <div class="footer-row">
        <span id="updated">Оновлено: —</span>
        <div class="btn-group">
          <button class="secondary" onclick="toggleAuth()">Налаштування</button>
          <button onclick="loadStatus(true)">Оновити</button>
        </div>
      </div>

      <div id="authBox" class="auth-box">
        <div class="field-lbl">Облікові дані SmartESS</div>
        <input id="inpUser" type="text" placeholder="Логін SmartESS (DESS_USERNAME)" autocomplete="username" />
        <input id="inpPass" type="password" placeholder="Пароль SmartESS (DESS_PASSWORD)" autocomplete="current-password" />

        <div class="field-lbl">Графік відключень Львівобленерго (опціонально)</div>
        <select id="inpGroup" onchange="toggleLayoutModeField()">
          <option value="">— Не показувати графік відключень —</option>
          <option value="1.1">Група 1.1</option>
          <option value="1.2">Група 1.2</option>
          <option value="2.1">Група 2.1</option>
          <option value="2.2">Група 2.2</option>
          <option value="3.1">Група 3.1</option>
          <option value="3.2">Група 3.2</option>
          <option value="4.1">Група 4.1</option>
          <option value="4.2">Група 4.2</option>
          <option value="5.1">Група 5.1</option>
          <option value="5.2">Група 5.2</option>
          <option value="6.1">Група 6.1</option>
          <option value="6.2">Група 6.2</option>
        </select>

        <div id="layoutModeWrap" style="display:none; flex-direction:column; gap:5px;">
          <div class="field-lbl" style="margin-bottom:0;">Вигляд великого віджета (2 сторінки чи по 1)</div>
          <select id="inpLayoutMode">
            <option value="combined">2 сторінки разом (якщо дозволяє розмір)</option>
            <option value="swipe">По 1 сторінці (перемикання / свайп)</option>
          </select>
        </div>

        <div class="auth-actions">
          <button class="secondary" onclick="clearCreds()">Очистити</button>
          <button onclick="saveCreds()">Зберегти</button>
        </div>

        <button class="ios-gen-btn" onclick="downloadIosScript()">
          📱 Створити готовий файл для iOS (smartess_widget.js)
        </button>
        <div style="font-size:0.71rem; color:#9CA3AF; line-height:1.38;">
          <b>Порада для iOS:</b> у розмірах <b>Medium (4×2)</b> та <b>Large (4×4)</b> обидві сторінки видно одночасно; а для перегортання свайпом із нерухомими точками складіть 2 віджети один на одний у <b>Smart Stack</b> (Parameter: <code>page=1</code> та <code>page=2</code>).
        </div>
      </div>
    </div>
  </div>

  <script>
    const LS_USER = 'smartess_user';
    const LS_PASS = 'smartess_pass';
    const LS_GROUP = 'smartess_loe_group';
    const LS_LAYOUT_MODE = 'smartess_layout_mode';

    let activePage = 0;
    const viewport = document.getElementById('viewport');
    const track = document.getElementById('track');

    function getSavedGroup() {
      return (localStorage.getItem(LS_GROUP) || '').trim();
    }

    function updateViewportSwipeState() {
      const hasGrp = getSavedGroup().length > 0;
      viewport.classList.toggle('no-group', !hasGrp);
      viewport.classList.toggle('swipeable', hasGrp);
      if (!hasGrp) activePage = 0;
      applySlide(0);
    }

    function applySlide(deltaPx = 0) {
      if (!getSavedGroup()) { activePage = 0; deltaPx = 0; }
      const y = -activePage * viewport.clientHeight + deltaPx;
      track.style.transform = `translate3d(0, ${y}px, 0)`;
      document.getElementById('pDot0').classList.toggle('active', activePage === 0);
      document.getElementById('pDot1').classList.toggle('active', activePage === 1);
    }

    function goPage(idx) {
      if (!getSavedGroup()) return;
      activePage = Math.max(0, Math.min(1, idx));
      track.classList.remove('dragging');
      applySlide(0);
    }

    function toggleLayoutModeField() {
      const grpVal = document.getElementById('inpGroup').value.trim();
      document.getElementById('layoutModeWrap').style.display = grpVal ? 'flex' : 'none';
    }

    function toggleAuth(forceShow) {
      const box = document.getElementById('authBox');
      const show = forceShow !== undefined ? forceShow : !box.classList.contains('open');
      box.classList.toggle('open', show);
      if (show) {
        document.getElementById('inpUser').value = localStorage.getItem(LS_USER) || '';
        document.getElementById('inpPass').value = localStorage.getItem(LS_PASS) || '';
        document.getElementById('inpGroup').value = localStorage.getItem(LS_GROUP) || '';
        document.getElementById('inpLayoutMode').value = localStorage.getItem(LS_LAYOUT_MODE) || 'combined';
        toggleLayoutModeField();
      }
    }

    function saveCreds() {
      localStorage.setItem(LS_USER, document.getElementById('inpUser').value.trim());
      localStorage.setItem(LS_PASS, document.getElementById('inpPass').value);
      localStorage.setItem(LS_GROUP, document.getElementById('inpGroup').value.trim());
      localStorage.setItem(LS_LAYOUT_MODE, document.getElementById('inpLayoutMode').value || 'combined');
      toggleAuth(false);
      updateViewportSwipeState();
      loadStatus(true);
    }

    function clearCreds() {
      localStorage.removeItem(LS_USER);
      localStorage.removeItem(LS_PASS);
      localStorage.removeItem(LS_GROUP);
      document.getElementById('inpUser').value = '';
      document.getElementById('inpPass').value = '';
      document.getElementById('inpGroup').value = '';
      updateViewportSwipeState();
      loadStatus(true);
    }

    async function downloadIosScript() {
      const userVal = document.getElementById('inpUser').value.trim();
      const passVal = document.getElementById('inpPass').value;
      const grpVal = document.getElementById('inpGroup').value.trim();
      const modeVal = document.getElementById('inpLayoutMode').value || 'combined';

      if (userVal) localStorage.setItem(LS_USER, userVal);
      if (passVal) localStorage.setItem(LS_PASS, passVal);
      localStorage.setItem(LS_GROUP, grpVal);
      localStorage.setItem(LS_LAYOUT_MODE, modeVal);
      updateViewportSwipeState();

      try {
        const res = await fetch('/api/ios-template.js');
        if (!res.ok) throw new Error('Не вдалося завантажити шаблон');
        let code = await res.text();

        const serverOrigin = window.location.origin;
        code = code
          .replace(
            /const DEFAULT_BACKEND_URL = "[^"]*";/,
            `const DEFAULT_BACKEND_URL = ${JSON.stringify(serverOrigin)};`
          )
          .replace(
            /const PREFILLED_USERNAME = "[^"]*";/,
            `const PREFILLED_USERNAME = ${JSON.stringify(userVal)};`
          )
          .replace(
            /const PREFILLED_PASSWORD = "[^"]*";/,
            `const PREFILLED_PASSWORD = ${JSON.stringify(passVal)};`
          )
          .replace(
            /const PREFILLED_LOE_GROUP = "[^"]*";/,
            `const PREFILLED_LOE_GROUP = ${JSON.stringify(grpVal)};`
          )
          .replace(
            /const PREFILLED_LAYOUT_MODE = "[^"]*";/,
            `const PREFILLED_LAYOUT_MODE = ${JSON.stringify(modeVal)};`
          );

        const blob = new Blob([code], { type: 'application/javascript;charset=utf-8' });
        const url = URL.createObjectURL(blob);
        const a = document.createElement('a');
        a.href = url;
        a.download = 'smartess_widget.js';
        document.body.appendChild(a);
        a.click();
        a.remove();
        setTimeout(() => URL.revokeObjectURL(url), 1500);
      } catch (err) {
        alert('Помилка створення файлу: ' + err.message);
      }
    }

    function renderLoeSchedule(outages, fallbackGroup, syncTimeShort) {
      const el = document.getElementById('loePage');
      const grp = (outages && outages.group) || fallbackGroup;
      if (!grp) { el.innerHTML = ''; return; }

      const intervals = (outages && Array.isArray(outages.intervals)) ? outages.intervals : [];
      el.classList.toggle('dense', intervals.length > 2);

      const upd = (outages && (outages.checked_time || outages.updated_time)) || syncTimeShort || '';
      const hdr = `
        <div class="top-row">
          <div style="display:flex; align-items:center; gap:7px;">
            <span class="group-badge">Група ${grp}</span>
            <span style="font-size:0.82rem; font-weight:600; color:#D1D5DB;">Львівобленерго</span>
          </div>
          <span style="font-size:0.72rem; color:#6B7280;">${upd}</span>
        </div>`;

      if (!outages || !outages.has_outages || intervals.length === 0) {
        el.innerHTML = `
          ${hdr}
          <div class="no-out-box">
            <div style="color:#34D399; font-weight:700; font-size:0.95rem;">✓ Сьогодні відключень немає</div>
            <div style="color:#9CA3AF; font-size:0.74rem;">Електроенергія є за даними ЛОЕ</div>
          </div>`;
        return;
      }

      const now = new Date();
      const nowPct = ((now.getHours() + now.getMinutes() / 60) / 24) * 100;

      const segs = intervals.map(it => {
        const l = (it.start_h / 24) * 100;
        const w = ((it.today_end_h - it.start_h) / 24) * 100;
        return it.continues_tomorrow
          ? `<div class="tl-seg open-end" style="left:${l.toFixed(2)}%;"></div>`
          : `<div class="tl-seg" style="left:${l.toFixed(2)}%; width:${Math.max(1.5, w).toFixed(2)}%;"></div>`;
      }).join('');

      const chips = intervals.map(it => `<span class="chip">${it.label}</span>`).join('');

      el.innerHTML = `
        ${hdr}
        <div class="hours-off">
          <span class="red-dot"></span>
          <span>Без світла: ${outages.total_hours_text}</span>
        </div>
        <div>
          <div class="tl-track">
            <div class="tl-tick" style="left:25%;"></div>
            <div class="tl-tick" style="left:50%;"></div>
            <div class="tl-tick" style="left:75%;"></div>
            ${segs}
            <div class="tl-now" style="left:${nowPct.toFixed(2)}%;"></div>
          </div>
          <div class="tl-labels">
            <span>00</span><span>06</span><span>12</span><span>18</span><span>00</span>
          </div>
        </div>
        <div class="chips-row">
          <span class="chips-cap">Час:</span>
          <div class="chips-grid${intervals.length === 1 ? ' single' : ''}">${chips}</div>
        </div>`;
    }

    let serverRetryTimer = null;

    function showConnectionOverlay(isServerError, detailMsg) {
      const overlay = document.getElementById('offlineOverlay');
      document.getElementById('iconNoWifi').style.display = isServerError ? 'none' : 'block';
      document.getElementById('iconServerDown').style.display = isServerError ? 'block' : 'none';
      document.getElementById('offlineTitle').textContent = isServerError
        ? 'Немає зв’язку з сервером'
        : 'Немає з’єднання';
      document.getElementById('offlineSub').textContent = isServerError
        ? (detailMsg || 'Сервер тимчасово недоступний або прокидається')
        : 'Немає підключення до інтернету';
      overlay.classList.add('active');

      if (isServerError && !serverRetryTimer) {
        serverRetryTimer = setTimeout(() => {
          serverRetryTimer = null;
          loadStatus(false);
        }, 15000);
      }
    }

    async function loadStatus(force = false) {
      try {
        const headers = {};
        const u = localStorage.getItem(LS_USER);
        const p = localStorage.getItem(LS_PASS);
        const g = getSavedGroup();
        if (u && p) {
          headers['X-Dess-Username'] = u;
          headers['X-Dess-Password'] = p;
        }
        if (g) headers['X-Loe-Group'] = g;

        const qs = [];
        if (force) qs.push('refresh=true');
        if (g) qs.push('group=' + encodeURIComponent(g));
        const url = '/api/status' + (qs.length ? '?' + qs.join('&') : '');

        const res = await fetch(url, { headers });
        if (!res.ok) {
          const errObj = new Error('HTTP ' + res.status);
          errObj.httpStatus = res.status;
          throw errObj;
        }
        const d = await res.json();
        document.getElementById('offlineOverlay').classList.remove('active');
        if (serverRetryTimer) { clearTimeout(serverRetryTimer); serverRetryTimer = null; }

        const dot = document.getElementById('dot');
        dot.style.background = d.color;
        dot.style.color = d.color;
        document.getElementById('label').textContent = d.label;
        document.getElementById('stale').style.display = d.is_stale ? 'inline-block' : 'none';
        document.getElementById('pv').textContent = `☀️ ${d.pv_w} Вт`;
        document.getElementById('load').textContent = `⚡ ${d.load_w} Вт`;
        document.getElementById('bat').textContent =
          (d.bat_soc !== null && d.bat_soc > 0) ? `🔋 ${d.bat_soc}%` : `🔋 ${d.bat_v} В`;
        document.getElementById('grid').textContent = `🔌 ${d.grid_v} В`;
        document.getElementById('updated').textContent = `Оновлено о ${d.updated_time_short}`;

        if (g) renderLoeSchedule(d.outages, g, d.updated_time_short);
        if (d.label === 'Вкажіть логін') toggleAuth(true);
      } catch (e) {
        if (navigator.onLine === false) {
          showConnectionOverlay(false);
        } else {
          const msg = e && e.httpStatus
            ? `Сервер тимчасово недоступний (HTTP ${e.httpStatus})`
            : 'Сервер тимчасово недоступний або прокидається';
          showConnectionOverlay(true, msg);
        }
      }
    }

    // Вертикальний свайп на веб-панелі (активний тільки якщо вибрано групу)
    let down = false, sx = 0, sy = 0, delta = 0, maxMove = 0;
    viewport.addEventListener('pointerdown', e => {
      if (!getSavedGroup() || e.target.classList.contains('p-dot')) return;
      down = true; sx = e.clientX; sy = e.clientY; delta = 0; maxMove = 0;
      track.classList.add('dragging');
      viewport.setPointerCapture(e.pointerId);
    });
    viewport.addEventListener('pointermove', e => {
      if (!down || !getSavedGroup()) return;
      const rawX = e.clientX - sx;
      const rawY = e.clientY - sy;
      maxMove = Math.max(maxMove, Math.hypot(rawX, rawY));
      delta = ((activePage === 0 && rawY > 0) || (activePage === 1 && rawY < 0)) ? rawY * 0.28 : rawY;
      applySlide(delta);
    });
    function finishDrag() {
      if (!down) return;
      down = false;
      track.classList.remove('dragging');
      if (maxMove < 6) {
        applySlide(0);
        loadStatus(true);
        return;
      }
      if (delta < -35 && activePage < 1) activePage = 1;
      else if (delta > 35 && activePage > 0) activePage = 0;
      applySlide(0);
    }
    viewport.addEventListener('pointerup', finishDrag);
    viewport.addEventListener('pointercancel', finishDrag);
    viewport.addEventListener('wheel', e => {
      if (!getSavedGroup()) return;
      e.preventDefault();
      if (Math.abs(e.deltaY) > 10) goPage(e.deltaY > 0 ? 1 : 0);
    }, { passive: false });

    window.addEventListener('offline', () => showConnectionOverlay(false));
    window.addEventListener('online', () => loadStatus(false));

    updateViewportSwipeState();
    loadStatus(false);
    setInterval(() => loadStatus(false), 5 * 60 * 1000);
  </script>
</body>
</html>
"""

app = create_app()

if __name__ == "__main__":
    import uvicorn

    uvicorn.run(
        "main:app",
        host=os.getenv("HOST", "0.0.0.0"),
        port=int(os.getenv("PORT", "8000")),
        reload=False,
    )
