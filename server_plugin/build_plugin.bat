@echo off
chcp 65001 >nul
echo ====================================================
echo   ИИ Оператор OBLIVION — Сборка серверного плагина
echo ====================================================
echo.

cd /d "%~dp0"

if not exist "..\client_mod\gradlew.bat" (
    echo [ОШИБКА] Не найден ..\client_mod\gradlew.bat
    pause
    exit /b 1
)

call "..\client_mod\gradlew.bat" -p "%~dp0" build --no-daemon

if %errorlevel% neq 0 (
    echo.
    echo [ОШИБКА] Сборка плагина не удалась!
    pause
    exit /b 1
)

echo.
echo ====================================================
echo   ГОТОВО! Плагин собран:
echo   server_plugin\build\libs\AiOperatorOblivion-Plugin-1.0.0.jar
echo.
echo   Скопируйте этот .jar в папку plugins/ вашего сервера
echo   Paper / Purpur / Spigot (1.21.1 – 26.2) и перезапустите!
echo ====================================================
pause
