#!/bin/sh
# build.sh OUTDIR : builds libwebcamsetup.so with the bare-metal ARM compiler (no Android NDK needed)
set -e
cd "$(dirname "$0")"
mkdir -p "$1/stub" "$1/lib/armeabi"
F="-marm -march=armv5te -mfloat-abi=soft -fPIC -O2 -Wall -nostdlib -shared -Wl,--hash-style=sysv -Wl,-z,max-page-size=4096"
arm-none-eabi-gcc $F -Wl,-soname,libosal_uipc.so osal_uipc_stub.c -o "$1/stub/libosal_uipc.so"
arm-none-eabi-gcc $F -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" -Wl,-soname,libwebcamsetup.so root.c -L"$1/stub" -losal_uipc -o "$1/lib/armeabi/libwebcamsetup.so"
arm-none-eabi-strip --strip-unneeded "$1/lib/armeabi/libwebcamsetup.so"
