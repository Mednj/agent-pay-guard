@echo off
setlocal
title Agent Pay Guard - setup
cd /d "%~dp0"

curl -s -f -o nul http://127.0.0.1:8080/health && (
  echo Something already runs on port 8080, probably another Guard. Close its window first.
  goto end
)

rem Uses the Java 17 that IntelliJ installs, if there is one. Otherwise JAVA_HOME, then PATH.
for /d %%J in ("%USERPROFILE%\.jdks\corretto-17*") do set "JAVA_HOME=%%J"
if defined JAVA_HOME (echo Java: %JAVA_HOME%) else (echo Java: the one on your PATH, which must be 17 or later)

echo [1/3] Building. The first time downloads Gradle and can take a few minutes...
call gradlew.bat --console=plain installDist > setup.log 2>&1
if errorlevel 1 goto failed

echo [2/3] Preparing the agent's side in Python...
if not exist .venv\Scripts\python.exe python -m venv .venv >> setup.log 2>&1
.venv\Scripts\python.exe -m pip install -q -r mcp-server\requirements.txt >> setup.log 2>&1
if errorlevel 1 goto failed

echo [3/3] Starting the Guard in its own window. Your approval code is shown there.
echo       Type the code by hand: Ctrl+C in that window would stop the Guard.
start "Payment Guard - approval code here" cmd /k build\install\agent-pay-guard\bin\agent-pay-guard.bat
set /a tries=0
:wait
curl -s -f -o nul http://127.0.0.1:8080/health && goto ready
set /a tries+=1
if %tries% geq 30 (
  echo The Guard did not start. Look at its window for the reason.
  goto end
)
timeout /t 1 /nobreak > nul
goto wait

:ready
if defined GUARD_TOUR (
  .venv\Scripts\python.exe scripts\demo_tour.py
  goto end
)
echo The Guard is ready: http://localhost:8080
echo Ask Claude to buy something. For the guided demo, close both windows and run demo-windows.bat
goto end

:failed
echo.
echo Setup failed. Details are in setup.log

:end
echo.
pause
