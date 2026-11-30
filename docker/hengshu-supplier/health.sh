#!/usr/bin/env bash
set -eu
exec curl -fsS --max-time 10 http://127.0.0.1:28084/health >/dev/null
