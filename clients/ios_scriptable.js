// Variables used by Scriptable.
// These must be at the very top of the file. Do not edit.
// icon-color: deep-gray; icon-glyph: bolt;

/**
 * SmartESS / Dessmonitor Inverter Status Widget (iOS Scriptable)
 * Рекомендована назва скрипта в додатку Scriptable: smartess_widget
 *
 * Підтримує:
 * - Передачу URL бекенду через параметр віджета (Widget Parameter) або DEFAULT_BACKEND_URL
 * - Автоматичний фолбек bat_soc (%) -> bat_v (В), коли BMS (RS485) неактивний
 * - Локальний кеш на пристрої при тимчасовій втраті інтернету на iPhone
 * - Клік по віджету: відкриття веб-панелі або примусове оновлення скрипта
 */

// ===================== НАЛАШТУВАННЯ =====================
const DEFAULT_BACKEND_URL = "https://your-backend.example.com";
const REQUEST_TIMEOUT_SECONDS = 10;
const REFRESH_INTERVAL_MINUTES = 5;

// Режим кліку на віджет: "web" (відкрити веб-панель бекенду) або "reload" (примусово перезапустити скрипт)
const TAP_ACTION_MODE = "web";
const WEB_PANEL_CUSTOM_URL = ""; // Залиште порожнім, щоб відкривати BACKEND_URL
// ========================================================

const BG_COLOR_PRIMARY = "#111827";
const BG_COLOR_SECONDARY = "#1A2333";
const TEXT_PRIMARY = "#F9FAFB";
const TEXT_MUTED = "#9CA3AF";
const FALLBACK_OFFLINE_COLOR = "#EF4444";

function resolveBackendUrl() {
  const param = (args.widgetParameter || "").trim();
  const raw = param.length > 0 ? param : DEFAULT_BACKEND_URL;
  return raw.replace(/\/+$/, "");
}

function getCacheFilePath() {
  const fm = FileManager.local();
  return fm.joinPath(fm.cacheDirectory(), "smartess_status_cache.json");
}

function saveLocalCache(payload) {
  try {
    const fm = FileManager.local();
    fm.writeString(getCacheFilePath(), JSON.stringify(payload));
  } catch (_) {
    // Ігноруємо помилки запису локального кешу
  }
}

function readLocalCache() {
  try {
    const fm = FileManager.local();
    const path = getCacheFilePath();
    if (fm.fileExists(path)) {
      const parsed = JSON.parse(fm.readString(path));
      parsed.is_stale = true;
      return parsed;
    }
  } catch (_) {
    // Ігноруємо пошкоджений кеш
  }
  return null;
}

async function fetchStatus(baseUrl, forceRefresh = false) {
  const endpoint = `${baseUrl}/api/status${forceRefresh ? "?refresh=true" : ""}`;
  const req = new Request(endpoint);
  req.method = "GET";
  req.timeoutInterval = REQUEST_TIMEOUT_SECONDS;
  req.headers = { Accept: "application/json" };

  try {
    const data = await req.loadJSON();
    if (data && typeof data.status === "string") {
      saveLocalCache(data);
      return data;
    }
    throw new Error("Некоректний формат JSON від бекенду");
  } catch (err) {
    const cached = readLocalCache();
    if (cached) {
      return cached;
    }
    const now = new Date();
    const hh = String(now.getHours()).padStart(2, "0");
    const mm = String(now.getMinutes()).padStart(2, "0");
    return {
      status: "OFFLINE",
      label: "Немає зв’язку",
      color: FALLBACK_OFFLINE_COLOR,
      grid_v: 0.0,
      pv_w: 0,
      load_w: 0,
      bat_v: 0.0,
      bat_soc: null,
      is_stale: true,
      updated_at: now.toISOString(),
      updated_time_short: `${hh}:${mm}`,
    };
  }
}

function formatBatteryMetric(data) {
  const hasValidSoc =
    data.bat_soc !== null &&
    data.bat_soc !== undefined &&
    Number(data.bat_soc) > 0;

  if (hasValidSoc) {
    return `🔋 ${Math.round(Number(data.bat_soc))}%`;
  }
  const voltage = Number(data.bat_v || 0).toFixed(1);
  return `🔋 ${voltage} В`;
}

