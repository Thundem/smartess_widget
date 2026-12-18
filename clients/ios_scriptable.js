// Variables used by Scriptable.
// These must be at the very top of the file. Do not edit.
// icon-color: deep-gray; icon-glyph: bolt;

/**
 * SmartESS / Dessmonitor Inverter Status Widget (iOS Scriptable)
 * Рекомендована назва скрипта в додатку Scriptable: smartess_widget
 *
 * Як ввести логін і пароль на iPhone:
 * 1) Найпростіший спосіб (рекомендовано): просто натисніть ▶️ (Play) у додатку Scriptable —
 *    відкриється вікно налаштування URL сервера, логіна та пароля SmartESS.
 *    Дані безпечно зберігаються в системному сховищі iOS Keychain!
 * 2) АБО передайте їх прямо в полі "Parameter" віджета на робочому столі iOS:
 *    - Формат 1: login:password (використає збережений URL сервера)
 *    - Формат 2: https://your-app.onrender.com|login|password
 */

// ===================== НАЛАШТУВАННЯ ЗА ЗАМОВЧУВАННЯМ =====================
const DEFAULT_BACKEND_URL = "https://your-backend.onrender.com";
const REQUEST_TIMEOUT_SECONDS = 12;
const REFRESH_INTERVAL_MINUTES = 5;

// Режим кліку на віджет: "web" (відкрити веб-панель бекенду) або "reload" (оновити скрипт)
const TAP_ACTION_MODE = "web";
const WEB_PANEL_CUSTOM_URL = "";
// =========================================================================

const KEYCHAIN_URL_KEY = "smartess_widget_backend_url";
const KEYCHAIN_USER_KEY = "smartess_widget_username";
const KEYCHAIN_PASS_KEY = "smartess_widget_password";

const BG_COLOR_PRIMARY = "#111827";
const BG_COLOR_SECONDARY = "#1A2333";
const TEXT_PRIMARY = "#F9FAFB";
const TEXT_MUTED = "#9CA3AF";
const FALLBACK_OFFLINE_COLOR = "#EF4444";

function getKeychainValue(key) {
  try {
    if (Keychain.contains(key)) {
      return Keychain.get(key) || "";
    }
  } catch (_) {}
  return "";
}

function setKeychainValue(key, val) {
  if (val && val.length > 0) {
    Keychain.set(key, val);
  } else if (Keychain.contains(key)) {
    Keychain.remove(key);
  }
}

function cleanUrl(rawUrl) {
  return (rawUrl || "").trim().replace(/\/+$/, "");
}

function resolveConnectionConfig() {
  let baseUrl = cleanUrl(getKeychainValue(KEYCHAIN_URL_KEY) || DEFAULT_BACKEND_URL);
  let username = getKeychainValue(KEYCHAIN_USER_KEY).trim();
  let password = getKeychainValue(KEYCHAIN_PASS_KEY);

  const param = (args.widgetParameter || "").trim();
  if (param.length > 0) {
    if (param.includes("|")) {
      // Формат: https://server.onrender.com|login|password
      const parts = param.split("|");
      if (parts[0].trim()) baseUrl = cleanUrl(parts[0]);
      if (parts[1] !== undefined) username = parts[1].trim();
      if (parts[2] !== undefined) password = parts.slice(2).join("|");
    } else if (/^https?:\/\//i.test(param)) {
      // Лише URL сервера
      baseUrl = cleanUrl(param);
    } else if (param.includes(":")) {
      // Формат: login:password
      const idx = param.indexOf(":");
      username = param.slice(0, idx).trim();
      password = param.slice(idx + 1);
    }
  }

  return { baseUrl, username, password };
}

