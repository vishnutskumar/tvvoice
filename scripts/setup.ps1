# Cross-CPU Windows setup script for TV Voice Docker host and TV APK installer.
# Works on Windows 10/11 (x64 & ARM64) in PowerShell 5.1+ and PowerShell 7+.
#
# Usage:
#   irm https://raw.githubusercontent.com/vishnutskumar/tvvoice/main/scripts/setup.ps1 | iex
#   $env:TVVOICE_TV_IP="<TV_LAN_IP>"; irm https://raw.githubusercontent.com/vishnutskumar/tvvoice/main/scripts/setup.ps1 | iex
#   .\scripts\setup.ps1 [-TvIp <TV_LAN_IP>] [-Agent <ID>] [-Dir <PATH>] [-Cpu] [-Build] [-SkipTv] [-Ref <REF>]
[CmdletBinding()]
param(
    [string]$TvIp = $env:TVVOICE_TV_IP,
    [string]$Agent = $env:TVVOICE_AGENT,
    [string]$Dir = $env:TVVOICE_DIR,
    [switch]$Cpu,
    [switch]$Build,
    [switch]$SkipTv,
    [string]$Ref = $(if ($env:TVVOICE_REF) { $env:TVVOICE_REF } else { "main" })
)

$ErrorActionPreference = "Stop"

if ($env:TVVOICE_FORCE_CPU -eq "1") { $Cpu = $true }
if ($env:TVVOICE_BUILD -eq "1") { $Build = $true }
if ($env:TVVOICE_SKIP_TV -eq "1") { $SkipTv = $true }

$RepoSlug = if ($env:TVVOICE_REPO) { $env:TVVOICE_REPO } else { "vishnutskumar/tvvoice" }
$Arch = if ($env:PROCESSOR_ARCHITECTURE) { $env:PROCESSOR_ARCHITECTURE } else { "unknown" }
Write-Host "TV Voice setup (Windows / $Arch)"

function Assert-DockerReady {
    if (-not (Get-Command docker -ErrorAction SilentlyContinue)) {
        throw "Docker is not installed. Install Docker Desktop for Windows (https://docs.docker.com/desktop/install/windows-install/) and re-run."
    }
    & docker compose version *> $null
    if ($LASTEXITCODE -ne 0) {
        throw "'docker compose' v2 plugin is required. Update Docker Desktop and re-run."
    }
    & docker info *> $null
    if ($LASTEXITCODE -ne 0) {
        throw "Docker daemon is not running. Start Docker Desktop and re-run."
    }
}

function Test-NvidiaDocker {
    if ($Cpu) { return $false }
    if (-not (Get-Command nvidia-smi -ErrorAction SilentlyContinue)) { return $false }
    & nvidia-smi -L *> $null
    if ($LASTEXITCODE -ne 0) { return $false }
    $info = (& docker info --format '{{json .Runtimes}} {{.DefaultRuntime}} {{.OSType}} {{.OperatingSystem}}' 2>$null) -join " "
    if ($info -match "nvidia" -or $info -match "Docker Desktop" -or $info -match "WSL") {
        return $true
    }
    return $false
}

Assert-DockerReady

if ([string]::IsNullOrWhiteSpace($TvIp) -and (-not $SkipTv) -and [Environment]::UserInteractive -and -not [Console]::IsInputRedirected) {
    Write-Host ""
    Write-Host "Optional: Enable network ADB on your TV and enter its LAN IP to install & pair now"
    $TvIp = (Read-Host "TV LAN IP (or press Enter to skip)").Trim()
}

if ([string]::IsNullOrWhiteSpace($Dir)) {
    if ((Test-Path ".\docker-compose.yml") -and (Test-Path ".\Dockerfile")) {
        $Dir = "."
    } else {
        $Dir = ".\tvvoice"
    }
}

