@echo off
setlocal
where node.exe >nul 2>&1
if errorlevel 1 (
    echo Install Node.js 22 or newer to run the FFmpeg setup.
    goto fail
)
node.exe "%~dp0music-tools\install-ffmpeg.cjs"
if errorlevel 1 goto fail
echo FFmpeg is ready for audio conversion.
exit /b 0
:fail
pause
exit /b 1
