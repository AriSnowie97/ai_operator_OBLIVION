@echo off
chcp 65001 >nul
title OBLIVION Cinema Studio
cd /d "%~dp0"

set "PY=C:\Users\arina\AppData\Local\Programs\Python\Python313\python.exe"
if not exist "%PY%" set "PY=python"

echo ========================================================
echo    OBLIVION Cinema Studio — Видеоредактор повторов
echo ========================================================
echo Запуск локального сервера на http://127.0.0.1:8765 ...
echo (Не закрывайте это окно, пока работаете в редакторе)
echo.

"%PY%" "%~dp0oblivion_studio.py"
pause
