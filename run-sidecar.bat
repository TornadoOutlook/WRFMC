@echo off
rem Starts the weather sidecar. Uses .venv in this folder, or the Python named in ARWEN_PYTHON.
cd /d "%~dp0"
if not defined ARWEN_PYTHON set "ARWEN_PYTHON=%~dp0.venv\Scripts\python.exe"
if not exist "%ARWEN_PYTHON%" (
    echo No Python at "%ARWEN_PYTHON%". Run install-sidecar.bat first, see README.
    pause
    exit /b 1
)
"%ARWEN_PYTHON%" sidecar\sidecar.py %*
if errorlevel 1 pause
