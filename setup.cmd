@echo off
setlocal
pushd "%~dp0" >nul
set "PAUSE_AT_END="
if "%~1"=="" set "PAUSE_AT_END=1"
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\setup.ps1" %*
set "EXIT_CODE=%ERRORLEVEL%"
popd
if defined PAUSE_AT_END (
  echo.
  pause
)
exit /b %EXIT_CODE%
