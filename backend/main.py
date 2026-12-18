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
from typing import Optional
from zoneinfo import ZoneInfo

import httpx
from dotenv import load_dotenv
from fastapi import FastAPI, Header, Query
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import HTMLResponse
from pydantic import BaseModel, Field

from dessmonitor import DEFAULT_COMPANY_KEY, DessmonitorClient, DessmonitorError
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
    # 1. Explicit headers (iOS Scriptable / Web Panel)
    if header_user and header_pass:
        return ResolvedCredentials(
            username=header_user.strip(),
            password=header_pass,
            use_server_defaults=False,
            sn_override=sn_override,
        )

    # 2. HTTP Basic Auth
    basic_user, basic_pass = parse_basic_auth(auth_header)
    if basic_user and basic_pass:
        return ResolvedCredentials(
            username=basic_user,
            password=basic_pass,
            use_server_defaults=False,
            sn_override=sn_override,
        )

    # 3. Query parameters (Android KWGT)
    if query_user and query_pass:
        return ResolvedCredentials(
            username=query_user.strip(),
            password=query_pass,
            use_server_defaults=False,
            sn_override=sn_override,
        )

    # 4. Fallback to server .env configuration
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


def create_app(
    settings: Optional[Settings] = None,
    dess_client: Optional[DessmonitorClient] = None,
) -> FastAPI:
    cfg = settings or Settings.from_env()
    cache_service = MultiAccountStatusService(settings=cfg, default_client=dess_client)

    app = FastAPI(
        title="SmartESS / Dessmonitor Inverter Status API",
        description="Уніфікований сервіс моніторингу інвертора для мобільних віджетів iOS та Android.",
        version="1.1.0",
    )
    app.state.cache_service = cache_service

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
            description="Логін SmartESS / Dessmonitor (для клієнтів типу KWGT)",
        ),
        username: Optional[str] = Query(
            default=None,
            include_in_schema=False,
        ),
        password: Optional[str] = Query(
            default=None,
            include_in_schema=False,
        ),
        pass_param: Optional[str] = Query(
            default=None,
            alias="pass",
            description="Пароль SmartESS / Dessmonitor (для клієнтів типу KWGT)",
        ),
        sn: Optional[str] = Query(
            default=None,
            description="Опціональний серійний номер інвертора (якщо на акаунті їх декілька)",
        ),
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
        return await cache_service.get_status(creds, force_refresh=refresh)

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
      align-items: center;
      justify-content: center;
      background: #0B0F19;
      color: #F9FAFB;
      font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
      padding: 20px;
    }
    .card {
      position: relative;
      overflow: hidden;
      width: 100%;
      max-width: 370px;
      background: #111827;
      border: 1px solid #1F2937;
      border-radius: 24px;
      padding: 24px;
      box-shadow: 0 20px 40px rgba(0, 0, 0, 0.45);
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
      border-radius: 24px;
      z-index: 10;
      cursor: pointer;
    }
    .offline-overlay.active { display: flex; }
    .offline-title {
      font-size: 1.15rem;
      font-weight: 700;
      color: #F9FAFB;
      margin-top: 12px;
    }
    .offline-sub {
      font-size: 0.85rem;
      color: #CBD5E1;
      margin-top: 5px;
    }
    .top-row {
      display: flex;
      align-items: center;
      justify-content: space-between;
      margin-bottom: 18px;
    }
    .status-pill {
      display: flex;
      align-items: center;
      gap: 11px;
      font-size: 1.35rem;
      font-weight: 700;
    }
    .dot {
      width: 13px;
      height: 13px;
      border-radius: 50%;
      background: #6B7280;
      box-shadow: 0 0 12px currentColor;
    }
    .stale-badge {
      font-size: 0.72rem;
      padding: 3px 8px;
      border-radius: 999px;
      background: rgba(245, 158, 11, 0.15);
      color: #FBBF24;
      display: none;
    }
    .metrics {
      display: grid;
      grid-template-columns: 1fr 1fr;
      gap: 12px;
      margin-bottom: 18px;
    }
    .metric {
      background: #1F2937;
      border-radius: 14px;
      padding: 12px 14px;
    }
    .metric-label { font-size: 0.75rem; color: #9CA3AF; margin-bottom: 4px; }
    .metric-val { font-size: 1.05rem; font-weight: 600; }
    .auth-box {
      display: none;
      background: #1F2937;
      border-radius: 14px;
      padding: 14px;
      margin-bottom: 16px;
    }
    .auth-box input {
      width: 100%;
      background: #111827;
      border: 1px solid #374151;
      border-radius: 10px;
      padding: 9px 12px;
      color: #F9FAFB;
      font-size: 0.88rem;
      margin-bottom: 10px;
    }
    .auth-actions {
      display: flex;
      gap: 8px;
      justify-content: flex-end;
    }
    .footer {
      display: flex;
      align-items: center;
      justify-content: space-between;
      font-size: 0.82rem;
      color: #9CA3AF;
      padding-top: 12px;
      border-top: 1px solid #1F2937;
      gap: 8px;
    }
    .btn-group { display: flex; gap: 6px; }
    button {
      background: #2563EB;
      color: #FFF;
      border: none;
      border-radius: 10px;
      padding: 7px 12px;
      font-size: 0.82rem;
      font-weight: 600;
      cursor: pointer;
    }
    button.secondary { background: #374151; }
    button:active { opacity: 0.85; }
  </style>
</head>
<body>
  <div class="card">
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

    <div id="authBox" class="auth-box">
      <input id="inpUser" type="text" placeholder="Логін SmartESS (DESS_USERNAME)" autocomplete="username" />
      <input id="inpPass" type="password" placeholder="Пароль SmartESS (DESS_PASSWORD)" autocomplete="current-password" />
      <div class="auth-actions">
        <button class="secondary" onclick="clearCreds()">Очистити</button>
        <button onclick="saveCreds()">Зберегти</button>
      </div>
    </div>

    <div class="footer">
      <span id="updated">Оновлено: —</span>
      <div class="btn-group">
        <button class="secondary" onclick="toggleAuth()">Акаунт</button>
        <button onclick="loadStatus(true)">Оновити</button>
      </div>
    </div>

    <div id="offlineOverlay" class="offline-overlay" onclick="loadStatus(true)">
      <svg width="42" height="42" viewBox="0 0 24 24" fill="none">
        <path fill="#F9FAFB" fill-opacity="0.9" d="M1 9l2 2c2.88-2.88 6.79-4.08 10.53-3.62l2.19-2.19C11.17 3.84 5.14 4.87 1 9zm20 2l2-2c-1.73-1.73-3.77-2.97-5.97-3.72l-2.16 2.16C17.16 8.11 19.26 9.26 21 11zM5 13l2 2c1.13-1.13 2.56-1.79 4.03-1.96l-2.29-2.29C7.35 11.19 6.07 11.95 5 13zm14 0c-.83-.83-1.79-1.49-2.83-1.95l-2.1 2.1c1.1.3 2.12.9 2.93 1.85l2-2zm-10 4l3 3 3-3c-1.65-1.66-4.34-1.66-6 0z"/>
        <path fill="#F87171" d="M3.27 2L2 3.27 20.73 22 22 20.73 3.27 2z"/>
      </svg>
      <div class="offline-title">Немає з’єднання</div>
      <div class="offline-sub">Немає підключення до інтернету</div>
    </div>
  </div>
  <script>
    const LS_USER = 'smartess_user';
    const LS_PASS = 'smartess_pass';

    function toggleAuth(forceShow) {
      const box = document.getElementById('authBox');
      const show = forceShow !== undefined ? forceShow : (box.style.display !== 'block');
      box.style.display = show ? 'block' : 'none';
      if (show) {
        document.getElementById('inpUser').value = localStorage.getItem(LS_USER) || '';
        document.getElementById('inpPass').value = localStorage.getItem(LS_PASS) || '';
      }
    }

    function saveCreds() {
      localStorage.setItem(LS_USER, document.getElementById('inpUser').value.trim());
      localStorage.setItem(LS_PASS, document.getElementById('inpPass').value);
      toggleAuth(false);
      loadStatus(true);
    }

    function clearCreds() {
      localStorage.removeItem(LS_USER);
      localStorage.removeItem(LS_PASS);
      document.getElementById('inpUser').value = '';
      document.getElementById('inpPass').value = '';
      loadStatus(true);
    }

    async function loadStatus(force = false) {
      try {
        const headers = {};
        const u = localStorage.getItem(LS_USER);
        const p = localStorage.getItem(LS_PASS);
        if (u && p) {
          headers['X-Dess-Username'] = u;
          headers['X-Dess-Password'] = p;
        }
        const res = await fetch(force ? '/api/status?refresh=true' : '/api/status', { headers });
        if (!res.ok) throw new Error('HTTP ' + res.status);
        const d = await res.json();
        document.getElementById('offlineOverlay').classList.remove('active');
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
        if (d.label === 'Вкажіть логін') toggleAuth(true);
      } catch (e) {
        document.getElementById('offlineOverlay').classList.add('active');
      }
    }
    window.addEventListener('offline', () => document.getElementById('offlineOverlay').classList.add('active'));
    window.addEventListener('online', () => loadStatus(false));
    loadStatus(false);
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
