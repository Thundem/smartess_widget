// Variables used by Scriptable.
// These must be at the very top of the file. Do not edit.
// icon-color: deep-gray; icon-glyph: bolt;

/**
 * SmartESS / Dessmonitor Inverter Status Widget (iOS Scriptable)
 * Версія: 1.6.0
 * Рекомендована назва скрипта в додатку Scriptable: smartess_widget
 *
 * Повна синхронізація можливостей з Android-віджетом:
 * - Вікно входу (URL сервера Render, логін та пароль SmartESS у захищеному iOS Keychain)
 * - Вбудоване оновлення скрипта в 1 клік («Оновити віджет з GitHub») зі 100% збереженням даних входу
 * - Єдиний картковий дизайн: зверху статус наявності світла, знизу 4 плитки:
 *   1) Споживання (⚡ Вт)  2) Акумулятор (🔋 % або В)
 *   3) Мережа (🔌 В)       4) Панелі (☀️ Вт)
 * - Повноекранний матово-розмитий стан «Немає з'єднання» із суцільними дугами іконки Wi-Fi
 */

// ===================== НАЛАШТУВАННЯ ЗА ЗАМОВЧУВАННЯМ =====================
const DEFAULT_BACKEND_URL = "https://your-backend.onrender.com";
const GITHUB_RAW_SCRIPT_URL =
  "https://raw.githubusercontent.com/Thundem/smartess_widget/main/clients/ios_scriptable.js";
const SCRIPT_VERSION = "1.6.0";

const REQUEST_TIMEOUT_SECONDS = 12;
const REFRESH_ONLINE_MINUTES = 5;
const REFRESH_OFFLINE_MINUTES = 1;

// Режим кліку на віджет: "web" (відкрити веб-панель) або "reload" (примусово оновити віджет)
const TAP_ACTION_MODE = "web";
const WEB_PANEL_CUSTOM_URL = "";
// =========================================================================

const KEYCHAIN_URL_KEY = "smartess_widget_backend_url";
const KEYCHAIN_USER_KEY = "smartess_widget_username";
const KEYCHAIN_PASS_KEY = "smartess_widget_password";

const BG_COLOR_PRIMARY = "#111827";
const TILE_BG_COLOR = "#1F2937";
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
  let cleaned = (rawUrl || "").trim();
  if (!cleaned) return "";
  if (!/^https?:\/\//i.test(cleaned)) {
    cleaned = `https://${cleaned}`;
  }
  cleaned = cleaned.replace(/\/+$/, "");
  if (cleaned.toLowerCase().endsWith("/api/status")) {
    cleaned = cleaned.slice(0, -"/api/status".length).replace(/\/+$/, "");
  }
  return cleaned;
}

function resolveConnectionConfig() {
  let baseUrl = cleanUrl(getKeychainValue(KEYCHAIN_URL_KEY) || DEFAULT_BACKEND_URL);
  let username = getKeychainValue(KEYCHAIN_USER_KEY).trim();
  let password = getKeychainValue(KEYCHAIN_PASS_KEY);

  const param = (args.widgetParameter || "").trim();
  if (param.length > 0) {
    if (param.includes("|")) {
      const parts = param.split("|");
      if (parts[0].trim()) baseUrl = cleanUrl(parts[0]);
      if (parts[1] !== undefined) username = parts[1].trim();
      if (parts[2] !== undefined) password = parts.slice(2).join("|");
    } else if (/^https?:\/\//i.test(param)) {
      baseUrl = cleanUrl(param);
    } else if (param.includes(":")) {
      const idx = param.indexOf(":");
      username = param.slice(0, idx).trim();
      password = param.slice(idx + 1);
    }
  }

  return { baseUrl, username, password };
}

/**
 * Оновлює код скрипта в додатку Scriptable напряму з GitHub без видалення віджета.
 * Усі збережені дані (URL, логін, пароль) залишаються недоторканими в iOS Keychain.
 */
