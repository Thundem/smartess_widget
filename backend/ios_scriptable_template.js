// Variables used by Scriptable.
// These must be at the very top of the file. Do not edit.
// icon-color: deep-gray; icon-glyph: bolt;

/**
 * SmartESS / Dessmonitor + Львівобленерго Widget (iOS Scriptable)
 * Версія: 1.7.0
 * Рекомендована назва скрипта в додатку Scriptable: smartess_widget
 *
 * Можливості:
 * - Можна згенерувати вже заповнений файл smartess_widget.js прямо на веб-панелі вашого сервера!
 * - Картковий дизайн Сторінки 1 (Інвертор): Споживання ⚡, Акумулятор 🔋, Мережа 🔌, Панелі ☀️
 * - Опціональна Сторінка 2 (Графік відключень Львівобленерго poweron.loe.lviv.ua):
 *   якщо групу не вказано — точки сховані і показується лише інвертор;
 *   якщо групу вказано — з'являються 2 точки навігації справа та шкала доби 00..00
 * - Повноекранний матово-розмитий стан «Немає з'єднання» із суцільними дугами Wi-Fi
 * - Вбудоване оновлення скрипта в 1 клік («Оновити віджет з GitHub») зі збереженням даних входу
 */

// ====== АВТОМАТИЧНО ЗАПОВНЮЄТЬСЯ ПРИ ГЕНЕРАЦІЇ ФАЙЛУ НА САЙТІ ======
const DEFAULT_BACKEND_URL = "https://your-backend.onrender.com";
const PREFILLED_USERNAME = "";
const PREFILLED_PASSWORD = "";
const PREFILLED_LOE_GROUP = ""; // Напр. "2.1" або "" (якщо графік відключень не потрібен)
const PREFILLED_LAYOUT_MODE = "combined"; // "combined" (2 сторінки разом) або "swipe" (по 1 сторінці)
// ===================================================================

const GITHUB_RAW_SCRIPT_URL =
  "https://raw.githubusercontent.com/Thundem/smartess_widget/main/clients/ios_scriptable.js";
const SCRIPT_VERSION = "2.0.0";

const REQUEST_TIMEOUT_SECONDS = 12;
const REFRESH_ONLINE_MINUTES = 5;
const REFRESH_OFFLINE_MINUTES = 1;

const KEYCHAIN_URL_KEY = "smartess_widget_backend_url";
const KEYCHAIN_USER_KEY = "smartess_widget_username";
const KEYCHAIN_PASS_KEY = "smartess_widget_password";
const KEYCHAIN_GROUP_KEY = "smartess_widget_loe_group";
const KEYCHAIN_LAYOUT_MODE_KEY = "smartess_widget_layout_mode";
const KEYCHAIN_PAGE_KEY = "smartess_widget_active_page";

const VALID_GROUPS = [
  "1.1", "1.2", "2.1", "2.2", "3.1", "3.2",
  "4.1", "4.2", "5.1", "5.2", "6.1", "6.2",
];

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
  try {
    if (val !== undefined && val !== null && String(val).length > 0) {
      Keychain.set(key, String(val));
    } else if (Keychain.contains(key)) {
      Keychain.remove(key);
    }
  } catch (_) {}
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

function normalizeGroup(raw) {
  const g = (raw || "").trim().toLowerCase().replace("група", "").replace(",", ".").trim();
  return VALID_GROUPS.includes(g) ? g : "";
}

/**
 * Якщо файл згенеровано на сайті з уже вшитими даними, а Keychain ще порожній —
 * автоматично переносимо їх у захищений iOS Keychain при першому ж запуску.
 */
function bootstrapPrefilledCredentialsIfNeeded() {
  if (
    DEFAULT_BACKEND_URL &&
    DEFAULT_BACKEND_URL !== "https://your-backend.onrender.com" &&
    !getKeychainValue(KEYCHAIN_URL_KEY)
  ) {
    setKeychainValue(KEYCHAIN_URL_KEY, cleanUrl(DEFAULT_BACKEND_URL));
  }
  if (PREFILLED_USERNAME && !getKeychainValue(KEYCHAIN_USER_KEY)) {
    setKeychainValue(KEYCHAIN_USER_KEY, PREFILLED_USERNAME.trim());
  }
  if (PREFILLED_PASSWORD && !getKeychainValue(KEYCHAIN_PASS_KEY)) {
    setKeychainValue(KEYCHAIN_PASS_KEY, PREFILLED_PASSWORD);
  }
  const normPrefilledGroup = normalizeGroup(PREFILLED_LOE_GROUP);
  if (normPrefilledGroup && !Keychain.contains(KEYCHAIN_GROUP_KEY)) {
    setKeychainValue(KEYCHAIN_GROUP_KEY, normPrefilledGroup);
  }
  if (PREFILLED_LAYOUT_MODE && !Keychain.contains(KEYCHAIN_LAYOUT_MODE_KEY)) {
    setKeychainValue(
      KEYCHAIN_LAYOUT_MODE_KEY,
      PREFILLED_LAYOUT_MODE === "swipe" ? "swipe" : "combined"
    );
  }
}

