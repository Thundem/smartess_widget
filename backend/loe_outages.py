from __future__ import annotations

import asyncio
import html
import logging
import re
import time
from dataclasses import dataclass
from datetime import datetime, timedelta
from typing import Any, Optional
from zoneinfo import ZoneInfo

import httpx

logger = logging.getLogger("smartess.loe")

LOE_API_URL = "https://api.loe.lviv.ua/api/menus?page=1&type=photo-grafic"
VALID_LOE_GROUPS = (
    "1.1",
    "1.2",
    "2.1",
    "2.2",
    "3.1",
    "3.2",
    "4.1",
    "4.2",
    "5.1",
    "5.2",
    "6.1",
    "6.2",
)

_BLOCK_TAG_RE = re.compile(r"</?(?:p|div|br|li|tr|h\d)[^>]*>", re.IGNORECASE)
_ANY_TAG_RE = re.compile(r"<[^>]+>")
_DATE_HEADER_RE = re.compile(
    r"Графік\s+погодинних\s+відключень\s+на\s+(\d{2}\.\d{2}\.\d{4})",
    re.IGNORECASE,
)
_UPDATED_AT_RE = re.compile(
    r"Інформація\s+станом\s+на\s+(\d{1,2}:\d{2})(?:\s+(\d{2}\.\d{2}\.\d{4}))?",
    re.IGNORECASE,
)
_INTERVAL_RE = re.compile(
    r"(?:з\s*)?(\d{1,2}:\d{2})\s*(?:до|[-–—])\s*(\d{1,2}:\d{2})",
    re.IGNORECASE,
)
_SUBCLAUSE_SPLIT_RE = re.compile(
    r"(?=(?:електроенергі[їя]\s+(?:немає|не\s+буде|є)|"
    r"світл[ао]\s+(?:немає|не\s+буде|є)|"
    r"живлення\s+(?:немає|не\s+буде|є)|"
    r"відключен\w+|вимкнен\w+|знеструмлен\w+))",
    re.IGNORECASE,
)
_NO_OUTAGES_PHRASE_RE = re.compile(
    r"(?:відключень|вимкнень|знеструмлень|обмежень)\s+(?:немає|не\s+буде|не\s+планується|не\s+застосов)|"
    r"не\s+(?:планується|плануються|застосовується|застосовуються|діють)",
    re.IGNORECASE,
)
_POWER_PRESENT_RE = re.compile(
    r"(?:електроенергія|світло|живлення)\s+є\b",
    re.IGNORECASE,
)
_POWER_ABSENT_RE = re.compile(
    r"(?:електроенергії|світла|живлення)\s+(?:немає|не\s+буде)|"
    r"без\s+(?:світла|електроенергії)|"
    r"(?:відключен\w+|вимкнен\w+|знеструмлен\w+)",
    re.IGNORECASE,
)


def _extract_outage_intervals_from_tail(tail: str) -> list[tuple[str, str]]:
    """
    Витягує ЛИШЕ інтервали реальної відсутності світла.
    Ігнорує фрази на кшталт «Електроенергія є з 00:00 до 24:00» або «Відключень немає».
    """
    result: list[tuple[str, str]] = []
    for sentence in re.split(r"[.!;]+", tail):
        s_clean = sentence.strip()
        if not s_clean:
            continue
        for chunk in _SUBCLAUSE_SPLIT_RE.split(s_clean):
            c = chunk.strip(" ,\t-")
            if not c:
                continue
            if _NO_OUTAGES_PHRASE_RE.search(c):
                continue
            has_present = bool(_POWER_PRESENT_RE.search(c))
            has_absent = bool(_POWER_ABSENT_RE.search(c))
            # Якщо у фрагменті написано «Електроенергія є з 00:00 до 24:00» — це наявність світла, а не вимкнення!
            if has_present and not has_absent:
                continue
            for start_raw, end_raw in _INTERVAL_RE.findall(c):
                result.append((_format_hhmm(start_raw), _format_hhmm(end_raw)))
    return result


def normalize_loe_group(raw: Optional[str]) -> Optional[str]:
    if not raw:
        return None
    cleaned = raw.strip().lower().replace("група", "").replace(",", ".").strip()
    if cleaned in VALID_LOE_GROUPS:
        return cleaned
    return None


