#!/bin/sh
# setup.sh GADGETCORE_IOCTL OTGCORE_IOCTL (kernel addresses)
# Runs as root on the camera side, started by the app. Everything here is in RAM only:
# a restart of the camera removes it.
D=/android/data/data/io.github.fl0eb.nexwebcam/files
exec </dev/null >$D/setup.log 2>&1
export PATH=$PATH:/usr/bin
R=ok
gc=$1
otg=$2
cat /proc/uptime
grep -q '^previewmem ' /proc/modules || {
  grep '^dmm ' /proc/modules >$D/setup.tmp
  read n len u by s base x <$D/setup.tmp
  insmod $D/previewmem.ko base=$base len=$len || R="no larger pictures"
}
echo "gadgetcore $gc otgcore $otg"
# PAL (50 Hz) or NTSC (60 Hz), as it was when the camera started: a change only counts from the next start.
H=/android/webcam.hz
[ -f $H ] || {
  bk.elf r 010704fd >$D/setup.tmp
  hz=50; grep -q '^01' $D/setup.tmp && hz=60
  echo $hz >$H; chmod 644 $H
}
read hz <$H; echo "$hz Hz"
rmmod usbg_uvc 2>/dev/null
if grep -q '^usbg_uvc ' /proc/modules; then
  echo "driver in use, kept"
elif [ -n "$gc" ] && [ -n "$otg" ]; then
  insmod $D/usbg_uvc.ko gc_ioctl=0x$gc otg_ioctl=0x$otg hz=$hz || R="USB driver failed"
else
  R="unknown firmware"
fi
grep ' usbg_uvc$' /proc/devices >$D/setup.tmp && {
  read major x <$D/setup.tmp
  rm -f /android/uvcdev
  mknod /android/uvcdev c $major 0
  chmod 666 /android/uvcdev
}
cat /proc/uptime
echo "$R"
echo "$R" >$D/setup.new
chmod 666 $D/setup.new
mv $D/setup.new $D/setup.done
