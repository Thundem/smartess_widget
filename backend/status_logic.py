from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime, timezone
from enum import Enum
from typing import Optional


class PowerStatus(str, Enum):
    GRID = "GRID"
    BATTERY = "BATTERY"
    OFFLINE = "OFFLINE"


STATUS_META: dict[PowerStatus, dict[str, str]] = {
    PowerStatus.GRID: {
        "label": "Мережа є",
        "color": "#10B981",
    },
    PowerStatus.BATTERY: {
        "label": "Від АКБ",
        "color": "#F59E0B",
    },
    PowerStatus.OFFLINE: {
        "label": "Немає світла",
        "color": "#EF4444",
    },
}


@dataclass(frozen=True)
class TelemetrySlice:
    grid_v: float
    pv_w: float
    load_w: float
    bat_v: float
    bat_soc: Optional[float]
    last_update_ts: datetime
    device_offline: bool = False


@dataclass(frozen=True)
class StatusEvaluation:
    status: PowerStatus
    label: str
    color: str
    grid_v: float
    pv_w: int
    load_w: int
    bat_v: float
    bat_soc: Optional[int]
    is_stale: bool
    updated_at: str
    updated_time_short: str

    def to_dict(self) -> dict[str, object]:
        return {
            "status": self.status.value,
            "label": self.label,
            "color": self.color,
            "grid_v": self.grid_v,
            "pv_w": self.pv_w,
            "load_w": self.load_w,
            "bat_v": self.bat_v,
            "bat_soc": self.bat_soc,
            "is_stale": self.is_stale,
            "updated_at": self.updated_at,
            "updated_time_short": self.updated_time_short,
        }


def normalize_bat_soc(raw_soc: Optional[float]) -> Optional[int]:
    """
    Returns valid integer SOC (1..100) if BMS data is active (> 0),
    or None when BMS link (PCS -> RS485) is inactive / reports 0 or null.
    """
    if raw_soc is None:
        return None
    rounded = int(round(float(raw_soc)))
    if rounded <= 0:
        return None
    return min(rounded, 100)


def evaluate_status(
    telemetry: TelemetrySlice,
    *,
    now: Optional[datetime] = None,
    stale_timeout_minutes: int = 15,
    grid_voltage_threshold: float = 180.0,
    force_stale: bool = False,
) -> StatusEvaluation:
    """
    Evaluates power supply status (GRID / BATTERY / OFFLINE) per specification section 4.3.

    Rules:
    1. OFFLINE ("Немає світла"):
       - More than `stale_timeout_minutes` elapsed since `last_update_ts`, OR
       - `grid_v < 50` and `load_w == 0`
    2. GRID ("Мережа є"):
       - `grid_v >= grid_voltage_threshold` (default 180 V)
    3. BATTERY ("Від АКБ"):
       - `grid_v < 50` and `load_w > 0` (as well as brownout `50 <= grid_v < threshold` when `load_w > 0`)
    """
    ts = telemetry.last_update_ts
    if ts.tzinfo is None:
        local_tz = datetime.now().astimezone().tzinfo or timezone.utc
        ts = ts.replace(tzinfo=local_tz)

    reference_now = now or datetime.now(ts.tzinfo)
    if reference_now.tzinfo is None:
        reference_now = reference_now.replace(tzinfo=ts.tzinfo)

    elapsed_seconds = (reference_now - ts).total_seconds()
    is_timeout_exceeded = telemetry.device_offline or (
        elapsed_seconds > (stale_timeout_minutes * 60)
    )

    grid_v = round(max(0.0, float(telemetry.grid_v)), 1)
    pv_w = max(0, int(round(float(telemetry.pv_w))))
    load_w = max(0, int(round(float(telemetry.load_w))))
    bat_v = round(max(0.0, float(telemetry.bat_v)), 1)
    bat_soc = normalize_bat_soc(telemetry.bat_soc)

    if is_timeout_exceeded or (grid_v < 50.0 and load_w == 0):
        power_status = PowerStatus.OFFLINE
    elif grid_v >= grid_voltage_threshold:
        power_status = PowerStatus.GRID
    elif load_w > 0:
        power_status = PowerStatus.BATTERY
    else:
        power_status = PowerStatus.OFFLINE

    meta = STATUS_META[power_status]
    is_stale = bool(force_stale or is_timeout_exceeded)

    return StatusEvaluation(
        status=power_status,
        label=meta["label"],
        color=meta["color"],
        grid_v=grid_v,
        pv_w=pv_w,
        load_w=load_w,
        bat_v=bat_v,
        bat_soc=bat_soc,
        is_stale=is_stale,
        updated_at=ts.isoformat(timespec="seconds"),
        updated_time_short=ts.strftime("%H:%M"),
    )
