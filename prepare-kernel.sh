#!/bin/sh
# prepare-kernel.sh ARCHIVE: unpacks Sony's kernel source into ./linux and makes it ready for building modules.
# ARCHIVE is the kernel archive for the NEX-5R / NEX-6 from https://oss.sony.net/Products/Linux/DI/NEX-5R.html
# Needs: gcc, make, perl, arm-none-eabi-gcc.
set -e
archive=$(realpath "$1")
cd "$(dirname "$0")"
[ ! -e linux ] || { echo "./linux exists already"; exit 1; }
tar xzf "$archive" linux
cd linux
# The host tools are built for the computer in use, not for 32-bit x86.
sed -i 's/ -m32//g' Makefile scripts/basic/Makefile scripts/mod/Makefile scripts/kconfig/Makefile scripts/genksyms/Makefile
# This kernel has one header for each compiler version up to 4.
v=$(arm-none-eabi-gcc -dumpversion | cut -d. -f1)
[ -f include/linux/compiler-gcc$v.h ] || cp include/linux/compiler-gcc4.h include/linux/compiler-gcc$v.h
v=$(gcc -dumpversion | cut -d. -f1)
[ -f include/linux/compiler-gcc$v.h ] || cp include/linux/compiler-gcc4.h include/linux/compiler-gcc$v.h
make ARCH=arm CROSS_COMPILE=arm-none-eabi- LOCALVERSION=-alp_nl modules_prepare
