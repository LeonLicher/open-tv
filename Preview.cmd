@echo off
setlocal
cd /d "%~dp0"
if exist "tmp\cargo\bin\cargo.exe" (
  set "CARGO_HOME=%CD%\tmp\cargo"
  set "RUSTUP_HOME=%CD%\tmp\rustup"
  set "PATH=%CD%\tmp\cargo\bin;%PATH%"
)
set "PATH=%CD%\dist\Fred TV Smart;%CD%\dist\Fred TV Smart\deps;%PATH%"
set "CARGO_PROFILE_DEV_DEBUG=0"
set "CARGO_BUILD_JOBS=6"
set "NG_CLI_ANALYTICS=false"
echo Opening the live preview. Quit any other running copy of Fred TV first.
call npm.cmd run tauri -- dev
if errorlevel 1 pause
