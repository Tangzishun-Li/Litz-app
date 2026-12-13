@echo off
setlocal
cd /d "%~dp0"
chcp 65001 >nul
set "PYTHONUTF8=1"
set "ENV_DIR=%LOCALAPPDATA%\LitzMonitor\venv"
if exist "%ENV_DIR%\Scripts\python.exe" goto ready
where py >nul 2>nul
if errorlevel 1 goto python
py -3 -m venv "%ENV_DIR%"
if not errorlevel 1 goto ready
:python
python -m venv "%ENV_DIR%"
if not errorlevel 1 goto ready
echo Please install Python 3.10 or later for Windows, then reopen this file.
echo https://www.python.org/downloads/windows/
pause
exit /b 1
:ready
"%ENV_DIR%\Scripts\python.exe" -c "import sys,psutil;sys.exit(int(psutil.__version__!='7.2.2'))" 2>nul
if not errorlevel 1 goto launch
"%ENV_DIR%\Scripts\python.exe" -m pip install --disable-pip-version-check --only-binary=:all: psutil==7.2.2
if errorlevel 1 goto failed
:launch
"%ENV_DIR%\Scripts\python.exe" monitor_node.py %*
if not errorlevel 1 exit /b 0
:failed
pause
exit /b 1
