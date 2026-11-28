@echo off
setlocal
cd /d "%~dp0"
echo ============================================================
echo   HwightLAN - Deploy Vinh Vien len Cloudflare Workers (Free)
echo ============================================================
echo.
if not exist node_modules (
    echo [1/3] Dang cai dat Wrangler...
    call npm install --no-audit --no-fund
)
echo [2/3] Dang kiem tra dang nhap Cloudflare...
call npx wrangler whoami >nul 2>&1
if errorlevel 1 (
    echo Trinh duyet se mo trang dang nhap Cloudflare - hay bam Allow!
    call npx wrangler login
)
echo.
echo [3/3] Dang deploy HwightLAN len Cloudflare Edge (APAC)...
call npx wrangler deploy
echo.
echo ============================================================
echo   HOAN TAT! Copy link https://hwightlan-server.*.workers.dev
echo   o tren va gui lai de gan cung vinh vien vao file APK!
echo ============================================================
pause