function resolveConnectionConfig() {
  bootstrapPrefilledCredentialsIfNeeded();

  let baseUrl = cleanUrl(getKeychainValue(KEYCHAIN_URL_KEY) || DEFAULT_BACKEND_URL);
  let username = (getKeychainValue(KEYCHAIN_USER_KEY) || PREFILLED_USERNAME).trim();
  let password = getKeychainValue(KEYCHAIN_PASS_KEY) || PREFILLED_PASSWORD;
  let loeGroup = normalizeGroup(
    Keychain.contains(KEYCHAIN_GROUP_KEY)
      ? getKeychainValue(KEYCHAIN_GROUP_KEY)
      : PREFILLED_LOE_GROUP
  );
  const rawMode = Keychain.contains(KEYCHAIN_LAYOUT_MODE_KEY)
    ? getKeychainValue(KEYCHAIN_LAYOUT_MODE_KEY)
    : PREFILLED_LAYOUT_MODE;
  let layoutMode = rawMode === "swipe" ? "swipe" : "combined";
  let forcedPage = null; // 0 = Інвертор, 1 = Відключення (для iOS Smart Stack зі свайпом!)

  const param = (args.widgetParameter || "").trim();
  if (param.length > 0) {
    const lower = param.toLowerCase();
    if (lower === "page=1" || lower === "inverter") {
      forcedPage = 0;
    } else if (lower === "page=2" || lower === "outages" || lower === "loe") {
      forcedPage = 1;
    } else if (lower === "swipe" || lower === "single") {
      layoutMode = "swipe";
    } else if (lower === "combined" || lower === "2in1") {
      layoutMode = "combined";
    } else if (param.includes("|")) {
      // Формат: https://server.onrender.com|login|password|2.1
      const parts = param.split("|");
      if (parts[0].trim()) baseUrl = cleanUrl(parts[0]);
      if (parts[1] !== undefined) username = parts[1].trim();
      if (parts[2] !== undefined) password = parts[2];
      if (parts[3] !== undefined) loeGroup = normalizeGroup(parts[3]);
    } else if (/^https?:\/\//i.test(param)) {
      baseUrl = cleanUrl(param);
    } else if (param.includes(":")) {
      const idx = param.indexOf(":");
      username = param.slice(0, idx).trim();
      password = param.slice(idx + 1);
    }
  }

  return { baseUrl, username, password, loeGroup, layoutMode, forcedPage };
}

