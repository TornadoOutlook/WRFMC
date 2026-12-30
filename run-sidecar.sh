#!/bin/bash
# Starts the weather sidecar. Uses .venv in this folder, or the Python named in ARWEN_PYTHON.
cd "$(dirname "$0")" || exit 1
python="${ARWEN_PYTHON:-$PWD/.venv/bin/python}"
if [ ! -x "$python" ]; then
    echo "No Python at $python. Install ArWen first, see README." >&2
    exit 1
fi
exec "$python" sidecar/sidecar.py "$@"
