@echo off
setlocal
cd /d "%~dp0"
title Antigravity PC Local Remote Bridge v1.4.0 (Port 8765 / UDP 8766)
if exist "D:\python\python.exe" (
    "D:\python\python.exe" antigravity_local_bridge.py --port 8765
) else (
    python antigravity_local_bridge.py --port 8765
)
pause
