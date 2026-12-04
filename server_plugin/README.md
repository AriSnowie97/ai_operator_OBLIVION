# ИИ Оператор OBLIVION — Серверный плагин (Paper / Purpur / Spigot)

Серверный плагин **`AiOperatorOblivion`** для Minecraft **1.21.1 – 26.2** (Paper, Purpur, Spigot).

## Как это работает
1. Вы кладёте `AiOperatorOblivion-Plugin-1.0.0.jar` в папку `plugins/` сервера и перезапускаете его.
2. **Обычные игроки без мода вообще ничего не замечают** — никаких сообщений и лишних пакетов.
3. Когда на сервер заходит контент-мейкер с установленным клиентским Fabric-модом **`ai-operator-client-1.2.0.jar`**:
   * Плагин автоматически обнаруживает его через стандартный **Plugin Messaging Channel** (`oblivion:ai_operator`).
   * Игроку в правом верхнем углу экрана всплывает уведомление **«как ачивка» (Minecraft Toast)**:
     > **ИИ Оператор OBLIVION**
     > `✓ Подключено к серверу!`
   * Плагин автоматически передаёт моду адрес Core-сервера WebSocket (из `config.yml`), поэтому игроку не нужно вручную редактировать конфиги (**Zero-Config**).
   * Когда игрок запускает или останавливает запись (через OBS, ИИ/MCP, `.cam rec` или `/aiop rec`), у него всплывает ачивка **`ИИ Оператор OBLIVION — ● Идёт запись`**, а на сервере обновляется статус `[● REC]` в `/aiop list` — при этом игрок **может абсолютно нормально играть**!

## Команды (`/aiop`, алиасы `/aioperator`, `/oblivioncam`)

| Команда | Описание | Право |
|---|---|---|
| `/aiop status` | Проверить подключение вашего мода, OBS и статус записи | `aioperator.use` (всем) |
| `/aiop list` | Список онлайн-игроков с модом **ИИ Оператор OBLIVION** и значками `[● REC]` | `aioperator.list` (всем) |
| `/aiop rec [start\|stop\|toggle] [игрок]` | Запустить / остановить запись OBS + показать Toast-ачивку | `aioperator.use` (чужой игрок — `aioperator.admin`) |
| `/aiop cam <front\|back\|side\|top\|orbit\|off\|on\|stop\|fov> [число]` | Управление камерой оператора прямо с сервера | `aioperator.use` |
| `/aiop toast <игрок\|all> <текст>` | Отправить всплывающее Toast-уведомление «как ачивка» | `aioperator.admin` (себе — `aioperator.use`) |
| `/aiop reload` | Перезагрузить `config.yml` и отправить настройки всем подключённым модам | `aioperator.admin` |

## Сборка плагина
Запустите `build_plugin.bat` или выполните из корня репозитория:
```powershell
.\client_mod\gradlew.bat -p server_plugin build
```
Готовый файл появится по пути:
`server_plugin\build\libs\AiOperatorOblivion-Plugin-1.0.0.jar`
