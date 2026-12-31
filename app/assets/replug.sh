#!/bin/sh
# replug.sh OTG_CORE_NOTIFY (kernel address): the camera was switched on with the cable already in.
# Sony's software looks at the cable before usbmode.sh is done. If "Webcam" (4) is the saved choice,
# tell it once more: cable out, cable in. Nothing happens for the other choices or without a cable.
D=/android/data/data/io.github.fl0eb.nexwebcam/files
exec </dev/null >$D/replug.log 2>&1
export PATH=$PATH:/usr/bin:/android/system/bin
[ -d /android/usbmode/sp ] || { echo "no third mode, nothing done"; exit; }
( n=0
  while [ $n -lt 2 ]; do
    set -- "$1" $(cat /proc/usb_otg)   # mode (2 = port idle), connector, power (01 = cable in), speed
    cat /proc/uptime; echo "port $2 $3 $4"
    [ "$2 $4" = "02 01" ] && bk.elf r 0107001f | busybox grep -q '^04' || break
    insmod $D/replug.ko notify=0x$1 2>/dev/null
    busybox dmesg | busybox grep replug: | busybox tail -n 1
    n=$((n + 1)); i=0
    while [ $i -lt 15 ]; do sleep 1; busybox grep -q '^usbg_uvc ' /proc/modules && break 2; i=$((i + 1)); done
  done
  cat /proc/uptime; echo "end after $n"; sync ) &
