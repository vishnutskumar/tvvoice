#!/usr/bin/env sh
# Cross-platform one-line setup for TV Voice Docker host and TV APK installer.
# Works across macOS (Apple Silicon / Intel), Linux (x86_64 / arm64 / Raspberry Pi),
# Windows WSL2, and Git Bash using POSIX sh with zero Python/jq host dependencies.
#
# Usage:
#   curl -fsSL https://raw.githubusercontent.com/vishnutskumar/tvvoice/main/scripts/setup.sh | sh
#   curl -fsSL https://raw.githubusercontent.com/vishnutskumar/tvvoice/main/scripts/setup.sh | sh -s -- --tv <TV_LAN_IP>
#   ./scripts/setup.sh [--tv <TV_LAN_IP>] [--agent <ID>] [--dir <PATH>] [--cpu] [--build] [--skip-tv] [--ref <REF>]
set -eu

REPO_SLUG="${TVVOICE_REPO:-vishnutskumar/tvvoice}"
REPO_REF="${TVVOICE_REF:-main}"
INSTALL_DIR="${TVVOICE_DIR:-}"
TV_IP="${TVVOICE_TV_IP:-}"
AGENT="${TVVOICE_AGENT:-}"
FORCE_CPU="${TVVOICE_FORCE_CPU:-0}"
BUILD_LOCAL="${TVVOICE_BUILD:-0}"
SKIP_TV="${TVVOICE_SKIP_TV:-0}"

usage() {
    cat <<'EOF'
TV Voice cross-platform Docker host & TV setup

Usage:
  setup.sh [options] [TV_LAN_IP]

Options:
  --tv <IP>      Install/verify the TV Voice APK and pair the TV at <IP>
  --agent <ID>   Install and sign in to this agent (default: current agent, or Codex on a new host)
  --dir <PATH>   Directory for Docker Compose files (default: ./tvvoice, or . inside a repo checkout)
  --cpu          Force CPU-only mode (skip GPU/NPU auto-detection)
  --build        Build the host image from source instead of pulling prebuilt GHCR image
  --skip-tv      Start the host only and skip the interactive TV IP prompt
  --ref <REF>    Git branch or tag to download compose files from (default: main)
  -h, --help     Show this help message

Environment variables:
  TVVOICE_TV_IP, TVVOICE_AGENT, TVVOICE_DIR, TVVOICE_FORCE_CPU=1, TVVOICE_SKIP_TV=1, TVVOICE_REF
EOF
}

while [ "$#" -gt 0 ]; do
    case "$1" in
        --tv)
            [ "$#" -ge 2 ] || { echo "Error: --tv requires an IP address" >&2; exit 2; }
            TV_IP="$2"
            shift 2
            ;;
        --tv=*)
            TV_IP="${1#*=}"
            shift
            ;;
        --agent)
            [ "$#" -ge 2 ] && [ -n "$2" ] || { echo "Error: --agent requires an agent ID" >&2; exit 2; }
            AGENT="$2"
            shift 2
            ;;
        --agent=*)
            AGENT="${1#*=}"
            [ -n "$AGENT" ] || { echo "Error: --agent requires an agent ID" >&2; exit 2; }
            shift
            ;;
        --dir)
            [ "$#" -ge 2 ] || { echo "Error: --dir requires a path" >&2; exit 2; }
            INSTALL_DIR="$2"
            shift 2
            ;;
        --dir=*)
            INSTALL_DIR="${1#*=}"
            shift
            ;;
        --cpu)
            FORCE_CPU=1
            shift
            ;;
        --build)
            BUILD_LOCAL=1
            shift
            ;;
        --skip-tv)
            SKIP_TV=1
            shift
            ;;
        --ref)
            [ "$#" -ge 2 ] || { echo "Error: --ref requires a branch or tag" >&2; exit 2; }
            REPO_REF="$2"
            shift 2
            ;;
        --ref=*)
            REPO_REF="${1#*=}"
            shift
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        -*)
            echo "Error: unknown option: $1" >&2
            usage >&2
            exit 2
            ;;
        *)
            if [ -z "$TV_IP" ]; then
                TV_IP="$1"
                shift
            else
                echo "Error: unexpected argument: $1" >&2
                usage >&2
                exit 2
            fi
            ;;
    esac
done

OS_NAME="$(uname -s 2>/dev/null || echo unknown)"
CPU_ARCH="$(uname -m 2>/dev/null || echo unknown)"
echo "TV Voice setup (${OS_NAME} / ${CPU_ARCH})"

download_file() {
    url="$1"
    dest="$2"
    if command -v curl >/dev/null 2>&1; then
        curl -fsSL "$url" -o "$dest"
    elif command -v wget >/dev/null 2>&1; then
        wget -qO "$dest" "$url"
    else
        echo "Error: curl or wget is required to download TV Voice files." >&2
        exit 1
    fi
}

