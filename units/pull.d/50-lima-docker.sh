#!/usr/bin/env bash
# bb-flux-description: Unprivileged Lima Docker VM and lima-docker context
# bb-flux-profiles: workstation
set -euo pipefail

ACTION="${1:-check}"

command -v limactl >/dev/null 2>&1 || exit 2
command -v docker >/dev/null 2>&1 || exit 2

lima_ready() {
  limactl list -q 2>/dev/null | grep -qx 'docker'
}

docker_ctx_ready() {
  docker context ls -q 2>/dev/null | grep -qx 'lima-docker'
}

case "$ACTION" in
  check)
    lima_ready && docker_ctx_ready && exit 0 || exit 1
    ;;
  apply)
    if ! lima_ready; then
      limactl start --name=docker --tty=false template://docker
    fi
    if ! docker_ctx_ready; then
      docker context create lima-docker --docker "host=unix://$HOME/.lima/docker/sock/docker.sock"
      docker context use lima-docker
    fi
    exit 0
    ;;
  prune)
    exit 2
    ;;
  *)
    echo "Usage: $0 {check|apply|prune}" >&2
    exit 3
    ;;
esac
