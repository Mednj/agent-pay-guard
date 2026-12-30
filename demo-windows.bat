@echo off
rem Guided demo with its own empty data folder and the local card host. Your usual data is not touched.
setlocal
cd /d "%~dp0"
set "STRIPE_SECRET_KEY="
set "GUARD_DATA=data-demo"
set "WATCH_SECONDS=2"
set "GUARD_TOUR=1"
if exist data-demo rmdir /s /q data-demo
call start-windows.bat