@dataclass(frozen=True)
class OutageInterval:
    start: str
    end: str
    start_h: float
    today_end_h: float
    label: str
    continues_tomorrow: bool

    def to_dict(self) -> dict[str, Any]:
        return {
            "start": self.start,
            "end": self.end,
            "start_h": round(self.start_h, 4),
            "today_end_h": round(self.today_end_h, 4),
            "label": self.label,
            "continues_tomorrow": self.continues_tomorrow,
        }


@dataclass(frozen=True)
class LoeGroupSchedule:
    group: str
    date: str
    updated_time: str
    has_outages: bool
    total_minutes_today: int
    total_hours_text: str
    has_spillover: bool
    intervals: list[OutageInterval]
    is_Unavailable: bool = False

    def to_dict(self) -> dict[str, Any]:
        return {
            "group": self.group,
            "date": self.date,
            "updated_time": self.updated_time,
            "has_outages": self.has_outages,
            "total_minutes_today": self.total_minutes_today,
            "total_hours_text": self.total_hours_text,
            "has_spillover": self.has_spillover,
            "intervals": [it.to_dict() for it in self.intervals],
        }


def _hhmm_to_hours(hhmm: str, *, is_end: bool = False) -> Optional[float]:
    parts = hhmm.strip().split(":")
    if len(parts) != 2:
        return None
    try:
        h = int(parts[0])
        m = int(parts[1])
    except ValueError:
        return None
    if h == 24 and m == 0:
        return 24.0
    if is_end and h == 0 and m == 0:
        return 24.0
    if not (0 <= h <= 23 and 0 <= m <= 59):
        return None
    return h + (m / 60.0)


def _format_hhmm(hhmm: str) -> str:
    parts = hhmm.strip().split(":")
    if len(parts) != 2:
        return hhmm.strip()
    return f"{int(parts[0]):02d}:{int(parts[1]):02d}"


def format_duration_ua(total_minutes: int, *, has_spillover: bool = False) -> str:
    if total_minutes <= 0:
        return "0 год"
    h = total_minutes // 60
    m = total_minutes % 60
    if h > 0 and m > 0:
        base = f"{h} год {m} хв"
    elif h > 0:
        base = f"{h} год"
    else:
        base = f"{m} хв"
    return f"{base}+" if has_spillover else base


def html_to_clean_text(raw_html: str) -> str:
    replaced = _BLOCK_TAG_RE.sub("\n", raw_html)
    stripped = _ANY_TAG_RE.sub(" ", replaced)
    unescaped = html.unescape(stripped).replace("\xa0", " ")
    lines = []
    for line in unescaped.splitlines():
        compact = re.sub(r"[ \t]+", " ", line).strip()
        if compact:
            lines.append(compact)
    return "\n".join(lines)


_ARCHIVE_MENU_NAMES = frozenset({"arhiv", "archive", "архів"})


def _is_valid_loe_menu_payload(node: Any) -> bool:
    """Перевіряє, чи відповідь є валідним меню photo-grafic з api.loe.lviv.ua (Today / Tomorrow)."""
    if not isinstance(node, dict):
        return False
    members = node.get("hydra:member")
    if not isinstance(members, list):
        return False
    for m in members:
        if not isinstance(m, dict):
            continue
        items = m.get("menuItems")
        if isinstance(items, list) and any(
            isinstance(it, dict)
            and str(it.get("name", "")).strip().lower() in ("today", "tomorrow")
            for it in items
        ):
            return True
    return False


def _collect_raw_html_blocks(node: Any, collected: list[str]) -> None:
    if isinstance(node, dict):
        name_lower = str(node.get("name", "")).strip().lower()
        # Пропускаємо гілку «Arhiv» (~1000 архівних графіків з 2024 року, включно з шаблоном 00:00–00:00)
        if name_lower in _ARCHIVE_MENU_NAMES:
            return
        raw_html = node.get("rawHtml") or node.get("rawMobileHtml")
        if isinstance(raw_html, str) and raw_html.strip():
            collected.append(raw_html)
        for k, v in node.items():
            if k in ("rawHtml", "rawMobileHtml"):
                continue
            _collect_raw_html_blocks(v, collected)
    elif isinstance(node, list):
        for item in node:
            _collect_raw_html_blocks(item, collected)


@dataclass
class _ParsedDaySheet:
    date_str: str
    updated_time: str
    group_raw_intervals: dict[str, list[tuple[str, str]]]