New-Item -ItemType Directory -Force -Path $Dir | Out-Null
Push-Location $Dir
try {
    $RawBase = "https://raw.githubusercontent.com/$RepoSlug/$Ref"
    if (-not (Test-Path ".\Dockerfile")) {
        Write-Host "Downloading Docker Compose files from $RepoSlug@$Ref into $((Get-Location).Path)..."
        Invoke-WebRequest -UseBasicParsing -Uri "$RawBase/docker-compose.yml" -OutFile ".\docker-compose.yml"
        Invoke-WebRequest -UseBasicParsing -Uri "$RawBase/docker-compose.gpu.yml" -OutFile ".\docker-compose.gpu.yml"
    } else {
        Write-Host "Using local TV Voice repository at $((Get-Location).Path)"
    }

    $ComposeArgs = @("compose", "-f", ".\docker-compose.yml")
    if ((Test-Path ".\docker-compose.gpu.yml") -and (Test-NvidiaDocker)) {
        $ComposeArgs += @("-f", ".\docker-compose.gpu.yml")
        Write-Host "TV Voice host: enabling hardware acceleration (nvidia-cuda)"
    } else {
        Write-Host "TV Voice host: no NVIDIA GPU passthrough detected; running in CPU fallback mode"
    }

    if ($Build) {
        if (-not (Test-Path ".\Dockerfile")) {
            throw "-Build requires a full git clone of TV Voice (Dockerfile not found)."
        }
        Write-Host "Building the TV Voice host image..."
        & docker @ComposeArgs build
        if ($LASTEXITCODE -ne 0) { throw "docker compose build failed (exit $LASTEXITCODE)" }
    } else {
        Write-Host "Pulling multi-arch TV Voice host image..."
        & docker @ComposeArgs pull
        if ($LASTEXITCODE -ne 0) { throw "docker compose pull failed (exit $LASTEXITCODE)" }
    }

    # Provision the candidate image without replacing any running host.
    $AgentBootstrap = 'test -f /app/server/agent_setup.py || exit 42; exec python3 /app/server/agent_setup.py setup-agent'
    $AgentArgs = @("--no-deps", "--env", "TVVOICE_AGENT=$Agent", "--entrypoint", "sh", "tvvoice", "-c", $AgentBootstrap, "agent-setup")
    & docker compose run --rm @AgentArgs
    if ($LASTEXITCODE -eq 42) {
        if (-not [string]::IsNullOrWhiteSpace($Agent)) {
            throw "Agent selection requires a newer TV Voice host image. Update it or build from source."
        }
        Write-Host "This host image predates guided agent setup. Sign in under AI & Host on the TV."
    } elseif ($LASTEXITCODE -ne 0) {
        throw "Agent setup failed (exit $LASTEXITCODE). TV Voice did not replace the running host."
    }

    Write-Host "Starting TV Voice host..."
    & docker @ComposeArgs up -d --no-build
    if ($LASTEXITCODE -ne 0) { throw "docker compose up failed (exit $LASTEXITCODE)" }

    if (-not [string]::IsNullOrWhiteSpace($TvIp)) {
        Write-Host "Installing and pairing TV Voice on $TvIp..."
        & docker compose run --rm tvvoice install-apk $TvIp
        if ($LASTEXITCODE -ne 0) { throw "install-apk failed (exit $LASTEXITCODE)" }
        Write-Host ""
        Write-Host "Setup complete! Turn off ADB debugging on your TV when finished."
        Write-Host "Tip: On Android 11-12, run 'docker compose run --rm tvvoice pair $TvIp' for D-pad navigation."
    } else {
        Write-Host ""
        Write-Host "TV Voice host is running in $((Get-Location).Path)."
        Write-Host "Next: Enable network ADB on your TV, then run:"
        Write-Host "  cd `"$((Get-Location).Path)`"; docker compose run --rm tvvoice install-apk <TV_LAN_IP>"
    }
} finally {
    Pop-Location
}
