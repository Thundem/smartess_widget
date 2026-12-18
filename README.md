# SmartESS / Dessmonitor — Кросплатформний віджет моніторингу інвертора

Легкий клієнт-серверний сервіс для відображення стану домашньої системи резервного живлення на смартфонах **iOS (Scriptable)** та **Android (KWGT)** на основі даних хмарного API **SmartESS / Dessmonitor**.

Спроєктовано з урахуванням особливостей гібридних інверторів **Daxtromn / Anenji AGH-8.2KW-PLUS** (Dual MPPT, Wi-Fi даталогер Eybond) та акумуляторів **Growatt HOPE 16.0L-A1** (LiFePO4 48 В / 51.2 В), включно з автоматичним резервним переходом на вольтаж батареї (`bat_v`), коли зв'язок із BMS (`bat_soc`) неактивний.

---

## Архітектура та стани живлення

Бекенд на **Python 3.11 + FastAPI** опитує Dessmonitor Cloud API з in-memory кешуванням (`API_CACHE_TTL_SECONDS`) і віддає уніфікований плоский JSON через `GET /api/status`:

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
│   ├── main.py             # FastAPI додаток, in-memory кеш, веб-панель та роути
│   ├── dessmonitor.py      # Асинхронний клієнт API SmartESS / Dessmonitor (SHA-1 auth + телеметрія)
│   ├── status_logic.py     # Логіка визначення станів GRID / BATTERY / OFFLINE та нормалізація BMS
│   ├── requirements.txt    # Залежності Python
│   ├── .env.example        # Шаблон змінних середовища
│   └── Dockerfile          # Мультистейдж Docker-образ на базі python:3.11-slim
├── clients/
│   ├── ios_scriptable.js   # Готовий скрипт віджета для iPhone (Scriptable)
│   └── android_kwgt.md     # Покрокові формули та налаштування для Android (KWGT)
└── README.md
```

---

## Швидкий старт (Локальний запуск)

1. Перейдіть у директорію бекенду та створіть файл `.env`:
   ```bash
   cd backend
   cp .env.example .env
   ```
2. Відредагуйте `.env`, вказавши ваш логін і пароль від SmartESS / Dessmonitor:
   ```dotenv
   DESS_USERNAME=your_smartess_login
   DESS_PASSWORD=your_smartess_password
   DESS_BASE_URL=https://api.dessmonitor.com/public/
   STALE_TIMEOUT_MINUTES=15
   GRID_VOLTAGE_THRESHOLD=180
   API_CACHE_TTL_SECONDS=60
   TZ=Europe/Kyiv
   ```
   *(Ідентифікатори інвертора `pn`, `sn`, `devcode` визначаються автоматично через `webQueryDeviceEs`. За потреби їх можна зафіксувати явно через `DESS_PN`, `DESS_SN`, `DESS_DEVCODE`).*

3. Встановіть залежності та запустіть сервер:
   ```bash
   pip install -r requirements.txt
   uvicorn main:app --host 0.0.0.0 --port 8000
   ```
4. Перевірте роботу ендпоінтів:
   - Статус JSON для віджетів: `http://localhost:8000/api/status`
   - Healthcheck контейнера: `http://localhost:8000/health`
   - Міні веб-панель у браузері: `http://localhost:8000/`

---

## Деплой у Docker

Збірка та запуск оптимізованого мультистейдж контейнера (`python:3.11-slim`, непривілейований користувач `appuser`, вбудований `HEALTHCHECK`):

```bash
cd backend
docker build -t smartess-widget-api .

docker run -d \
  --name smartess-widget \
  --restart unless-stopped \
  -p 8000:8000 \
  --env-file .env \
  smartess-widget-api
```

Для доступу зі смартфонів поза домашньою мережею рекомендується опублікувати порт `8000` через зворотний проксі з HTTPS (Caddy, Nginx, Cloudflare Tunnel або Tailscale Funnel).

---

## Приклад відповіді `GET /api/status`

```json
{
  "status": "BATTERY",
  "label": "Від АКБ",
  "color": "#F59E0B",
  "grid_v": 0.0,
  "pv_w": 420,
  "load_w": 180,
  "bat_v": 53.2,
  "bat_soc": null,
  "is_stale": false,
  "updated_at": "2026-12-18T19:05:00+02:00",
  "updated_time_short": "19:05"
}
```

---

## Підключення мобільних віджетів

### iOS (Scriptable)
1. Встановіть додаток **Scriptable** з App Store.
2. Створіть новий скрипт із назвою `smartess_widget` та скопіюйте в нього код із [`clients/ios_scriptable.js`](clients/ios_scriptable.js).
3. Вкажіть адресу вашого сервера у константі `DEFAULT_BACKEND_URL` на початку скрипта **або** передайте URL напряму в полі **Parameter** під час додавання віджета Scriptable на робочий стіл iOS.
4. Додайте віджет Scriptable (розмір **Small** або **Medium**) на домашній екран і виберіть скрипт `smartess_widget`.

### Android (KWGT)
Дотримуйтесь покрокової інструкції та готових формул у файлі [`clients/android_kwgt.md`](clients/android_kwgt.md).
