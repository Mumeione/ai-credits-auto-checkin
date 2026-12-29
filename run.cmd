@echo off
rem =====================================================================
rem  Auto Checkin - credential tool for Windows
rem
rem  Usage:
rem    Double-click  -> menu mode (choose 1..5)
rem    run.cmd ARGS  -> pass ARGS straight to extract_tokens.py
rem                   e.g. run.cmd --auth wb
rem                        run.cmd --auth trae --loop
rem                        run.cmd --export-all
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

if not "%~1"=="" (
    set "ARG1=%~1"
    if /i "!ARG1!"=="--help" goto :run_args_only
    if /i "!ARG1!"=="-h" goto :run_args_only
    if /i "!ARG1!"=="/help" goto :end
    call :archive_old
    %PY% extract_tokens.py %*
    goto :after_run
)
goto :menu

:run_args_only
%PY% extract_tokens.py %*
goto :end

:menu
echo Please choose what to do:
echo   1. Extract from current PC desktop login (legacy)
echo   2. Authorize WorkBuddy account via browser (independent session)
echo   3. Authorize Trae account via browser (independent session)
echo   4. Export ALL browser-authorized accounts saved in auth_store.json
echo   5. Exit
echo.
set "CHOICE="
set /p "CHOICE=Enter 1-5 then press Enter: "
if "%CHOICE%"=="1" goto :menu_1
if "%CHOICE%"=="2" goto :menu_2
if "%CHOICE%"=="3" goto :menu_3
if "%CHOICE%"=="4" goto :menu_4
if "%CHOICE%"=="5" goto :end
echo Invalid or empty choice. Nothing was changed.
goto :end

:menu_1
call :archive_old
%PY% extract_tokens.py
goto :after_run

:menu_2
call :archive_old
%PY% extract_tokens.py --auth wb --loop
goto :after_run

:menu_3
call :archive_old
%PY% extract_tokens.py --auth trae --loop
goto :after_run

:menu_4
call :archive_old
%PY% extract_tokens.py --export-all
goto :after_run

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
    echo ------------------------------------------
    echo   Next: open the App - [Add account] - Paste - Confirm
    echo   Tip: copy any plain text afterwards to clear clipboard.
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
