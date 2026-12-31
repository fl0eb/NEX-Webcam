#!/bin/sh
# usbmode.sh: adds a fourth choice "Webcam" (value 4) to the camera's USB Connection setting that opens this app.
# Runs as root on the camera side at every start of the camera, started by the app.
# RAM only: Sony's files stay as they are, without the app the choice is gone.
D=${D:-/android/data/data/io.github.fl0eb.nexwebcam/files}
SP=/android/data/data/com.sony.scalar.dlsys.scalaralauncher/shared_prefs
M=/usr/lib/viewUnified4.so
W=/android/usbmode
T=/android/data/local/tmp/nexwebcam.try   # survives a power cut, the app's own folder does not
exec </dev/null >$D/usbmode.log 2>&1
export PATH=$PATH:/usr/bin:/android/system/bin
cat /proc/uptime
[ -d $W ] && { echo "already done"; exit; }

# Safety stop: two starts in a row that did not reach the end of this script, and it does nothing until the app is opened.
n=0; [ -f $T ] && read n <$T
[ "$n" -ge 2 ] && { echo "skipped, the last starts did not finish"; exit; }
echo $((n + 1)) >$T; chmod 666 $T; sync

set -- $(ps | busybox grep im.elf | busybox grep -v grep); IM=$1
b=$(busybox grep libObj.so /proc/$IM/maps | busybox head -n 1 | busybox cut -d- -f1)
{ read sum sum2; set -- $(busybox md5sum $M); } <$D/menu.txt
[ -n "$b" ] && [ "$sum" = "$1" ] || { echo "unknown firmware, nothing changed"; rm $T; exit; }
mkdir $W $W/sp

# The menu: a copy of Sony's menu file with a longer list is laid over the original.
# The app changes the bytes listed in menu.txt (Setup.patchMenu), the camera's own tools cannot do that.
# The same goes for the name of the choice in the text file of the camera's language, which is in memory already.
L=$(busybox ls -l /proc/$IM/fd | busybox grep '/string_[a-z]*\.uxc$' | busybox head -n 1); L=${L##*/}
[ -n "$L" ] && busybox cp /usr/share/app/$L $W/text.uxc && chmod 666 $W/text.uxc
busybox cp $M $W/menu.so; chmod 666 $W/menu.so; chmod 777 $W; mv $W/menu.so $W/menu.todo
i=0; while [ ! -f $W/menu.so ] && [ $i -lt 50 ]; do usleep 100000; i=$((i + 1)); done; echo "menu after $i"
chmod 755 $W
chmod 755 $W/menu.so
set -- $(busybox md5sum $W/menu.so)
[ "$sum2" = "$1" ] && busybox mount -o bind $W/menu.so $M || echo "no new menu"

t=$(busybox grep " 00000000 .*/$L" /proc/$IM/maps | busybox head -n 1 | busybox cut -d- -f1)
[ -n "$L" ] && [ -n "$t" ] && [ -f $W/text.new ] && while read a old new; do insmod $D/poke.ko pid=$IM addr=$((0x$t + $a)) old=$old new=$new 2>/dev/null; done <$W/text.new
rm $W/text.*

# Sony's app starter looks the app up under this name. A copy of its settings folder is laid over the real one.
busybox cp $SP/* $W/sp/
{ echo "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>"; echo "<map>"
  [ -f $SP/customkey.xml ] && busybox grep '<string ' $SP/customkey.xml
  echo '<string name="custom_key_USB">io.github.fl0eb.nexwebcam/io.github.fl0eb.nexwebcam.MainActivity</string>'
  echo "</map>"; } >$W/customkey.new
busybox cp $W/customkey.new $W/sp/customkey.xml
chmod 777 $W/sp; chmod 666 $W/sp/*
busybox mount -o bind $W/sp $SP || echo "no entry for the app starter"

# The three places that read the setting.
while read a old new; do insmod $D/poke.ko pid=$IM addr=$((0x$b + $a)) old=$old new=$new 2>/dev/null; done <$D/usbmode.txt
busybox dmesg | busybox grep poke: | busybox tail -n 7
cat /proc/uptime
( sleep 15; [ -d /proc/$IM ] && rm -f $T; sync; echo "end" ) &   # in the background, the next root command waits for this script