def _parse_single_html_sheet(raw_html: str) -> Optional[_ParsedDaySheet]:
    text = html_to_clean_text(raw_html)
    if "Група" not in text and "Графік" not in text:
        return None

    date_match = _DATE_HEADER_RE.search(text)
    date_str = date_match.group(1) if date_match else ""

    upd_match = _UPDATED_AT_RE.search(text)
    updated_time = _format_hhmm(upd_match.group(1)) if upd_match else ""

    group_map: dict[str, list[tuple[str, str]]] = {}
    for grp in VALID_LOE_GROUPS:
        grp_pattern = re.compile(
            rf"Група\s+{re.escape(grp)}\.?\s*([^\n]+)",
            re.IGNORECASE,
        )
        m = grp_pattern.search(text)
        if not m:
            continue
        tail = m.group(1)
        group_map[grp] = _extract_outage_intervals_from_tail(tail)

    if not group_map and not date_str:
        return None

    return _ParsedDaySheet(
        date_str=date_str,
        updated_time=updated_time,
        group_raw_intervals=group_map,
    )


def parse_loe_payload_for_group(
    payload: Any,
    group: str,
    *,
    now: Optional[datetime] = None,
    tz: Optional[ZoneInfo] = None,
) -> Optional[LoeGroupSchedule]:
    norm_group = normalize_loe_group(group)
    if not norm_group:
        return None

    target_tz = tz or ZoneInfo("Europe/Kyiv")
    ref_now = now or datetime.now(tz=target_tz)
    today_str = ref_now.strftime("%d.%m.%Y")
    tomorrow_str = (ref_now + timedelta(days=1)).strftime("%d.%m.%Y")

    html_blocks: list[str] = []
    if isinstance(payload, str):
        html_blocks.append(payload)
    else:
        _collect_raw_html_blocks(payload, html_blocks)

    sheets: list[_ParsedDaySheet] = []
    for block in html_blocks:
        parsed = _parse_single_html_sheet(block)
        if parsed and norm_group in parsed.group_raw_intervals:
            sheets.append(parsed)

    if not sheets:
        if _is_valid_loe_menu_payload(payload):
            return LoeGroupSchedule(
                group=norm_group,
                date=today_str,
                updated_time="",
                has_outages=False,
                total_minutes_today=0,
                total_hours_text="0 год",
                has_spillover=False,
                intervals=[],
            )
        return None

    today_sheet: Optional[_ParsedDaySheet] = None
    tomorrow_sheet: Optional[_ParsedDaySheet] = None

    for s in sheets:
        if s.date_str == today_str:
            today_sheet = s
        elif s.date_str == tomorrow_str:
            tomorrow_sheet = s

    if today_sheet is None:
        # Підставляємо аркуш без дати ЛИШЕ якщо заголовок дати не було розпізнано.
        # Якщо ж усі аркуші мають інші дати (наприклад, опубліковано тільки завтрашній або вчорашній графік) —
        # сьогодні вимкнень немає.
        undated = next((s for s in reversed(sheets) if not s.date_str), None)
        if undated is not None:
            today_sheet = undated
        else:
            latest_upd = sheets[-1].updated_time
            return LoeGroupSchedule(
                group=norm_group,
                date=today_str,
                updated_time=latest_upd,
                has_outages=False,
                total_minutes_today=0,
                total_hours_text="0 год",
                has_spillover=False,
                intervals=[],
            )

    raw_today_pairs = today_sheet.group_raw_intervals.get(norm_group, [])
    raw_tomorrow_pairs = (
        tomorrow_sheet.group_raw_intervals.get(norm_group, [])
        if tomorrow_sheet is not None
        else []
    )

    # Перевіряємо, чи починається завтрашній день із вимкнення о 00:00 (продовження нічного слота)
    tomorrow_midnight_end: Optional[str] = None
    for t_start, t_end in raw_tomorrow_pairs:
        if t_start == "00:00":
            tomorrow_midnight_end = t_end
            break

    intervals: list[OutageInterval] = []
    total_minutes = 0
    has_spillover = False

    for s_str, e_str in raw_today_pairs:
        s_h = _hhmm_to_hours(s_str, is_end=False)
        e_h = _hhmm_to_hours(e_str, is_end=True)
        if s_h is None or e_h is None:
            continue

        # Випадок 1: інтервал прямо записаний як перехід через північ (напр. 21:00 - 02:00)
        if e_h < s_h:
            continues = True
            today_end = 24.0
            display_end = e_str
        # Випадок 2: сьогодні вимкнення до 24:00 (або 00:00), і в завтрашньому графіку воно триває з 00:00 до XX:XX
        elif e_h >= 24.0 and tomorrow_midnight_end is not None:
            continues = True
            today_end = 24.0
            display_end = tomorrow_midnight_end
        else:
            continues = False
            today_end = min(24.0, e_h)
            display_end = "24:00" if e_str == "00:00" else e_str

        dur_min = max(0, int(round((today_end - s_h) * 60)))
        if dur_min == 0 and not continues:
            continue

        total_minutes += dur_min
        if continues:
            has_spillover = True

        intervals.append(
            OutageInterval(
                start=s_str,
                end=display_end,
                start_h=max(0.0, min(24.0, s_h)),
                today_end_h=today_end,
                label=f"{s_str}–{display_end}",
                continues_tomorrow=continues,
            )
        )

    has_outages = len(intervals) > 0
    return LoeGroupSchedule(
        group=norm_group,
        date=today_sheet.date_str or today_str,
        updated_time=today_sheet.updated_time,
        has_outages=has_outages,
        total_minutes_today=total_minutes,
        total_hours_text=format_duration_ua(total_minutes, has_spillover=has_spillover),
        has_spillover=has_spillover,
        intervals=intervals,
    )


