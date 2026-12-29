@echo off
rem =====================================================================
rem  Auto Checkin - credential tool for Windows
rem
rem  Double-click -> interactive loop menu (switch WB / Trae freely, export anytime).
rem  run.cmd ARGS -> pass ARGS straight to extract_tokens.py
rem                  e.g. run.cmd --auth wb   /   run.cmd --export-all
rem
rem  NOTE: keep this file pure ASCII, CRLF line endings, and NO BOM.
rem =====================================================================
setlocal enabledelayedexpansion
chcp 65001 >nul
cd /d "%~dp0"
set "PYTHONUTF8=1"

echo ==========================================
echo   Auto Checkin  -  Credential Tool
echo ==========================================
echo.

set "PY="
where py >nul 2>nul && set "PY=py -3"
if not defined PY (
    where python >nul 2>nul && set "PY=python"
)
if not defined PY (
    echo [ERROR] Python not found.
    echo         Install Python 3.8+ and tick "Add python.exe to PATH".
    goto :end
)

%PY% -c "import Crypto" >nul 2>nul
if errorlevel 1 (
    echo Installing pycryptodome ...
    %PY% -m pip install -q --disable-pip-version-check pycryptodome
    if errorlevel 1 (
        echo [ERROR] pip install failed. Run manually: %PY% -m pip install pycryptodome
        goto :end
    )
)

if "%~1"=="" goto :interactive
set "ARG1=%~1"
if /i "!ARG1!"=="--help" goto :args_only
if /i "!ARG1!"=="-h" goto :args_only
call :archive_old
%PY% extract_tokens.py %*
goto :after_run

:args_only
%PY% extract_tokens.py %*
goto :end

:interactive
rem Interactive mode manages its own store/export/clipboard in Python and loops
rem until the user chooses 0. Never archive away store files here.
%PY% extract_tokens.py --interactive --out "checkin_auth.json" --store "auth_store.json"
goto :end

:after_run
echo.
if not exist "checkin_auth.json" (
    echo [ERROR] No new checkin_auth.json was generated, nothing copied to clipboard.
    if exist "checkin_auth.json.bak" echo         Previous result is safe at checkin_auth.json.bak
    goto :end
)
for %%A in ("checkin_auth.json") do set "SZ=%%~zA"
if "!SZ!"=="0" (
    echo [ERROR] checkin_auth.json is empty, nothing copied.
    goto :end
)
type "checkin_auth.json" | clip
if errorlevel 1 (
    echo [WARN] Could not copy to clipboard. Open checkin_auth.json and copy manually.
) else (
    echo ==========================================
    echo   DONE - content copied to clipboard
    echo ==========================================
)
goto :end

:archive_old
if exist "checkin_auth.json" move /y "checkin_auth.json" "checkin_auth.json.bak" >nul
exit /b 0

:end
echo.
pause
endlocal
