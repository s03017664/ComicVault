@echo off
chcp 65001 >nul
setlocal
cd /d "%~dp0"

echo ============================================
echo   ComicVault v1.2.1 - Windows Desktop
echo ============================================

where python >nul 2>nul
if errorlevel 1 (
    echo [ERROR] Python 3.10+ not found in PATH. Please install Python from https://www.python.org/
    pause
    exit /b 1
)

if not exist "venv\Scripts\python.exe" (
    echo [1/3] Creating virtual environment...
    python -m venv venv
    if errorlevel 1 (
        echo [ERROR] Failed to create virtual environment.
        pause
        exit /b 1
    )
    echo [2/3] Upgrading pip and installing dependencies...
    venv\Scripts\python.exe -m pip install --upgrade pip
    venv\Scripts\pip.exe install -r requirements.txt
    if errorlevel 1 (
        echo [ERROR] Failed to install dependencies.
        pause
        exit /b 1
    )
    echo [3/3] Installing Playwright Chromium browser...
    venv\Scripts\playwright.exe install chromium
) else (
    echo Checking and syncing Python dependencies from requirements.txt...
    venv\Scripts\pip.exe install -q -r requirements.txt
    if errorlevel 1 (
        echo [ERROR] Failed to update dependencies from requirements.txt.
        pause
        exit /b 1
    )
)

echo Starting ComicVault v1.2.1 server on http://127.0.0.1:8765 ...
start "" "http://127.0.0.1:8765"
venv\Scripts\python.exe -m uvicorn backend.main:app --host 127.0.0.1 --port 8765
pause