function configureTapAction(widget, baseUrl) {
  if (TAP_ACTION_MODE === "reload") {
    const scriptName = encodeURIComponent(Script.name());
    widget.url = `scriptable:///run/${scriptName}?refresh=1`;
  } else {
    widget.url = WEB_PANEL_CUSTOM_URL.trim() || baseUrl;
  }
}

function buildWidget(data, baseUrl) {
  const isMedium = config.widgetFamily === "medium";
  const widget = new ListWidget();

  const gradient = new LinearGradient();
  gradient.locations = [0, 1];
  gradient.colors = [new Color(BG_COLOR_PRIMARY), new Color(BG_COLOR_SECONDARY)];
  widget.backgroundGradient = gradient;
  widget.setPadding(14, 15, 14, 15);

  // Планування наступного автооновлення iOS Timeline
  widget.refreshAfterDate = new Date(
    Date.now() + REFRESH_INTERVAL_MINUTES * 60 * 1000
  );
  configureTapAction(widget, baseUrl);

  const statusColorHex = data.color || FALLBACK_OFFLINE_COLOR;
  const statusColor = new Color(statusColorHex);

  // 1. Верхній рядок: кольоровий індикатор + текст стану (label)
  const topRow = widget.addStack();
  topRow.layoutHorizontally();
  topRow.centerAlignContent();

  const dot = topRow.addText("●");
  dot.font = Font.systemFont(12);
  dot.textColor = statusColor;

  topRow.addSpacer(6);

  const statusText = topRow.addText(data.label || "Невідомо");
  statusText.font = Font.semiboldSystemFont(isMedium ? 15 : 13);
  statusText.textColor = new Color(TEXT_PRIMARY);
  statusText.lineLimit = 1;
  statusText.minimumScaleFactor = 0.8;

  if (data.is_stale) {
    topRow.addSpacer();
    const staleTag = topRow.addText("⟳");
    staleTag.font = Font.mediumSystemFont(11);
    staleTag.textColor = new Color("#FBBF24");
  }

  widget.addSpacer();

  // 2. Центральний рядок (акцентний, великий шрифт): генерація PV
  const pvRow = widget.addStack();
  pvRow.layoutHorizontally();
  pvRow.centerAlignContent();

  const pvValue = Math.round(Number(data.pv_w || 0));
  const pvText = pvRow.addText(`☀️ ${pvValue} Вт`);
  pvText.font = Font.boldRoundedSystemFont(isMedium ? 28 : 22);
  pvText.textColor = new Color(TEXT_PRIMARY);
  pvText.lineLimit = 1;
  pvText.minimumScaleFactor = 0.7;

  if (isMedium && Number(data.grid_v || 0) > 0) {
    pvRow.addSpacer();
    const gridBadge = pvRow.addText(`${Number(data.grid_v).toFixed(0)} В`);
    gridBadge.font = Font.mediumRoundedSystemFont(14);
    gridBadge.textColor = statusColor;
  }

  widget.addSpacer();

  // 3. Нижній рядок (дрібний шрифт): навантаження + батарея + час актуальності
  const loadValue = Math.round(Number(data.load_w || 0));
  const batteryText = formatBatteryMetric(data);
  const timeShort = data.updated_time_short || "--:--";

  const bottomRow = widget.addStack();
  bottomRow.layoutHorizontally();
  bottomRow.centerAlignContent();

  const footerLine = `⚡ ${loadValue} Вт · ${batteryText} · ${timeShort}`;
  const bottomText = bottomRow.addText(footerLine);
  bottomText.font = Font.mediumSystemFont(isMedium ? 12 : 10.5);
  bottomText.textColor = new Color(TEXT_MUTED);
  bottomText.lineLimit = 1;
  bottomText.minimumScaleFactor = 0.65;

  return widget;
}

async function main() {
  const baseUrl = resolveBackendUrl();
  const forceRefresh =
    args.queryParameters && args.queryParameters.refresh === "1";
  const statusData = await fetchStatus(baseUrl, forceRefresh);
  const widget = buildWidget(statusData, baseUrl);

  if (config.runsInWidget) {
    Script.setWidget(widget);
  } else {
    await widget.presentSmall();
  }
  Script.complete();
}

await main();
