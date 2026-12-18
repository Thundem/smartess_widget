# SmartESS / Dessmonitor — Кросплатформний віджет моніторингу інвертора

Легкий клієнт-серверний сервіс для відображення стану домашньої системи резервного живлення на смартфонах **iOS (Scriptable)** та **Android (KWGT)** на основі даних хмарного API **SmartESS / Dessmonitor**.

Спроєктовано з урахуванням особливостей гібридних інверторів **Daxtromn / Anenji AGH-8.2KW-PLUS** (Dual MPPT, Wi-Fi даталогер Eybond) та акумуляторів **Growatt HOPE 16.0L-A1** (LiFePO4 48 В / 51.2 В), включно з автоматичним резервним переходом на вольтаж батареї (`bat_v`), коли зв'язок із BMS (`bat_soc`) неактивний.

### Мультиакаунтний режим (введення логіна й пароля прямо у віджеті)
Сервер можна розгорнути на **Render** **без жодних паролів у змінних середовища** — кожен смартфон передає власний логін та пароль SmartESS:
- **iOS (Scriptable):** через вбудоване спливаюче вікно налаштування (дані зберігаються в захищеному **iOS Keychain** і передаються в HTTP-заголовках `X-Dess-Username` / `X-Dess-Password`) або через параметр віджета.
- **Android (KWGT):** через змінні `user` та `pass` у вкладці **Globals** самого віджета (`?user=...&pass=...`, паролі автоматично маскуються в логах сервера).
- **Веб-панель (`/`):** кнопка **«Акаунт»** дозволяє ввести логін і пароль прямо у браузері (зберігаються локально у `localStorage`).
- За бажанням `DESS_USERNAME` і `DESS_PASSWORD` також можна задати в `.env` на сервері як акаунт за замовчуванням.

---

## Архітектура та стани живлення

Бекенд на **Python 3.11 + FastAPI** опитує Dessmonitor Cloud API з ізольованим in-memory кешуванням для кожного акаунта (`API_CACHE_TTL_SECONDS`) і віддає уніфікований плоский JSON через `GET /api/status`:

| Статус (`status`) | Колір (`color`) | Умова визначення | Відображення (`label`) |
| :--- | :--- | :--- | :--- |
| `OFFLINE` | `#EF4444` | Дані старіші за `STALE_TIMEOUT_MINUTES` хв **АБО** (`grid_v < 50` і `load_w == 0`) | **Немає світла** |
| `GRID` | `#10B981` | `grid_v >= GRID_VOLTAGE_THRESHOLD` (за замовчуванням `180` В) | **Мережа є** |
| `BATTERY` | `#F59E0B` | `grid_v < 50` (або нижче порогу мережі) і `load_w > 0` | **Від АКБ** |

У разі тимчасового збою зовнішньої мережі або хмари Dessmonitor бекенд повертає останній успішний зріз із прапорцем `"is_stale": true`.

---

## Структура проєкту

```text
smartess-widget/
├── backend/
│   ├── main.py             # FastAPI додаток, мультиакаунтний кеш, веб-панель та роути
│   ├── dessmonitor.py      # Асинхронний клієнт API SmartESS / Dessmonitor (SHA-1 auth + телеметрія)
│   ├── status_logic.py     # Логіка визначення станів GRID / BATTERY / OFFLINE та нормалізація BMS
│   ├── requirements.txt    # Залежності Python
│   ├── .env.example        # Шаблон змінних середовища
│   └── Dockerfile          # Мультистейдж Docker-образ на базі python:3.11-slim (підтримує $PORT)
├── clients/
│   ├── android_app/        # Нативний Android-додаток (.apk) із готовим віджетом (без KWGT)
│   ├── ios_scriptable.js   # Готовий скрипт віджета для iPhone (вікно входу + iOS Keychain)
│   └── android_kwgt.md     # Альтернативні формули для Android (KWGT)
├── .github/workflows/
│   └── build-android-apk.yml # Автоматична збірка smartess-widget.apk у GitHub Actions
└── README.md
```

---

## Деплой на Render.com (без паролів на сервері)

1. Створіть **New → Web Service** на [Render](https://dashboard.render.com/) і підключіть ваш GitHub-репозиторій.
2. Вкажіть:
   - **Root Directory:** `backend`
   - **Runtime:** `Python 3` (Build: `pip install -r requirements.txt`, Start: `uvicorn main:app --host 0.0.0.0 --port $PORT`) **або** `Docker`.
3. Змінні середовища (`DESS_USERNAME`, `DESS_PASSWORD`) на Render **додавати не обов'язково** — ви введете їх прямо у віджеті на смартфоні! За потреби можна задати лише `TZ=Europe/Kyiv`.

---

## Швидкий старт (Локальний запуск)

```bash
cd backend
cp .env.example .env
pip install -r requirements.txt
uvicorn main:app --host 0.0.0.0 --port 8000
```

Ендпоінти:
- Статус JSON для віджетів: `http://localhost:8000/api/status`
- Healthcheck контейнера: `http://localhost:8000/health`
- Веб-панель із налаштуванням акаунта: `http://localhost:8000/`

---

## Підключення мобільних віджетів

### iOS (Scriptable)
1. Встановіть **Scriptable** з App Store, створіть скрипт `smartess_widget` і вставте код із [`clients/ios_scriptable.js`](clients/ios_scriptable.js).
2. Натисніть ▶️ (**Play**) у додатку Scriptable — відкриється вікно, куди ви вводите URL вашого сервера на Render, логін та пароль SmartESS (вони безпечно зберігаються в **iOS Keychain**).
3. Додайте віджет Scriptable на робочий стіл iPhone та оберіть скрипт `smartess_widget`.
   *(Також можна мати кілька різних віджетів для різних інверторів, передавши у полі **Parameter** рядок `логін:пароль` або `https://server.onrender.com|логін|пароль`).*

### Android — Варіант 1 (Рекомендовано: готовий `.apk` у 2 кліки без KWGT)
GitHub Actions автоматично збирає нативний Android-додаток **`smartess-widget.apk`** (~1.5 МБ):
1. На смартфоні відкрийте розділ **Releases** вашого GitHub-репозиторію (або вкладку **Actions → Build Android Widget APK → Artifacts**) і завантажте та встановіть **`smartess-widget.apk`**.
2. Відкрийте додаток **«SmartESS Віджет»**, введіть URL сервера на Render, ваш логін і пароль SmartESS → натисніть **«Зберегти та перевірити зв'язок»**, а потім **«➕ Додати віджет на головний екран»**.
   - Натискання на сам віджет на робочому столі миттєво оновлює дані, а іконка `⚙` відкриває налаштування.

### Android — Варіант 2 (Через конструктор KWGT)
Якщо ви використовуєте KWGT, у вкладці **Globals** створіть змінні `server`, `user`, `pass` та `url` і вставте формули згідно з [`clients/android_kwgt.md`](clients/android_kwgt.md).
