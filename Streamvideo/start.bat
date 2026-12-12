@echo off
cd /d "%~dp0"

echo Starting server in Docker...
docker compose up -d --build stream-server
if errorlevel 1 goto fail

echo Compiling Java files...
javac *.java
if errorlevel 1 goto fail

echo Waiting for the server...
timeout /t 4 /nobreak >nul

start "Control Panel" java ControlPanel
start "Player 1" java PlayerClient localhost 5000
start "Player 2" java PlayerClient localhost 5000
exit /b 0

:fail
echo.
echo Something failed - see the message above.
pause
