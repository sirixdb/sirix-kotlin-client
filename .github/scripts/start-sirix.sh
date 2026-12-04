#!/usr/bin/env bash
# Starts a SirixDB server for the integration suite and waits until it answers.
#
# `auth.mode=none` is the mode docs/QUICKSTART.md advertises for local use and
# the one the suite's anonymous connection targets; it needs no Keycloak, so a
# CI run stays a single container.
set -euo pipefail

image="${1:?usage: start-sirix.sh <image>}"
port="${2:-9443}"
name="${3:-sirix}"
deadline=$((SECONDS + 180))

docker rm -f "$name" >/dev/null 2>&1 || true
docker run -d --name "$name" \
    -e SIRIX_AUTH_MODE=none \
    -e SIRIX_XMX=1g \
    -p "$port:9443" \
    "$image"

echo "Waiting for SirixDB on port $port ..."
until curl -fsS "http://localhost:$port/health" >/dev/null 2>&1; do
    if ! docker ps --filter "name=^${name}$" --filter status=running --quiet | grep -q .; then
        echo "The SirixDB container exited before becoming healthy:" >&2
        docker logs "$name" >&2 || true
        exit 1
    fi
    if (( SECONDS > deadline )); then
        echo "SirixDB did not become healthy within the deadline:" >&2
        docker logs "$name" >&2 || true
        exit 1
    fi
    sleep 2
done

echo "SirixDB is up: $(curl -fsS "http://localhost:$port/health")"
docker inspect --format 'image: {{.Config.Image}}' "$name"