async function updateScriptFromGitHub() {
  const info = new Alert();
  try {
    const req = new Request(`${GITHUB_RAW_SCRIPT_URL}?t=${Date.now()}`);
    req.timeoutInterval = 12;
    const latestCode = await req.loadString();

    if (
      !latestCode ||
      !latestCode.includes("SmartESS / Dessmonitor Inverter Status Widget")
    ) {
      throw new Error("Отримано некоректний вміст файлу");
    }

    const scriptPath = module.filename;
    const fm = scriptPath.includes("iCloud")
      ? FileManager.iCloud()
      : FileManager.local();
    fm.writeString(scriptPath, latestCode);

    info.title = "✅ Віджет оновлено";
    info.message =
      "Нову версію скрипта завантажено та встановлено. Ваш URL, логін і пароль збережено автоматично.";
    info.addAction("Чудово");
    await info.presentAlert();
  } catch (err) {
    info.title = "Помилка оновлення";
    info.message = `Не вдалося завантажити оновлення з GitHub: ${err.message || err}`;
    info.addAction("OK");
    await info.presentAlert();
  }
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
  menu.title = `SmartESS Віджет (v${SCRIPT_VERSION})`;
  menu.message = `Сервер: ${configObj.baseUrl}\nАкаунт: ${configObj.username || "(налаштовано на сервері)"}`;
  menu.addAction("Показати прев’ю віджета");
  menu.addAction("Змінити логін / сервер");
  menu.addAction("Оновити віджет з GitHub");
  menu.addCancelAction("Закрити");

  const action = await menu.presentSheet();
  if (action === 1) {
    return await promptCredentialsSetup(configObj);
  }
  if (action === 2) {
    await updateScriptFromGitHub();
    return configObj;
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
      return JSON.parse(fm.readString(path));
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
      data.network_disconnected = false;
      saveLocalCache(conn.username, data);
      return data;
    }
    throw new Error("Некоректний формат JSON");
  } catch (_) {
    const cached = readLocalCache(conn.username) || {};
    return {
      ...cached,
      network_disconnected: true,
      is_stale: true,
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

function configureTapAction(widget, baseUrl, isOffline) {
  if (isOffline || TAP_ACTION_MODE === "reload") {
    const scriptName = encodeURIComponent(Script.name());
    widget.url = `scriptable:///run/${scriptName}?refresh=1`;
  } else {
    widget.url = WEB_PANEL_CUSTOM_URL.trim() || baseUrl;
  }
}

/**
 * Малює іконку «Немає інтернету» з трьома повністю суцільними білими дугами Wi-Fi
 * та червоною діагональною лінією (ідентично до Android та веб-панелі, без розривів у дугах).
 */
function renderContinuousWifiOffIcon() {
  const size = 120; // Retina 3x для 40pt
  const scale = size / 24;
  const ctx = new DrawContext();
  ctx.size = new Size(size, size);
  ctx.opaque = false;

  const cx = 12 * scale;
  const cy = 19 * scale;
  const radii = [13.6 * scale, 9.5 * scale, 5.4 * scale];
  const startRad = (-133 * Math.PI) / 180;
  const endRad = (-47 * Math.PI) / 180;
  const steps = 36;

  ctx.setStrokeColor(new Color("#F9FAFB", 0.95));
  ctx.setLineWidth(2.15 * scale);

  for (const r of radii) {
    const arcPath = new Path();
    for (let i = 0; i <= steps; i++) {
      const theta = startRad + ((endRad - startRad) * i) / steps;
      const px = cx + r * Math.cos(theta);
      const py = cy + r * Math.sin(theta);
      if (i === 0) {
        arcPath.move(new Point(px, py));
      } else {
        arcPath.addLine(new Point(px, py));
      }
    }
    ctx.addPath(arcPath);
    ctx.strokePath();

    // Округлені кінці суцільної дуги
    const capR = (2.15 * scale) / 2;
    ctx.setFillColor(new Color("#F9FAFB", 0.95));
    for (const angle of [startRad, endRad]) {
      const capX = cx + r * Math.cos(angle);
      const capY = cy + r * Math.sin(angle);
      ctx.fillEllipse(new Rect(capX - capR, capY - capR, capR * 2, capR * 2));
    }
  }

  // Центральна нижня крапка Wi-Fi
  const dotR = 1.55 * scale;
  ctx.setFillColor(new Color("#F9FAFB", 0.95));
  ctx.fillEllipse(new Rect(cx - dotR, cy - dotR, dotR * 2, dotR * 2));

  // Червона діагональна лінія перекреслення зі скругленими кінцями
  const x1 = 4.2 * scale;
  const y1 = 3.6 * scale;
  const x2 = 19.8 * scale;
  const y2 = 20.4 * scale;
  const slashWidth = 2.25 * scale;

  const slashPath = new Path();
  slashPath.move(new Point(x1, y1));
  slashPath.addLine(new Point(x2, y2));
  ctx.setStrokeColor(new Color("#F87171"));
  ctx.setLineWidth(slashWidth);
  ctx.addPath(slashPath);
  ctx.strokePath();

  const sCap = slashWidth / 2;
  ctx.setFillColor(new Color("#F87171"));
  ctx.fillEllipse(new Rect(x1 - sCap, y1 - sCap, sCap * 2, sCap * 2));
  ctx.fillEllipse(new Rect(x2 - sCap, y2 - sCap, sCap * 2, sCap * 2));

  return ctx.getImage();
}

/**
 * Генерує м'яко-розмитий силует картки з 4 плитками для фону «Немає з'єднання»
 * (безпечно для ліміту пам'яті 30 МБ у iOS WidgetKit).
 */
function renderFrostedBackground(isMedium, cachedColorHex) {
  const w = isMedium ? 360 : 170;
  const h = 170;
  const ctx = new DrawContext();
  ctx.size = new Size(w, h);
  ctx.opaque = true;

  ctx.setFillColor(new Color(BG_COLOR_PRIMARY));
  ctx.fillRect(new Rect(0, 0, w, h));

  const dotHex = cachedColorHex || "#10B981";
  for (let r = 22; r >= 6; r -= 4) {
    ctx.setFillColor(new Color(dotHex, 0.06));
    ctx.fillEllipse(new Rect(22 - r, 24 - r, r * 2, r * 2));
  }

  for (let blur = 6; blur >= 0; blur -= 2) {
    ctx.setFillColor(new Color("#F9FAFB", 0.05));
    const p = new Path();
    p.addRoundedRect(new Rect(42 - blur / 2, 17 - blur / 2, 86 + blur, 13 + blur), 6, 6);
    ctx.addPath(p);
    ctx.fillPath();
  }

  const pad = 14;
  const gap = 8;
  const topY = 44;
  const tileW = (w - pad * 2 - gap) / 2;
  const tileH = (h - topY - pad - gap) / 2;

  const rects = [
    new Rect(pad, topY, tileW, tileH),
    new Rect(pad + tileW + gap, topY, tileW, tileH),
    new Rect(pad, topY + tileH + gap, tileW, tileH),
    new Rect(pad + tileW + gap, topY + tileH + gap, tileW, tileH),
  ];

  for (const rc of rects) {
    for (let spread = 6; spread >= 0; spread -= 3) {
      ctx.setFillColor(new Color("#263346", 0.22));
      const p = new Path();
      p.addRoundedRect(
        new Rect(rc.x - spread, rc.y - spread, rc.width + spread * 2, rc.height + spread * 2),
        12,
        12
      );
      ctx.addPath(p);
      ctx.fillPath();
    }
  }

  ctx.setFillColor(new Color("#0B0F19", 0.58));
  ctx.fillRect(new Rect(0, 0, w, h));

  return ctx.getImage();
}

function addMetricTile(parentStack, title, value, isMedium) {
  const tile = parentStack.addStack();
  tile.layoutVertically();
  tile.backgroundColor = new Color(TILE_BG_COLOR);
  tile.cornerRadius = 11;
  tile.setPadding(isMedium ? 7 : 5, isMedium ? 10 : 7, isMedium ? 7 : 5, isMedium ? 8 : 6);

  const lblRow = tile.addStack();
  lblRow.layoutHorizontally();
  const lbl = lblRow.addText(title);
  lbl.font = Font.mediumSystemFont(isMedium ? 10.5 : 8.5);
  lbl.textColor = new Color(TEXT_MUTED);
  lbl.lineLimit = 1;
  lbl.minimumScaleFactor = 0.7;
  lblRow.addSpacer();

  tile.addSpacer(2);

  const valRow = tile.addStack();
  valRow.layoutHorizontally();
  const val = valRow.addText(value);
  val.font = Font.boldRoundedSystemFont(isMedium ? 13.5 : 10.5);
  val.textColor = new Color(TEXT_PRIMARY);
  val.lineLimit = 1;
  val.minimumScaleFactor = 0.65;
  valRow.addSpacer();
}

function buildOfflineWidget(data, baseUrl) {
  const isMedium = config.widgetFamily === "medium";
  const widget = new ListWidget();
  widget.backgroundColor = new Color(BG_COLOR_PRIMARY);
  widget.backgroundImage = renderFrostedBackground(isMedium, data.color);
  widget.setPadding(14, 14, 14, 14);

  widget.refreshAfterDate = new Date(
    Date.now() + REFRESH_OFFLINE_MINUTES * 60 * 1000
  );
  configureTapAction(widget, baseUrl, true);

  widget.addSpacer();

  const iconRow = widget.addStack();
  iconRow.layoutHorizontally();
  iconRow.addSpacer();
  const iconImg = iconRow.addImage(renderContinuousWifiOffIcon());
  const iconDim = isMedium ? 36 : 30;
  iconImg.imageSize = new Size(iconDim, iconDim);
  iconRow.addSpacer();

  widget.addSpacer(6);

  const titleRow = widget.addStack();
  titleRow.addSpacer();
  const title = titleRow.addText("Немає з’єднання");
  title.font = Font.boldSystemFont(isMedium ? 15 : 12.5);
  title.textColor = new Color(TEXT_PRIMARY);
  title.lineLimit = 1;
  title.minimumScaleFactor = 0.75;
  titleRow.addSpacer();

  widget.addSpacer(3);

  const subRow = widget.addStack();
  subRow.addSpacer();
  const sub = subRow.addText("Немає підключення до інтернету");
  sub.font = Font.regularSystemFont(isMedium ? 11.5 : 9.5);
  sub.textColor = new Color("#CBD5E1");
  sub.centerAlignText();
  sub.lineLimit = 2;
  sub.minimumScaleFactor = 0.75;
  subRow.addSpacer();

  widget.addSpacer();
  return widget;
}

function buildOnlineWidget(data, baseUrl) {
  const isMedium = config.widgetFamily === "medium";
  const widget = new ListWidget();
  widget.backgroundColor = new Color(BG_COLOR_PRIMARY);
  widget.setPadding(12, 12, 12, 12);

  widget.refreshAfterDate = new Date(
    Date.now() + REFRESH_ONLINE_MINUTES * 60 * 1000
  );
  configureTapAction(widget, baseUrl, false);

  const statusColorHex = data.color || FALLBACK_OFFLINE_COLOR;
  const statusColor = new Color(statusColorHex);

  const topRow = widget.addStack();
  topRow.layoutHorizontally();
  topRow.centerAlignContent();

  const dot = topRow.addText("●");
  dot.font = Font.systemFont(isMedium ? 13 : 11);
  dot.textColor = statusColor;

  topRow.addSpacer(6);

  const statusText = topRow.addText(data.label || "Невідомо");
  statusText.font = Font.boldSystemFont(isMedium ? 15.5 : 13);
  statusText.textColor = new Color(TEXT_PRIMARY);
  statusText.lineLimit = 1;
  statusText.minimumScaleFactor = 0.75;

  topRow.addSpacer();

  if (data.is_stale) {
    const staleTag = topRow.addText("⟳ ");
    staleTag.font = Font.mediumSystemFont(10);
    staleTag.textColor = new Color("#FBBF24");
  }

  if (data.updated_time_short) {
    const timeTxt = topRow.addText(data.updated_time_short);
    timeTxt.font = Font.mediumSystemFont(isMedium ? 10.5 : 9);
    timeTxt.textColor = new Color("#6B7280");
  }

  widget.addSpacer(8);

  const loadVal = `⚡ ${Math.round(Number(data.load_w || 0))} Вт`;
  const batVal = formatBatteryMetric(data);
  const gridVal = `🔌 ${Number(data.grid_v || 0).toFixed(1)} В`;
  const pvVal = `☀️ ${Math.round(Number(data.pv_w || 0))} Вт`;

  const row1 = widget.addStack();
  row1.layoutHorizontally();
  addMetricTile(row1, "Споживання", loadVal, isMedium);
  row1.addSpacer(isMedium ? 8 : 6);
  addMetricTile(row1, "Акумулятор", batVal, isMedium);

  widget.addSpacer(isMedium ? 8 : 6);

  const row2 = widget.addStack();
  row2.layoutHorizontally();
  addMetricTile(row2, "Мережа", gridVal, isMedium);
  row2.addSpacer(isMedium ? 8 : 6);
  addMetricTile(row2, "Панелі", pvVal, isMedium);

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
  const widget = statusData.network_disconnected
    ? buildOfflineWidget(statusData, conn.baseUrl)
    : buildOnlineWidget(statusData, conn.baseUrl);

  if (config.runsInWidget) {
    Script.setWidget(widget);
  } else {
    await widget.presentMedium();
  }
  Script.complete();
}

await main();
