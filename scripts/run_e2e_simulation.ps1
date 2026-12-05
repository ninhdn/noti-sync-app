$ErrorActionPreference = "Stop"

$RootDir = Split-Path -Parent $PSScriptRoot
$WorkerDir = Join-Path $RootDir "backend-worker"
$AndroidDir = Join-Path $RootDir "android-app"
$WranglerOutLog = Join-Path $env:TEMP "notisync_wrangler_e2e.log"
$WranglerErrLog = Join-Path $env:TEMP "notisync_wrangler_e2e.err.log"
$WranglerProc = $null

function Stop-WranglerTree {
    if ($null -ne $WranglerProc -and -not $WranglerProc.HasExited) {
        try {
            & taskkill.exe /PID $WranglerProc.Id /T /F 2>$null | Out-Null
        } catch {
            Stop-Process -Id $WranglerProc.Id -Force -ErrorAction SilentlyContinue
        }
    }
}

try {
    Write-Host "============================================================"
    Write-Host "1/4 Backend Worker Typecheck & Vitest Unit Tests"
    Write-Host "============================================================"
    if (-not (Test-Path (Join-Path $WorkerDir "node_modules"))) {
        & npm.cmd --prefix $WorkerDir ci
        if ($LASTEXITCODE -ne 0) { throw "npm ci failed" }
    }
    & npm.cmd --prefix $WorkerDir run typecheck
    if ($LASTEXITCODE -ne 0) { throw "backend typecheck failed" }
    & npm.cmd --prefix $WorkerDir test
    if ($LASTEXITCODE -ne 0) { throw "backend vitest failed" }

    Write-Host "============================================================"
    Write-Host "2/4 Starting Local Cloudflare Worker (wrangler dev :8787)"
    Write-Host "============================================================"
    $wranglerArgs = @(
        "wrangler", "dev", "--port", "8787", "--local", "--inspector-port", "0",
        "--var", "FCM_ENDPOINT_OVERRIDE:http://127.0.0.1:8788/fcm/send",
        "--var", "FCM_OAUTH_ENDPOINT_OVERRIDE:http://127.0.0.1:8788/oauth/token",
        "--var", "FCM_PROJECT_ID:noti-sync-sim",
        "--var", "FCM_CLIENT_EMAIL:sim@noti-sync-sim.iam.gserviceaccount.com",
        "--var", "FCM_PRIVATE_KEY:TEST_BYPASS"
    )
    $WranglerProc = Start-Process -FilePath "npx.cmd" `
        -ArgumentList $wranglerArgs `
        -WorkingDirectory $WorkerDir `
        -RedirectStandardOutput $WranglerOutLog `
        -RedirectStandardError $WranglerErrLog `
        -NoNewWindow `
        -PassThru

    $healthy = $false
    for ($i = 0; $i -lt 40; $i++) {
        if ($WranglerProc.HasExited) {
            Write-Host "wrangler dev exited unexpectedly:"
            if (Test-Path $WranglerOutLog) { Get-Content $WranglerOutLog }
            if (Test-Path $WranglerErrLog) { Get-Content $WranglerErrLog }
            throw "wrangler dev exited prematurely"
        }
        try {
            $resp = Invoke-WebRequest -Uri "http://127.0.0.1:8787/health" -UseBasicParsing -TimeoutSec 2
            if ($resp.StatusCode -eq 200) {
                $healthy = $true
                Write-Host "wrangler dev is healthy on http://127.0.0.1:8787"
                break
            }
        } catch {
            Start-Sleep -Milliseconds 500
        }
    }

    if (-not $healthy) {
        if (Test-Path $WranglerOutLog) { Get-Content $WranglerOutLog }
        if (Test-Path $WranglerErrLog) { Get-Content $WranglerErrLog }
        throw "Timed out waiting for wrangler dev on :8787"
    }

    Write-Host "============================================================"
    Write-Host "3/4 Live Dual-Phone Simulation (Node <-> Cloudflare Worker)"
    Write-Host "============================================================"
    & node (Join-Path $RootDir "scripts\simulate_dual_phone.mjs")
    if ($LASTEXITCODE -ne 0) { throw "simulate_dual_phone.mjs failed" }

    Write-Host "============================================================"
    Write-Host "4/4 Android Kotlin Unit/E2E Tests & Debug APK"
    Write-Host "============================================================"
    $hasSdk = (-not [string]::IsNullOrWhiteSpace($env:ANDROID_HOME)) -or
              (-not [string]::IsNullOrWhiteSpace($env:ANDROID_SDK_ROOT)) -or
              (Test-Path (Join-Path $AndroidDir "local.properties"))

    if (-not $hasSdk) {
        Write-Warning "ANDROID_HOME / ANDROID_SDK_ROOT (and android-app/local.properties) not found on this machine. Skipping Android Gradle tests & APK build locally."
    } else {
        Push-Location $AndroidDir
        try {
            & .\gradlew.bat :app:testDebugUnitTest --rerun --no-daemon "-Dnotisync.liveServerUrl=http://127.0.0.1:8787" "-Dnotisync.mockFcmPort=8788"
            if ($LASTEXITCODE -ne 0) { throw "Android live E2E tests failed" }

            & .\gradlew.bat :app:testDebugUnitTest --rerun --no-daemon
            if ($LASTEXITCODE -ne 0) { throw "Android standalone unit tests failed" }

            & .\gradlew.bat assembleDebug --no-daemon
            if ($LASTEXITCODE -ne 0) { throw "Android assembleDebug failed" }
        } finally {
            Pop-Location
        }
    }

    Write-Host "============================================================"
    Write-Host "E2E SIMULATION COMPLETED SUCCESSFULLY!"
    Write-Host "============================================================"
} finally {
    Stop-WranglerTree
}
