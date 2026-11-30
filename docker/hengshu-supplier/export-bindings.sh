#!/usr/bin/env bash
set -eu
if [[ -t 1 ]]; then
    echo "Redirect bindings to a private file with umask 077." >&2
    exit 1
fi
exec gosu supplier java -cp '/app/classes:/app/libs/*' com.hengshucredit.rule.supplier.Main export "${1:-demo}"