class LoeOutageService:
    """
    Асинхронний сервіс отримання та кешування графіків погодинних відключень
    із офіційного API Львівобленерго (`api.loe.lviv.ua`).
    """

    def __init__(
        self,
        *,
        api_url: str = LOE_API_URL,
        cache_ttl_seconds: int = 180,
        tz_name: str = "Europe/Kyiv",
        timeout_seconds: float = 10.0,
        http_client: Optional[httpx.AsyncClient] = None,
    ) -> None:
        self.api_url = api_url
        self.cache_ttl_seconds = cache_ttl_seconds
        self.timeout_seconds = timeout_seconds
        self._external_client = http_client
        self._lock = asyncio.Lock()
        self._cached_payload: Any = None
        self._fetched_at_mono: Optional[float] = None
        self._fetched_time_str: str = ""
        try:
            self.tz = ZoneInfo(tz_name)
        except Exception:
            self.tz = ZoneInfo("UTC")

    def _is_cache_fresh(self, force_refresh: bool = False) -> bool:
        if self._cached_payload is None or self._fetched_at_mono is None:
            return False
        age = time.monotonic() - self._fetched_at_mono
        if force_refresh:
            return age < 5.0
        return age < self.cache_ttl_seconds

    async def _fetch_raw_payload(self) -> Any:
        headers = {
            "Accept": "application/json, text/plain, */*",
            "User-Agent": (
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
                "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
            ),
            "Referer": "https://poweron.loe.lviv.ua/",
            "Origin": "https://poweron.loe.lviv.ua",
        }
        if self._external_client is not None:
            resp = await self._external_client.get(self.api_url, headers=headers)
            resp.raise_for_status()
            return resp.json()

        async with httpx.AsyncClient(
            timeout=self.timeout_seconds,
            follow_redirects=True,
        ) as client:
            resp = await client.get(self.api_url, headers=headers)
            resp.raise_for_status()
            return resp.json()

    async def get_group_schedule(
        self,
        group: Optional[str],
        *,
        force_refresh: bool = False,
    ) -> Optional[dict[str, Any]]:
        norm_group = normalize_loe_group(group)
        if not norm_group:
            return None

        payload = self._cached_payload
        if not self._is_cache_fresh(force_refresh=force_refresh):
            async with self._lock:
                if not self._is_cache_fresh(force_refresh=force_refresh):
                    try:
                        payload = await self._fetch_raw_payload()
                        self._cached_payload = payload
                        self._fetched_at_mono = time.monotonic()
                        self._fetched_time_str = datetime.now(tz=self.tz).strftime("%H:%M")
                    except Exception as exc:
                        logger.warning("Failed to fetch LOE outage schedule: %s", exc)
                        payload = self._cached_payload

        if payload is None:
            return None

        now_local = datetime.now(tz=self.tz)
        parsed = parse_loe_payload_for_group(payload, norm_group, now=now_local, tz=self.tz)
        if not parsed:
            return None
        out = parsed.to_dict()
        checked_str = self._fetched_time_str or now_local.strftime("%H:%M")
        out["loe_published_time"] = parsed.updated_time
        out["checked_time"] = checked_str
        out["updated_time"] = checked_str
        return out
