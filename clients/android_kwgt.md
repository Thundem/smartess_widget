# Налаштування віджета для Android (KWGT Kustom Widget Maker)

Інструкція зі створення домашнього віджета моніторингу інвертора **SmartESS / Dessmonitor** (розмір **2×2** або **4×1**) на базі єдиного ендпоінта `GET /api/status`.

---

## 1. Підготовка та глобальні змінні

1. Встановіть **KWGT Kustom Widget Maker** із Google Play.
2. Додайте порожній віджет KWGT розміром **2×2** (або **4×1**) на робочий стіл Android та натисніть на нього для відкриття редактора.
3. Перейдіть на вкладку **Globals** (Глобальні змінні) та додайте текстову змінну:
   - **Title (Назва):** `url`
   - **Type (Тип):** `Text`
   - **Value (Значення):**
     ```text
     https://your-backend.example.com/api/status
     ```
4. У налаштуваннях KWGT (**Settings → Network Refresh**) встановіть інтервал оновлення мережі на **5 Minutes** (або **15 Minutes** для економії заряду).

---

## 2. Структура шарів віджета (Items)

### 2.1. Фон картки (`Shape`)
1. Додайте елемент **Shape** (Фігура):
   - **Shape:** `Rectangle`
   - **Width / Height:** на весь розмір контейнера (наприклад, `320` × `320` для `2×2` або `680` × `180` для `4×1`)
   - **Corners (Заокруглення):** `36`
2. Перейдіть на вкладку **FX / Paint**:
   - **Style:** `Fill`
   - **Color:** `#FF111827` (фірмовий темний фон `#111827`)
3. *(Опціонально — тонка акцентна рамка за кольором стану)* Додайте копію `Shape` зі стилем `Stroke`, `Stroke` = `3`, та переведіть поле **Color** у режим формули (іконка калькулятора):
   ```text
   $wg(gv(url), json, .color)$
   ```

---

### 2.2. Контейнер вмісту (`Stack Group`)
Додайте **Stack Group** (`Vertical Left` або `Vertical Center`), відступи (**Layer → Padding**): `24` з усіх боків.

#### Верхній рядок: індикатор + статус (`Horizontal Stack Group`)
1. **Індикатор-крапка (`Shape → Circle`):**
   - **Size:** `18`
   - **Paint → Color (Формула):**
     ```text
     $wg(gv(url), json, .color)$
     ```
2. **Відступ або `Text` (Статус живлення):**
   - **Font Size:** `22` (Bold), колір `#FFF9FAFB`
   - **Text (Формула):**
     ```text
     $wg(gv(url), json, .label)$$if(wg(gv(url), json, .is_stale) = "true", " ⟳", "")$
     ```

#### Центральний рядок: генерація сонячних панелей (`Text`)
- **Font Size:** `40` (Bold), колір `#FFF9FAFB`
- **Text (Формула):**
  ```text
  ☀️ $tc(ell, wg(gv(url), json, .pv_w), 6)$ Вт
  ```
  *(Або прямий виклик без обмеження довжини: `☀️ $wg(gv(url), json, .pv_w)$ Вт`)*

#### Нижній рядок: споживання + АКБ (`bat_soc` / фолбек `bat_v`) + час (`Text`)
- **Font Size:** `18` (Medium), колір `#FF9CA3AF`
- **Формула резервної підстановки батареї (згідно п. 5.3 ТЗ із безпечною перевіркою `null` у парсері KWGT):**
  ```text
  $if(wg(gv(url), json, .bat_soc) != "" & wg(gv(url), json, .bat_soc) != "null" & wg(gv(url), json, .bat_soc) > 0, wg(gv(url), json, .bat_soc) + "%", wg(gv(url), json, .bat_v) + " В")$
  ```
  > **Примітка:** У синтаксисі Kustom логічне «І» записується одинарним амперсандом `&` (у новіших версіях KWGT також підтримується `&&`:
  > `$if(wg(gv(url), json, .bat_soc) != "" && wg(gv(url), json, .bat_soc) > 0, wg(gv(url), json, .bat_soc) + "%", wg(gv(url), json, .bat_v) + " В")$`). Перевірка `!= "null"` гарантує коректний перехід на вольтаж `bat_v`, якщо JSON-парсер KWGT серіалізує `null` як рядок `"null"`.

- **Повна формула нижнього рядка:**
  ```text
  ⚡ $wg(gv(url), json, .load_w)$ Вт · 🔋 $if(wg(gv(url), json, .bat_soc) != "" & wg(gv(url), json, .bat_soc) != "null" & wg(gv(url), json, .bat_soc) > 0, wg(gv(url), json, .bat_soc) + "%", wg(gv(url), json, .bat_v) + " В")$ · $wg(gv(url), json, .updated_time_short)$
  ```

---

## 3. Обробка кліку на віджет (Touch Action)

Щоб оновлювати дані одним натисканням на віджет:
1. Перейдіть на кореневу вкладку **Touch** у редакторі KWGT.
2. Натисніть **`+`** для додавання дії:
   - **Action:** `Kustom Action`
   - **Mode:** `Force RSS/Text/WG Update` *(примусово перезавантажує JSON з `gv(url)`)*
3. *(Опціонально)* Для переходу на веб-панель додайте другу дію на окрему зону (наприклад, на центральний рядок):
   - **Action:** `Open Link`
   - **URL:** адреса вашого бекенду (`https://your-backend.example.com/`)

Натисніть іконку **Save (Дискета)** у верхній панелі KWGT — віджет готовий до роботи.