async function promptCredentialsSetup(currentConfig) {
  const alert = new Alert();
  alert.title = "Налаштування SmartESS";
  alert.message =
    "Вкажіть URL вашого сервера на Render та облікові дані SmartESS / Dessmonitor. Пароль зберігається у захищеному iOS Keychain.";

  const initialUrl =
    currentConfig.baseUrl && currentConfig.baseUrl !== DEFAULT_BACKEND_URL
      ? currentConfig.baseUrl
      : cleanUrl(getKeychainValue(KEYCHAIN_URL_KEY) || DEFAULT_BACKEND_URL);

  alert.addTextField("https://smartess-xxxx.onrender.com", initialUrl);
  alert.addTextField("Логін SmartESS (DESS_USERNAME)", currentConfig.username || "");
  alert.addSecureTextField("Пароль SmartESS (DESS_PASSWORD)", currentConfig.password || "");

  alert.addAction("Зберегти та перевірити");
  alert.addCancelAction("Скасувати");

  const choice = await alert.presentAlert();
  if (choice === -1) {
    return currentConfig;
  }

  const newUrl = cleanUrl(alert.textFieldValue(0)) || DEFAULT_BACKEND_URL;
  const newUser = (alert.textFieldValue(1) || "").trim();
  const newPass = alert.textFieldValue(2) || "";

  setKeychainValue(KEYCHAIN_URL_KEY, newUrl);
  setKeychainValue(KEYCHAIN_USER_KEY, newUser);
  setKeychainValue(KEYCHAIN_PASS_KEY, newPass);

  return { baseUrl: newUrl, username: newUser, password: newPass };
}

async function runInteractiveMenuIfNeeded(configObj) {
  const isUnconfigured =
    !configObj.baseUrl ||
    configObj.baseUrl === DEFAULT_BACKEND_URL ||
    (!configObj.username && !configObj.password);

  if (isUnconfigured) {
    return await promptCredentialsSetup(configObj);
  }

  const menu = new Alert();
  menu.title = "SmartESS Віджет";
  menu.message = `Сервер: ${configObj.baseUrl}\nАкаунт: ${configObj.username || "(налаштовано на сервері)"}`;
  menu.addAction("Показати прев’ю віджета");
  menu.addAction("Змінити логін / сервер");
  menu.addCancelAction("Закрити");

  const action = await menu.presentSheet();
  if (action === 1) {
    return await promptCredentialsSetup(configObj);
  }
  if (action === -1) {
    return null;
  }
  return configObj;
}

function getCacheFilePath(username) {
  const fm = FileManager.local();
  const safeTag = (username || "default").replace(/[^a-zA-Z0-9_-]/g, "_");
  return fm.joinPath(fm.cacheDirectory(), `smartess_cache_${safeTag}.json`);
}

function saveLocalCache(username, payload) {
  try {
    const fm = FileManager.local();
    fm.writeString(getCacheFilePath(username), JSON.stringify(payload));
  } catch (_) {}
}

function readLocalCache(username) {
  try {
    const fm = FileManager.local();
    const path = getCacheFilePath(username);
    if (fm.fileExists(path)) {
      const parsed = JSON.parse(fm.readString(path));
      parsed.is_stale = true;
      return parsed;
    }
  } catch (_) {}
  return null;
}

async function fetchStatus(conn, forceRefresh = false) {
  const endpoint = `${conn.baseUrl}/api/status${forceRefresh ? "?refresh=true" : ""}`;
  const req = new Request(endpoint);
  req.method = "GET";
  req.timeoutInterval = REQUEST_TIMEOUT_SECONDS;

  const headers = { Accept: "application/json" };
  if (conn.username && conn.password) {
    headers["X-Dess-Username"] = conn.username;
    headers["X-Dess-Password"] = conn.password;
  }
  req.headers = headers;

  try {
    const data = await req.loadJSON();
    if (data && typeof data.status === "string") {
      saveLocalCache(conn.username, data);
      return data;
    }
    throw new Error("Некоректний формат JSON від бекенду");
  } catch (err) {
    const cached = readLocalCache(conn.username);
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
  let conn = resolveConnectionConfig();
  const forceRefresh =
    args.queryParameters && args.queryParameters.refresh === "1";

  if (!config.runsInWidget && !forceRefresh) {
    const updated = await runInteractiveMenuIfNeeded(conn);
    if (!updated) {
      Script.complete();
      return;
    }
    conn = updated;
  }

  const statusData = await fetchStatus(conn, forceRefresh);
  const widget = buildWidget(statusData, conn.baseUrl);

  if (config.runsInWidget) {
    Script.setWidget(widget);
  } else {
    await widget.presentSmall();
  }
  Script.complete();
}

await main();
