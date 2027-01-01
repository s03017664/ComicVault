@echo off
chcp 65001 >nul
setlocal
cd /d "%~dp0"

echo ============================================
echo   ComicVault v1.1.0 - Windows Desktop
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
    echo [2/3] Installing Python dependencies...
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
    venv\Scripts\python.exe -c "import pypdf" >nul 2>nul
    if errorlevel 1 (
        echo Updating dependencies for ComicVault v1.1.0...
        venv\Scripts\pip.exe install -r requirements.txt
    )
)

echo Starting ComicVault v1.1.0 server on http://127.0.0.1:8765 ...
start "" "http://127.0.0.1:8765"
venv\Scripts\python.exe -m uvicorn backend.main:app --host 127.0.0.1 --port 8765
pause
