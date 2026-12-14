#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p build

if [[ -z "${NDK_CC:-}" ]]; then
    NDK_CC="$(find /opt/homebrew/Caskroom/android-ndk "$HOME/Library/Android/sdk/ndk" /usr/local/share/android-ndk -name 'armv7a-linux-androideabi21-clang' 2>/dev/null | head -n 1 || true)"
fi

if [[ -z "${NDK_CC:-}" || ! -x "$NDK_CC" ]]; then
    echo "Error: set NDK_CC to your armv7a-linux-androideabi21-clang (or api17+) binary." >&2
    exit 1
fi

"$NDK_CC" -shared -fPIC -O2 -Wall -Wextra \
    -Wl,--hash-style=sysv \
    -o build/libcp_p2.so hook.c -ldl

ls -lh build/libcp_p2.so
