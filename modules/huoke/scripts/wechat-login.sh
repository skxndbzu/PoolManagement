#!/bin/bash
# Runs inside the agent-wechat container. Only the QR image and fixed flags are shared.
set -eu
cd /run/wx-login
wx serve &
daemon=$!
trap 'kill "$daemon" 2>/dev/null || true' EXIT
while kill -0 "$daemon" 2>/dev/null; do
    if [[ -f request ]]; then
        rm -f request login*.png failed
        if ! wx --json auth login --strategy qr --qr-output /run/wx-login/login.png --timeout 300 >/dev/null 2>&1; then
            touch failed
        fi
        rm -f login*.png request
    fi
    sleep 2
done
exit 1
