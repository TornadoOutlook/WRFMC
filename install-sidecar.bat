@echo off
rem Installs the weather sidecar into .venv in this folder. Needs Python 3.12, 3.13 or 3.14 (python.org) and an NVIDIA driver.
cd /d "%~dp0"
for %%v in (3.13 3.12 3.14) do if not exist ".venv\Scripts\python.exe" py -%%v -m venv .venv 2>nul
if not exist ".venv\Scripts\python.exe" (
    echo No Python 3.12, 3.13 or 3.14 found. Install one from python.org, then start this again.
    pause
    exit /b 1
)
".venv\Scripts\python.exe" -m pip install -r requirements.txt
if errorlevel 1 (
    echo The installation did not finish, see the messages above.
    pause
    exit /b 1
)
echo Done. Start the weather with run-sidecar.bat
pause