async function updateScriptFromGitHub() {
  const info = new Alert();
  try {
    const req = new Request(`${GITHUB_RAW_SCRIPT_URL}?t=${Date.now()}`);
    req.timeoutInterval = 12;
    const latestCode = await req.loadString();

    if (!latestCode || !latestCode.includes("SmartESS / Dessmonitor")) {
      throw new Error("Отримано некоректний вміст файлу");
    }

    const scriptPath = module.filename;
    const fm = scriptPath.includes("iCloud")
      ? FileManager.iCloud()
      : FileManager.local();
    fm.writeString(scriptPath, latestCode);

    info.title = "✅ Віджет оновлено";
    info.message =
      "Нову версію скрипта встановлено. Ваш URL, логін, пароль і групу збережено автоматично.";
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
    "Вкажіть URL сервера Render, логін/пароль SmartESS та (опціонально) групу відключень Львівобленерго (1.1–6.2).";

  const initialUrl =
    currentConfig.baseUrl && currentConfig.baseUrl !== "https://your-backend.onrender.com"
      ? currentConfig.baseUrl
      : cleanUrl(getKeychainValue(KEYCHAIN_URL_KEY) || DEFAULT_BACKEND_URL);

  alert.addTextField("https://smartess-xxxx.onrender.com", initialUrl);
  alert.addTextField("Логін SmartESS (DESS_USERNAME)", currentConfig.username || "");
  alert.addSecureTextField("Пароль SmartESS (DESS_PASSWORD)", currentConfig.password || "");
  alert.addTextField(
    "Група ЛОЕ, напр. 2.1 (опціонально — або порожньо)",
    currentConfig.loeGroup || ""
  );

  alert.addAction("Зберегти та перевірити");
  alert.addCancelAction("Скасувати");

  const choice = await alert.presentAlert();
  if (choice === -1) {
    return currentConfig;
  }

  const newUrl = cleanUrl(alert.textFieldValue(0)) || DEFAULT_BACKEND_URL;
  const newUser = (alert.textFieldValue(1) || "").trim();
  const newPass = alert.textFieldValue(2) || "";
  const newGroup = normalizeGroup(alert.textFieldValue(3));

  setKeychainValue(KEYCHAIN_URL_KEY, newUrl);
  setKeychainValue(KEYCHAIN_USER_KEY, newUser);
  setKeychainValue(KEYCHAIN_PASS_KEY, newPass);
  if (newGroup) {
    setKeychainValue(KEYCHAIN_GROUP_KEY, newGroup);
  } else {
    Keychain.set(KEYCHAIN_GROUP_KEY, "");
  }

  return {
    ...currentConfig,
    baseUrl: newUrl,
    username: newUser,
    password: newPass,
    loeGroup: newGroup,
  };
}

async function showSmartStackGuide() {
  const guide = new Alert();
  guide.title = "Свайп сторінок на iOS (Smart Stack)";
  guide.message =
    "Щоб гортати сторінки вгору/вниз із системною анімацією перегортання та нерухомими точками справа:\n\n" +
    "1. Додайте на екран 1-й віджет Scriptable → виберіть smartess_widget → у полі Parameter напишіть: page=1\n" +
    "2. Додайте 2-й такий самий віджет → у полі Parameter напишіть: page=2\n" +
    "3. Перетягніть другий віджет поверх першого (утвориться Стопка) і вимкніть «Смарт-ротацію».\n\n" +
    "Або просто додайте один віджет Medium (4×2) чи Large (4×4) без параметра — тоді обидві сторінки відображаються одночасно поруч або одна під одною!";
  guide.addAction("Зрозуміло");
  await guide.presentAlert();
}

async function runInteractiveMenuIfNeeded(configObj) {
  const isUnconfigured =
    !configObj.baseUrl ||
    configObj.baseUrl === "https://your-backend.onrender.com" ||
    (!configObj.username && !configObj.password);

  if (isUnconfigured) {
    return await promptCredentialsSetup(configObj);
  }

  const grpLabel = configObj.loeGroup ? `Група ${configObj.loeGroup}` : "Не вказано (лише інвертор)";
  const modeLabel =
    configObj.layoutMode === "swipe"
      ? "По 1 сторінці (перемикання / Smart Stack)"
      : "2 сторінки разом (коли дозволяє розмір)";
  const menu = new Alert();
  menu.title = `SmartESS Віджет (v${SCRIPT_VERSION})`;
  menu.message =
    `Сервер: ${configObj.baseUrl}\n` +
    `Акаунт: ${configObj.username || "(на сервері)"}\n` +
    `Відключення ЛОЕ: ${grpLabel}` +
    (configObj.loeGroup ? `\nВигляд: ${modeLabel}` : "");
  menu.addAction("Прев’ю: Сторінка 1 (Інвертор)");
  if (configObj.loeGroup) {
    menu.addAction("Прев’ю: Сторінка 2 (Відключення ЛОЕ)");
    menu.addAction(
      configObj.layoutMode === "swipe"
        ? "Вигляд: перемкнути на «2 сторінки разом»"
        : "Вигляд: перемкнути на «По 1 сторінці»"
    );
    menu.addAction("Як увімкнути свайп на iOS (Smart Stack)");
  }
  menu.addAction("Змінити налаштування / групу");
  menu.addAction("Оновити віджет з GitHub");
  menu.addCancelAction("Закрити");

  const action = await menu.presentSheet();
  if (action === -1) return null;

  if (configObj.loeGroup) {
    if (action === 0) return { ...configObj, previewPage: 0 };
    if (action === 1) return { ...configObj, previewPage: 1 };
    if (action === 2) {
      const nextMode = configObj.layoutMode === "swipe" ? "combined" : "swipe";
      setKeychainValue(KEYCHAIN_LAYOUT_MODE_KEY, nextMode);
      return { ...configObj, layoutMode: nextMode };
    }
    if (action === 3) {
      await showSmartStackGuide();
      return null;
    }
    if (action === 4) return await promptCredentialsSetup(configObj);
    if (action === 5) {
      await updateScriptFromGitHub();
      return configObj;
    }
  } else {
    if (action === 0) return { ...configObj, previewPage: 0 };
    if (action === 1) return await promptCredentialsSetup(configObj);
    if (action === 2) {
      await updateScriptFromGitHub();
      return configObj;
    }
  }
  return configObj;
}

function getCacheFilePath(username, loeGroup) {
  const fm = FileManager.local();
  const safeTag = `${username || "default"}_${loeGroup || "nogrp"}`.replace(
    /[^a-zA-Z0-9_.-]/g,
    "_"
  );
  return fm.joinPath(fm.cacheDirectory(), `smartess_cache_${safeTag}.json`);
}

function saveLocalCache(conn, payload) {
  try {
    const fm = FileManager.local();
    fm.writeString(getCacheFilePath(conn.username, conn.loeGroup), JSON.stringify(payload));
  } catch (_) {}
}

function readLocalCache(conn) {
  try {
    const fm = FileManager.local();
    const path = getCacheFilePath(conn.username, conn.loeGroup);
    if (fm.fileExists(path)) {
      return JSON.parse(fm.readString(path));
    }
  } catch (_) {}
  return null;
}

async function checkAppleInternetConnectivity() {
  try {
    const probe = new Request("https://captive.apple.com/hotspot-detect.html");
    probe.timeoutInterval = 2.5;
    await probe.loadString();
    return true;
  } catch (_) {
    return false;
  }
}

async function fetchStatus(conn, forceRefresh = false) {
  const qs = [];
  if (forceRefresh) qs.push("refresh=true");
  if (conn.loeGroup) qs.push(`group=${encodeURIComponent(conn.loeGroup)}`);
  const queryTail = qs.length > 0 ? `?${qs.join("&")}` : "";

  const req = new Request(`${conn.baseUrl}/api/status${queryTail}`);
  req.method = "GET";
  req.timeoutInterval = REQUEST_TIMEOUT_SECONDS;

  const headers = { Accept: "application/json" };
  if (conn.username && conn.password) {
    headers["X-Dess-Username"] = conn.username;
    headers["X-Dess-Password"] = conn.password;
  }
  if (conn.loeGroup) {
    headers["X-Loe-Group"] = conn.loeGroup;
  }
  req.headers = headers;

  try {
    const data = await req.loadJSON();
    if (data && typeof data.status === "string") {
      const now = new Date();
      const hh = String(now.getHours()).padStart(2, "0");
      const mm = String(now.getMinutes()).padStart(2, "0");
      data.network_disconnected = false;
      data.server_unreachable = false;
      data._client_sync_hhmm = `${hh}:${mm}`;
      saveLocalCache(conn, data);
      return data;
    }
    throw new Error("Некоректний формат JSON");
  } catch (_) {
    const cached = readLocalCache(conn) || {};
    const statusCode = req.response ? Number(req.response.statusCode || 0) : 0;
    if (statusCode >= 400) {
      return {
        ...cached,
        network_disconnected: false,
        server_unreachable: true,
        server_error_detail:
          statusCode === 404
            ? "Перевірте адресу сервера (помилка 404)"
            : `Сервер тимчасово недоступний (HTTP ${statusCode})`,
        is_stale: true,
      };
    }
    const hasInternet = await checkAppleInternetConnectivity();
    if (hasInternet) {
      return {
        ...cached,
        network_disconnected: false,
        server_unreachable: true,
        server_error_detail: "Сервер тимчасово недоступний або прокидається",
        is_stale: true,
      };
    }
    return {
      ...cached,
      network_disconnected: true,
      server_unreachable: false,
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
  return `🔋 ${Number(data.bat_v || 0).toFixed(1)} В`;
}

/**
 * На iOS для свайпу вгору/вниз між сторінками з точками справа підтримується:
 * 1) Рідна Смарт-стопка iOS (Smart Stack): додайте 2 віджети один на одного (у другого Parameter: page=2) —
 *    тоді сам iPhone дає плавний свайп вгору/вниз із системними точками справа!
 * 2) Або перемикання сторінок тапом по одному віджету (через URL-схему flip=1).
 */
function configureTapAction(widget) {
  // Тап по основній області віджета оновлює дані і ЗАЛИШАЄТЬСЯ на поточній сторінці (не перекидає на 1-шу)
  const scriptName = encodeURIComponent(Script.name());
  widget.url = `scriptable:///run/${scriptName}?refresh=1`;
}

function renderServerOffIcon() {
  const size = 48;
  const scale = size / 24;
  const ctx = new DrawContext();
  ctx.respectScreenScale = true;
  ctx.size = new Size(size, size);
  ctx.opaque = false;

  ctx.setStrokeColor(new Color("#F9FAFB", 0.95));
  ctx.setLineWidth(1.9 * scale);

  const boxes = [
    new Rect(2.2 * scale, 4.5 * scale, 19.6 * scale, 6.5 * scale),
    new Rect(2.2 * scale, 13.5 * scale, 19.6 * scale, 6.5 * scale),
  ];
  for (const r of boxes) {
    const p = new Path();
    p.addRoundedRect(r, 1.8 * scale, 1.8 * scale);
    ctx.addPath(p);
    ctx.strokePath();
  }

  ctx.setFillColor(new Color("#F9FAFB", 0.95));
  const ledR = 1.15 * scale;
  ctx.fillEllipse(new Rect(6 * scale - ledR, 7.75 * scale - ledR, ledR * 2, ledR * 2));
  ctx.fillEllipse(new Rect(6 * scale - ledR, 16.75 * scale - ledR, ledR * 2, ledR * 2));

  const slash = new Path();
  slash.move(new Point(3.8 * scale, 3.2 * scale));
  slash.addLine(new Point(20.2 * scale, 21.2 * scale));
  ctx.setStrokeColor(new Color("#F59E0B", 1.0));
  ctx.setLineWidth(2.25 * scale);
  ctx.addPath(slash);
  ctx.strokePath();

  return ctx.getImage();
}

function renderContinuousWifiOffIcon() {
  const size = 48;
  const scale = size / 24;
  const ctx = new DrawContext();
  ctx.respectScreenScale = true;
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
      if (i === 0) arcPath.move(new Point(px, py));
      else arcPath.addLine(new Point(px, py));
    }
    ctx.addPath(arcPath);
    ctx.strokePath();

    const capR = (2.15 * scale) / 2;
    ctx.setFillColor(new Color("#F9FAFB", 0.95));
    for (const angle of [startRad, endRad]) {
      ctx.fillEllipse(
        new Rect(cx + r * Math.cos(angle) - capR, cy + r * Math.sin(angle) - capR, capR * 2, capR * 2)
      );
    }
  }

  const dotR = 1.55 * scale;
  ctx.setFillColor(new Color("#F9FAFB", 0.95));
  ctx.fillEllipse(new Rect(cx - dotR, cy - dotR, dotR * 2, dotR * 2));

  const x1 = 4.2 * scale, y1 = 3.6 * scale, x2 = 19.8 * scale, y2 = 20.4 * scale;
  const slashW = 2.25 * scale;
  const slashPath = new Path();
  slashPath.move(new Point(x1, y1));
  slashPath.addLine(new Point(x2, y2));
  ctx.setStrokeColor(new Color("#F87171"));
  ctx.setLineWidth(slashW);
  ctx.addPath(slashPath);
  ctx.strokePath();

  const sCap = slashW / 2;
  ctx.setFillColor(new Color("#F87171"));
  ctx.fillEllipse(new Rect(x1 - sCap, y1 - sCap, sCap * 2, sCap * 2));
  ctx.fillEllipse(new Rect(x2 - sCap, y2 - sCap, sCap * 2, sCap * 2));

  return ctx.getImage();
}

function renderOutageTimelineImage(intervals, isMedium, dense) {
  const w = isMedium ? 295 : 138;
  const h = dense ? 24 : 29;
  const barH = dense ? 8.5 : 10.5;
  const barY = 3;
  const padRight = 8;

  const ctx = new DrawContext();
  ctx.respectScreenScale = true;
  ctx.size = new Size(w, h);
  ctx.opaque = false;

  const trackW = w - padRight;
  const trackRect = new Rect(0, barY, trackW, barH);

  // Зелений базовий трек 00..00
  const trackPath = new Path();
  trackPath.addRoundedRect(trackRect, barH / 2, barH / 2);
  ctx.setFillColor(new Color("#10B981", 0.18));
  ctx.addPath(trackPath);
  ctx.fillPath();

  // Поділки 06, 12, 18
  ctx.setFillColor(new Color("#FFFFFF", 0.15));
  for (const frac of [0.25, 0.5, 0.75]) {
    ctx.fillRect(new Rect(trackW * frac, barY + 1.5, 1, barH - 3));
  }

  // Червоні відрізки відключень
  for (const it of intervals) {
    const startH = Math.max(0, Math.min(24, Number(it.start_h || 0)));
    const endH = Math.max(startH, Math.min(24, Number(it.today_end_h || 0)));
    const x = (startH / 24) * trackW;

    if (it.continues_tomorrow) {
      const segW = Math.max(5, w - x);
      const p = new Path();
      p.addRoundedRect(new Rect(x, barY, segW + barH, barH), barH / 2, barH / 2);
      ctx.setFillColor(new Color("#EF4444"));
      ctx.addPath(p);
      ctx.fillPath();
    } else {
      const segW = Math.max(barH * 0.75, ((endH - startH) / 24) * trackW);
      const p = new Path();
      p.addRoundedRect(new Rect(x, barY, segW, barH), barH / 2, barH / 2);
      ctx.setFillColor(new Color("#EF4444"));
      ctx.addPath(p);
      ctx.fillPath();
    }
  }

  // Маркер поточного часу
  const now = new Date();
  const nowFrac = (now.getHours() + now.getMinutes() / 60) / 24;
  const nowX = Math.max(1.5, Math.min(trackW - 2, nowFrac * trackW));
  ctx.setFillColor(new Color("#F9FAFB"));
  ctx.fillRect(new Rect(nowX - 1, barY - 2.5, 2, barH + 5));

  // Підписи 00  06  12  18  00
  ctx.setFont(Font.mediumSystemFont(dense ? 7.5 : 8.5));
  ctx.setTextColor(new Color("#6B7280"));
  const labels = ["00", "06", "12", "18", "00"];
  for (let i = 0; i < labels.length; i++) {
    const frac = i * 0.25;
    const lx = i === 0 ? 0 : i === 4 ? trackW - 12 : trackW * frac - 5.5;
    ctx.drawText(labels[i], new Point(lx, barY + barH + 2.5));
  }

  return ctx.getImage();
}

function renderFrostedBackground(isMedium, cachedColorHex) {
  const w = isMedium ? 360 : 170;
  const h = 170;
  const ctx = new DrawContext();
  ctx.respectScreenScale = true;
  ctx.size = new Size(w, h);
  ctx.opaque = true;

  ctx.setFillColor(new Color(BG_COLOR_PRIMARY));
  ctx.fillRect(new Rect(0, 0, w, h));

  const dotHex = cachedColorHex || "#10B981";
  for (let r = 22; r >= 6; r -= 4) {
    ctx.setFillColor(new Color(dotHex, 0.06));
    ctx.fillEllipse(new Rect(22 - r, 24 - r, r * 2, r * 2));
  }

  const pad = 14, gap = 8, topY = 44;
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

function addPageDotsColumn(outerRow, activePage) {
  // Однакова ширина та позиція колонки на обох сторінках; тап по точках перемикає сторінку
  const scriptName = encodeURIComponent(Script.name());
  outerRow.addSpacer(4);
  const dotsCol = outerRow.addStack();
  dotsCol.layoutVertically();
  dotsCol.centerAlignContent();
  dotsCol.size = new Size(14, 0);
  dotsCol.url = `scriptable:///run/${scriptName}?flip=1`;
  dotsCol.addSpacer();

  for (let i = 0; i < 2; i++) {
    const d = dotsCol.addText("●");
    d.font = Font.systemFont(7);
    d.textColor = activePage === i ? new Color("#F9FAFB") : new Color("#6B7280", 0.45);
    if (i === 0) dotsCol.addSpacer(4);
  }

  dotsCol.addSpacer();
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

function buildOfflineWidget(data, conn) {
  const isMedium = config.widgetFamily !== "small";
  const isServerDown = Boolean(data.server_unreachable) && !data.network_disconnected;
  const widget = new ListWidget();
  widget.backgroundColor = new Color(BG_COLOR_PRIMARY);
  widget.backgroundImage = renderFrostedBackground(isMedium, data.color);
  widget.setPadding(14, 14, 14, 14);

  widget.refreshAfterDate = new Date(Date.now() + REFRESH_OFFLINE_MINUTES * 60 * 1000);
  configureTapAction(widget);

  widget.addSpacer();

  const iconRow = widget.addStack();
  iconRow.layoutHorizontally();
  iconRow.addSpacer();
  const iconImg = iconRow.addImage(
    isServerDown ? renderServerOffIcon() : renderContinuousWifiOffIcon()
  );
  const iconDim = isMedium ? 36 : 30;
  iconImg.imageSize = new Size(iconDim, iconDim);
  iconRow.addSpacer();

  widget.addSpacer(6);

  const titleRow = widget.addStack();
  titleRow.addSpacer();
  const title = titleRow.addText(
    isServerDown ? "Немає зв’язку з сервером" : "Немає з’єднання"
  );
  title.font = Font.boldSystemFont(isMedium ? 15 : 12.5);
  title.textColor = new Color(TEXT_PRIMARY);
  title.lineLimit = 1;
  title.minimumScaleFactor = 0.75;
  titleRow.addSpacer();

  widget.addSpacer(3);

  const subRow = widget.addStack();
  subRow.addSpacer();
  const sub = subRow.addText(
    isServerDown
      ? data.server_error_detail || "Сервер тимчасово недоступний або прокидається"
      : "Немає підключення до інтернету"
  );
  sub.font = Font.regularSystemFont(isMedium ? 11.5 : 9.5);
  sub.textColor = new Color("#CBD5E1");
  sub.centerAlignText();
  sub.lineLimit = 2;
  sub.minimumScaleFactor = 0.75;
  subRow.addSpacer();

  widget.addSpacer();
  return widget;
}

function buildInverterPageWidget(data, conn, showDots, host, compact) {
  const isMedium = config.widgetFamily !== "small" && !compact;
  const widget = host || new ListWidget();
  if (!host) {
    widget.backgroundColor = new Color(BG_COLOR_PRIMARY);
    widget.setPadding(12, 13, 12, showDots ? 9 : 13);

    widget.refreshAfterDate = new Date(Date.now() + REFRESH_ONLINE_MINUTES * 60 * 1000);
    configureTapAction(widget, conn, false);
  }

  const outer = widget.addStack();
  outer.layoutHorizontally();

  const mainCol = outer.addStack();
  mainCol.layoutVertically();

  const statusColor = new Color(data.color || FALLBACK_OFFLINE_COLOR);

  const topRow = mainCol.addStack();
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

  // Гнучкий відступ (як на сторінці відключень), щоб обидві сторінки займали ВСЮ висоту віджета
  // і колонка точок стояла в одному й тому ж місці на обох сторінках.
  mainCol.addSpacer();

  const loadVal = `⚡ ${Math.round(Number(data.load_w || 0))} Вт`;
  const batVal = formatBatteryMetric(data);
  const gridVal = `🔌 ${Number(data.grid_v || 0).toFixed(1)} В`;
  const pvVal = `☀️ ${Math.round(Number(data.pv_w || 0))} Вт`;

  const row1 = mainCol.addStack();
  row1.layoutHorizontally();
  addMetricTile(row1, "Споживання", loadVal, isMedium);
  row1.addSpacer(isMedium ? 8 : 6);
  addMetricTile(row1, "Акумулятор", batVal, isMedium);

  mainCol.addSpacer(isMedium ? 8 : 6);

  const row2 = mainCol.addStack();
  row2.layoutHorizontally();
  addMetricTile(row2, "Мережа", gridVal, isMedium);
  row2.addSpacer(isMedium ? 8 : 6);
  addMetricTile(row2, "Панелі", pvVal, isMedium);

  if (showDots) {
    addPageDotsColumn(outer, 0);
  }

  return widget;
}

function buildOutagePageWidget(data, conn, showDots, host, compact) {
  const isMedium = config.widgetFamily !== "small" && !compact;
  const outages = data.outages || {};
  const intervals = Array.isArray(outages.intervals) ? outages.intervals : [];
  const dense = intervals.length > 2;

  const widget = host || new ListWidget();
  if (!host) {
    widget.backgroundColor = new Color(BG_COLOR_PRIMARY);
    // Симетричний вертикальний padding (12 зверху і 12 знизу, як на 1-й сторінці), щоб точки були строго по центру висоти
    widget.setPadding(12, 14, 12, showDots ? 9 : 14);

    widget.refreshAfterDate = new Date(Date.now() + REFRESH_ONLINE_MINUTES * 60 * 1000);
    configureTapAction(widget);
  }

  const outer = widget.addStack();
  outer.layoutHorizontally();

  const mainCol = outer.addStack();
  mainCol.layoutVertically();

  // 1. Заголовок Групи + Львівобленерго + час оновлення
  const hdr = mainCol.addStack();
  hdr.layoutHorizontally();
  hdr.centerAlignContent();

  const badge = hdr.addStack();
  badge.backgroundColor = new Color("#2563EB", 0.22);
  badge.borderColor = new Color("#3B82F6", 0.45);
  badge.borderWidth = 1;
  badge.cornerRadius = 9;
  badge.setPadding(2, 7, 2, 7);
  const badgeTxt = badge.addText(`Група ${outages.group || conn.loeGroup}`);
  badgeTxt.font = Font.boldSystemFont(isMedium ? 10.5 : 9.5);
  badgeTxt.textColor = new Color("#93C5FD");

  hdr.addSpacer(6);
  const brandTxt = hdr.addText("Львівобленерго");
  brandTxt.font = Font.semiboldSystemFont(isMedium ? 11.5 : 10);
  brandTxt.textColor = new Color("#D1D5DB");
  brandTxt.lineLimit = 1;
  brandTxt.minimumScaleFactor = 0.7;

  hdr.addSpacer();
  const syncTime =
    outages.checked_time ||
    data._client_sync_hhmm ||
    outages.updated_time ||
    data.updated_time_short ||
    "";
  if (syncTime && syncTime !== "--:--") {
    const updTxt = hdr.addText(syncTime);
    updTxt.font = Font.mediumSystemFont(isMedium ? 10 : 9);
    updTxt.textColor = new Color("#6B7280");
  }

  if (!outages.has_outages || intervals.length === 0) {
    mainCol.addSpacer();
    const okBox = mainCol.addStack();
    okBox.layoutVertically();
    okBox.backgroundColor = new Color("#10B981", 0.09);
    okBox.borderColor = new Color("#10B981", 0.25);
    okBox.borderWidth = 1;
    okBox.cornerRadius = 14;
    okBox.setPadding(12, 10, 12, 10);

    const r1 = okBox.addStack();
    r1.addSpacer();
    const okTitle = r1.addText("✓ Сьогодні відключень немає");
    okTitle.font = Font.boldSystemFont(isMedium ? 13 : 11);
    okTitle.textColor = new Color("#ECFDF5");
    okTitle.lineLimit = 1;
    okTitle.minimumScaleFactor = 0.75;
    r1.addSpacer();

    mainCol.addSpacer();
  } else {
    mainCol.addSpacer();

    // 2. Сумарно годин без світла
    const sumRow = mainCol.addStack();
    sumRow.layoutHorizontally();
    sumRow.centerAlignContent();
    const rDot = sumRow.addText("●");
    rDot.font = Font.systemFont(9);
    rDot.textColor = new Color("#EF4444");
    sumRow.addSpacer(6);
    const sumTxt = sumRow.addText(`Без світла: ${outages.total_hours_text || ""}`);
    sumTxt.font = Font.boldSystemFont(dense ? (isMedium ? 12.5 : 11) : (isMedium ? 13.5 : 12));
    sumTxt.textColor = new Color("#FCA5A5");
    sumTxt.lineLimit = 1;
    sumTxt.minimumScaleFactor = 0.75;
    sumRow.addSpacer();

    mainCol.addSpacer();

    // 3. Шкала 00 .. 00
    const tlImg = mainCol.addImage(renderOutageTimelineImage(intervals, isMedium, dense));
    tlImg.resizable = true;
    tlImg.imageSize = new Size(isMedium ? 295 : 138, dense ? 24 : 29);

    mainCol.addSpacer();

    // 4. Рядок "Час:" + сітка слотів (2 в одному рядку, перенесені з однаковим відступом зліва!)
    const chipsWrap = mainCol.addStack();
    chipsWrap.layoutHorizontally();
    chipsWrap.topAlignContent();

    const cap = chipsWrap.addText("Час:");
    cap.font = Font.mediumSystemFont(dense ? 9.5 : 10.5);
    cap.textColor = new Color(TEXT_MUTED);
    chipsWrap.addSpacer(5);

    const gridCol = chipsWrap.addStack();
    gridCol.layoutVertically();

    for (let i = 0; i < intervals.length; i += 2) {
      if (i > 0) gridCol.addSpacer(dense ? 3 : 4);
      const pairRow = gridCol.addStack();
      pairRow.layoutHorizontally();

      for (let j = i; j < Math.min(i + 2, intervals.length); j++) {
        if (j > i) pairRow.addSpacer(5);
        const chip = pairRow.addStack();
        chip.backgroundColor = new Color("#EF4444", 0.16);
        chip.borderColor = new Color("#EF4444", 0.35);
        chip.borderWidth = 1;
        chip.cornerRadius = dense ? 6 : 7;
        chip.setPadding(dense ? 1.5 : 2.5, 6, dense ? 1.5 : 2.5, 6);

        const cTxt = chip.addText(intervals[j].label);
        cTxt.font = Font.semiboldSystemFont(dense ? (isMedium ? 10 : 8.5) : (isMedium ? 11 : 9.2));
        cTxt.textColor = new Color("#FECACA");
        cTxt.lineLimit = 1;
        cTxt.minimumScaleFactor = 0.7;
      }
      pairRow.addSpacer();
    }
    if (!dense && !host) {
      mainCol.addSpacer(3);
    }
  }

  if (showDots) {
    addPageDotsColumn(outer, 1);
  }

  return widget;
}

function buildCombinedWidget(data, conn) {
  // Medium (4x2) / ExtraLarge (8x4): інвертор зліва, відключення справа.
  // Large (4x4): інвертор зверху, відключення знизу. Без перемикання та без точок.
  const fam = config.widgetFamily;
  const horizontal = fam === "medium" || fam === "extraLarge";
  const compactHalf = fam === "medium";
  const widget = new ListWidget();
  widget.backgroundColor = new Color(BG_COLOR_PRIMARY);
  widget.setPadding(12, 13, 12, 13);
  widget.refreshAfterDate = new Date(Date.now() + REFRESH_ONLINE_MINUTES * 60 * 1000);
  configureTapAction(widget);

  if (horizontal) {
    const row = widget.addStack();
    row.layoutHorizontally();
    const left = row.addStack();
    left.layoutVertically();
    buildInverterPageWidget(data, conn, false, left, compactHalf);

    row.addSpacer(6);
    const vSep = row.addStack();
    vSep.size = new Size(1, 0);
    vSep.backgroundColor = new Color("#FFFFFF", 0.16);
    row.addSpacer(6);

    const right = row.addStack();
    right.layoutVertically();
    buildOutagePageWidget(data, conn, false, right, compactHalf);
    return widget;
  }

  const top = widget.addStack();
  top.layoutVertically();
  buildInverterPageWidget(data, conn, false, top, false);

  widget.addSpacer(8);
  const hSep = widget.addStack();
  hSep.layoutHorizontally();
  hSep.size = new Size(0, 1);
  hSep.backgroundColor = new Color("#FFFFFF", 0.16);
  hSep.addSpacer();
  widget.addSpacer(8);

  const bottom = widget.addStack();
  bottom.layoutVertically();
  buildOutagePageWidget(data, conn, false, bottom, false);
  return widget;
}

function resolveActivePage(conn) {
  if (!conn.loeGroup) return 0;
  if (conn.forcedPage !== null) return conn.forcedPage;
  if (conn.previewPage !== undefined) return conn.previewPage;

  const saved = getKeychainValue(KEYCHAIN_PAGE_KEY);
  return saved === "1" ? 1 : 0;
}

async function main() {
  let conn = resolveConnectionConfig();
  const qp = args.queryParameters || {};
  const forceRefresh = qp.refresh === "1";

  if (qp.flip === "1" && conn.loeGroup) {
    const next = getKeychainValue(KEYCHAIN_PAGE_KEY) === "1" ? "0" : "1";
    setKeychainValue(KEYCHAIN_PAGE_KEY, next);
    if (!config.runsInWidget) {
      Safari.open("scriptable:///");
    }
  }

  if (!config.runsInWidget && !forceRefresh && qp.flip !== "1") {
    const updated = await runInteractiveMenuIfNeeded(conn);
    if (!updated) {
      Script.complete();
      return;
    }
    conn = updated;
  }

  const statusData = await fetchStatus(conn, forceRefresh);
  let widget;

  if (statusData.network_disconnected || statusData.server_unreachable) {
    widget = buildOfflineWidget(statusData, conn);
  } else {
    const showDots = Boolean(conn.loeGroup) && conn.forcedPage === null;
    const fam = config.widgetFamily;
    const allowCombined = conn.layoutMode !== "swipe";
    const combined =
      showDots && allowCombined && (fam === "medium" || fam === "large" || fam === "extraLarge");
    const activePage = resolveActivePage(conn);
    widget = combined
      ? buildCombinedWidget(statusData, conn)
      : activePage === 1 && conn.loeGroup
        ? buildOutagePageWidget(statusData, conn, showDots && !combined)
        : buildInverterPageWidget(statusData, conn, showDots && !combined);
  }

  if (config.runsInWidget) {
    Script.setWidget(widget);
  } else if (!forceRefresh && qp.flip !== "1") {
    // Показуємо прев'ю тільки при запуску з меню Scriptable (а при тапі з робочого столу завершуємо миттєво)
    if (conn.previewPage !== undefined && conn.loeGroup) {
      const singlePreview =
        conn.previewPage === 1
          ? buildOutagePageWidget(statusData, conn, true)
          : buildInverterPageWidget(statusData, conn, true);
      await singlePreview.presentMedium();
    } else {
      await widget.presentMedium();
    }
  }
  Script.complete();
}

await main();