check_docker() {
    if ! command -v docker >/dev/null 2>&1; then
        echo "Error: Docker is not installed." >&2
        case "$OS_NAME" in
            Darwin)
                echo "Install Docker Desktop (or OrbStack / Colima) for macOS, then re-run this script." >&2
                ;;
            Linux)
                echo "Install Docker Engine + Compose plugin (https://docs.docker.com/engine/install/), then re-run." >&2
                ;;
            *)
                echo "Install Docker Desktop (https://docs.docker.com/get-docker/), then re-run." >&2
                ;;
        esac
        exit 1
    fi

    if ! docker compose version >/dev/null 2>&1; then
        echo "Error: 'docker compose' v2 plugin is required." >&2
        echo "Install docker-compose-plugin or update Docker Desktop, then re-run." >&2
        exit 1
    fi

    if ! docker info >/dev/null 2>&1; then
        echo "Error: Docker daemon is not running or current user lacks permission." >&2
        echo "Start Docker (or add your user to the 'docker' group on Linux) and re-run." >&2
        exit 1
    fi
}

check_docker

if [ -z "$TV_IP" ] && [ "$SKIP_TV" != "1" ] && ( : </dev/tty ) 2>/dev/null; then
    printf '\nOptional: Enable network ADB on your TV and enter its LAN IP to install & pair now\n'
    printf 'TV LAN IP (or press Enter to skip): '
    IFS= read -r TV_IP < /dev/tty || TV_IP=""
fi

# Reuse the current checkout when invoked inside a cloned repository.
if [ -z "$INSTALL_DIR" ]; then
    if [ -f "./docker-compose.yml" ] && [ -f "./scripts/start-host.sh" ]; then
        INSTALL_DIR="."
    else
        INSTALL_DIR="./tvvoice"
    fi
fi

mkdir -p "$INSTALL_DIR/scripts"
cd "$INSTALL_DIR"

RAW_BASE="https://raw.githubusercontent.com/${REPO_SLUG}/${REPO_REF}"
if [ ! -f "./Dockerfile" ]; then
    echo "Downloading Docker Compose files from ${REPO_SLUG}@${REPO_REF} into $(pwd)..."
    download_file "${RAW_BASE}/docker-compose.yml" "./docker-compose.yml"
    download_file "${RAW_BASE}/docker-compose.gpu.yml" "./docker-compose.gpu.yml"
    download_file "${RAW_BASE}/scripts/start-host.sh" "./scripts/start-host.sh"
    chmod +x "./scripts/start-host.sh"
else
    echo "Using local TV Voice repository at $(pwd)"
    [ -f "./scripts/start-host.sh" ] && chmod +x "./scripts/start-host.sh"
fi

run_host_compose() {
    if [ -f "./scripts/start-host.sh" ] && command -v bash >/dev/null 2>&1; then
        TVVOICE_FORCE_CPU="$FORCE_CPU" bash ./scripts/start-host.sh "$@"
        return $?
    fi
    # Pure-POSIX fallback when bash is not installed (e.g., minimal Alpine/BusyBox hosts)
    if [ "$FORCE_CPU" != "1" ] && [ -f "./docker-compose.gpu.yml" ] && command -v nvidia-smi >/dev/null 2>&1 && nvidia-smi -L >/dev/null 2>&1; then
        docker compose -f ./docker-compose.yml -f ./docker-compose.gpu.yml "$@"
    else
        docker compose -f ./docker-compose.yml "$@"
    fi
}

if [ "$BUILD_LOCAL" = "1" ]; then
    if [ ! -f "./Dockerfile" ]; then
        echo "Error: --build requires a full git clone of TV Voice (Dockerfile not found)." >&2
        exit 1
    fi
    echo "Building the TV Voice host image..."
    run_host_compose build
else
    echo "Pulling multi-arch TV Voice host image..."
    run_host_compose pull
fi

# Probe and provision using the candidate image. Leave a running host in place during sign-in.
set -- --no-deps --env "TVVOICE_AGENT=$AGENT" --entrypoint sh tvvoice -c '
    test -f /app/server/agent_setup.py || exit 42
    exec python3 /app/server/agent_setup.py setup-agent
' agent-setup
agent_status=0
if ( : </dev/tty ) 2>/dev/null; then
    docker compose run --rm "$@" </dev/tty || agent_status=$?
else
    docker compose run --rm -T "$@" || agent_status=$?
fi
case "$agent_status" in
    0) ;;
    42)
        if [ -n "$AGENT" ]; then
            echo "Agent selection requires a newer TV Voice host image. Update it or build from source." >&2
            exit 1
        fi
        echo "This host image predates guided agent setup. Sign in under AI & Host on the TV."
        ;;
    *)
        echo "Agent setup failed. TV Voice did not replace the running host." >&2
        exit "$agent_status"
        ;;
esac

echo "Starting TV Voice host..."
run_host_compose up -d --no-build

if [ -n "$TV_IP" ]; then
    echo "Installing and pairing TV Voice on ${TV_IP}..."
    docker compose run --rm tvvoice install-apk "$TV_IP"
    echo ""
    echo "Setup complete! Turn off ADB debugging on your TV when finished."
    echo "Tip: On Android 11-12, run 'docker compose run --rm tvvoice pair ${TV_IP}' for D-pad navigation."
else
    echo ""
    echo "TV Voice host is running in $(pwd)."
    echo "Next: Enable network ADB on your TV, then run:"
    echo "  cd \"$(pwd)\" && docker compose run --rm tvvoice install-apk <TV_LAN_IP>"
fi
