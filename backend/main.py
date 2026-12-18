from __future__ import annotations

import asyncio
import logging
import os
import time
from dataclasses import dataclass
from datetime import datetime
from typing import Optional
from zoneinfo import ZoneInfo

import httpx
from dotenv import load_dotenv
from fastapi import FastAPI, Query
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import HTMLResponse
from pydantic import BaseModel, Field

from dessmonitor import DEFAULT_COMPANY_KEY, DessmonitorClient, DessmonitorError
from status_logic import PowerStatus, STATUS_META, TelemetrySlice, evaluate_status

load_dotenv()

logging.basicConfig(
    level=os.getenv("LOG_LEVEL", "INFO").upper(),
    format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
)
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
    cache_warm: bool
    cache_age_seconds: Optional[int]
    last_error: Optional[str]


class StatusCacheService:
    """
    In-memory cache coordinator protecting Dessmonitor API from concurrent requests
    and serving stale cache gracefully during upstream outages.
    """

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
            # Double-check after acquiring lock so parallel requests share single upstream fetch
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
                meta = STATUS_META[PowerStatus.OFFLINE]
                return {
                    "status": PowerStatus.OFFLINE.value,
                    "label": meta["label"],
                    "color": meta["color"],
                    "grid_v": 0.0,
                    "pv_w": 0,
                    "load_w": 0,
                    "bat_v": 0.0,
                    "bat_soc": None,
                    "is_stale": True,
                    "updated_at": now_dt.isoformat(timespec="seconds"),
                    "updated_time_short": now_dt.strftime("%H:%M"),
                }


def create_app(
    settings: Optional[Settings] = None,
    dess_client: Optional[DessmonitorClient] = None,
) -> FastAPI:
    cfg = settings or Settings.from_env()
    client = dess_client or DessmonitorClient(
        base_url=cfg.dess_base_url,
        username=cfg.dess_username,
        password=cfg.dess_password,
        company_key=cfg.dess_company_key,
        token=cfg.dess_token,
        secret=cfg.dess_secret,
        pn=cfg.dess_pn,
        sn=cfg.dess_sn,
        devcode=cfg.dess_devcode,
        devaddr=cfg.dess_devaddr,
        tz_name=cfg.tz_name,
    )
    cache_service = StatusCacheService(settings=cfg, client=client)

    app = FastAPI(
        title="SmartESS / Dessmonitor Inverter Status API",
        description="Уніфікований сервіс моніторингу інвертора для мобільних віджетів iOS та Android.",
        version="1.0.0",
    )
    app.state.cache_service = cache_service

    app.add_middleware(
        CORSMiddleware,
        allow_origins=["*"],
        allow_methods=["GET"],
        allow_headers=["*"],
    )

    @app.get("/api/status", response_model=StatusResponse, tags=["Widget"])
    async def get_inverter_status(
        refresh: bool = Query(
            default=False,
            description="Примусово оновити кеш (із захисним cooldown 10 с)",
        ),
    ) -> dict[str, object]:
        return await cache_service.get_status(force_refresh=refresh)

    @app.get("/health", response_model=HealthResponse, tags=["System"])
    async def health_check() -> HealthResponse:
        return HealthResponse(
            status="ok",
            cache_warm=cache_service.cache_warm,
            cache_age_seconds=cache_service.cache_age_seconds,
            last_error=cache_service.last_error,
        )

    @app.get("/", response_class=HTMLResponse, include_in_schema=False)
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
      width: 100%;
      max-width: 360px;
      background: #111827;
      border: 1px solid #1F2937;
      border-radius: 24px;
      padding: 24px;
      box-shadow: 0 20px 40px rgba(0, 0, 0, 0.45);
    }
    .top-row {
      display: flex;
      align-items: center;
      justify-content: space-between;
      margin-bottom: 20px;
    }
    .status-pill {
      display: flex;
      align-items: center;
      gap: 10px;
      font-size: 1.05rem;
      font-weight: 600;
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
      padding: 3px 8px;
      border-radius: 999px;
      background: rgba(245, 158, 11, 0.15);
      color: #FBBF24;
      display: none;
    }
    .pv-row {
      font-size: 2.25rem;
      font-weight: 700;
      letter-spacing: -0.02em;
      margin: 8px 0 22px;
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
    .footer {
      display: flex;
      align-items: center;
      justify-content: space-between;
      font-size: 0.82rem;
      color: #9CA3AF;
      padding-top: 12px;
      border-top: 1px solid #1F2937;
    }
    button {
      background: #2563EB;
      color: #FFF;
      border: none;
      border-radius: 10px;
      padding: 7px 14px;
      font-size: 0.82rem;
      font-weight: 600;
      cursor: pointer;
    }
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
    <div id="pv" class="pv-row">☀️ — Вт</div>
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
        <div id="grid" class="metric-val">— В</div>
      </div>
      <div class="metric">
        <div class="metric-label">Напруга АКБ</div>
        <div id="batv" class="metric-val">— В</div>
      </div>
    </div>
    <div class="footer">
      <span id="updated">Оновлено: —</span>
      <button onclick="loadStatus(true)">Оновити</button>
    </div>
  </div>
  <script>
    async function loadStatus(force = false) {
      try {
        const res = await fetch(force ? '/api/status?refresh=true' : '/api/status');
        const d = await res.json();
        const dot = document.getElementById('dot');
        dot.style.background = d.color;
        dot.style.color = d.color;
        document.getElementById('label').textContent = d.label;
        document.getElementById('stale').style.display = d.is_stale ? 'inline-block' : 'none';
        document.getElementById('pv').textContent = `☀️ ${d.pv_w} Вт`;
        document.getElementById('load').textContent = `⚡ ${d.load_w} Вт`;
        document.getElementById('bat').textContent =
          (d.bat_soc !== null && d.bat_soc > 0) ? `🔋 ${d.bat_soc}%` : `🔋 ${d.bat_v} В`;
        document.getElementById('grid').textContent = `${d.grid_v} В`;
        document.getElementById('batv').textContent = `${d.bat_v} В`;
        document.getElementById('updated').textContent = `Оновлено о ${d.updated_time_short}`;
      } catch (e) {
        document.getElementById('label').textContent = 'Помилка з’єднання';
      }
    }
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
