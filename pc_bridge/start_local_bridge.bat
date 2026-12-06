@echo off
setlocal
cd /d "%~dp0"
title Antigravity PC Local Remote Bridge (Port 8765)
python antigravity_local_bridge.py --port 8765
pause
