@echo off
rem Plays the agent without an AI. Run start-windows.bat first.
title Agent Pay Guard - scripted demo
cd /d "%~dp0"
.venv\Scripts\python.exe scripts\demo_agent.py
echo.
pause
