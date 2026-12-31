# NEX-Webcam

> [!IMPORTANT]
> This is an unofficial app, not checked or approved by Sony. Installing such apps can, in the worst case, leave a camera
> unusable. This one was developed and tested on a single NEX-6 with firmware 1.03, without lasting problems. It comes
> without any warranty, and installing it is at your own risk.

An app that turns the Sony NEX-6 (firmware 1.03) into a standard USB webcam (UVC, MJPEG or H.264). The computer chooses among what is offered:

| Camera's PAL/NTSC setting | 1920x1080 | 1280x720 |
|---|---|---|
| NTSC | 30 | 30 |
| PAL | 25 | 50 (default) or 25 |

The sizes above are MJPEG: single pictures, works with every program. "Video format" in the settings list adds H.264 from
the camera's movie encoder, 1920x1080 at 60 (NTSC) or 50 (PAL). Then H.264 is the first choice for the computer and MJPEG
the second. H.264 needs a program that takes it from a webcam, shows a little less fine detail (the camera gives its
encoder 1440x920 at these rates) and arrives about 65 ms later. Changing the row makes the webcam disappear for a moment.

"Offered to the computer" in the settings list changes the camera's own PAL/NTSC setting (press twice, then switch the
camera off and on, it is only read at start). With NTSC the camera may show "Running on NTSC." at start, and a card
formatted with PAL has to be formatted again before the camera records on it.
The picture is the camera's own movie picture, not the preview. The recorder is never started, so no movie
file is made. The computer needs no extra software.

Use: open the app (or choose "Webcam" as the USB setting, see below) and plug in the cable.

## Status

Works with Windows (no driver needed), there also in Microsoft Teams with MJPEG, and with a Raspberry Pi 5 (Linux).
Only firmware 1.03 of the NEX-6 is supported. The driver's changes and the menu entry
check for it and do nothing otherwise, the rest of the app has not been tried on other models or versions.

The app changes Sony's software in the camera's RAM only. Apart from the app itself and its settings, two of the
camera's own stored settings can change: the USB setting and PAL/NTSC, both only on request.

## Install

The app is installed like any other for these cameras, with [Sony-PMCA-RE](https://github.com/ma1co/Sony-PMCA-RE):
`pmca-console.py install -f Webcam.apk`. The file is on the [releases page](../../releases), or see Build below.
For an update, first set the camera's USB setting back to Mass Storage (settings list, Troubleshooting) and switch the
camera off and on.

## On the camera

- Overview: focus, area, face detection, zoom, style, effect, white balance, shutter, aperture, exposure compensation, ISO,
  picture size and rate. Orange = set by hand. On HDMI the text goes away after 8 seconds, any key brings it back.
- CENTRE or MENU: settings list. UP/DOWN pick, LEFT/RIGHT change, MENU back. Settings are kept
  (`/data/local/tmp/webcam.settings`, written once, 4 s after the last change).
- Shutter button halfway: focus once. A full press and the movie button do nothing.
- Troubleshooting (last but one in the list): restart, preview instead of the movie picture, USB setting back to Mass Storage, status.
- PLAY or "Leave the webcam": back to playback. Plug the cable in again to return. If it goes in within a second after
  leaving, the camera misses it: plug in once more.

## Controls on the computer

| UVC control | Camera |
|---|---|
| brightness | exposure compensation, 1/3 stops |
| gain | ISO, 0 = automatic, 1 = 100 ... 9 = 25600 |
| backlight compensation | highest automatic ISO, 0 = no limit, else like gain |
| exposure mode, exposure time, iris | automatic / shutter / aperture / manual |
| white balance auto, temperature | the same |
| contrast, saturation, sharpness | the same, 3 = neutral |
| hue | creative style 0 to 5 (`Settings.STYLES`) |
| gamma | picture effect 0 to 8 (`Settings.EFFECTS`), only those that work in the movie picture |
| focus auto | continuous / hold |
| focus absolute | any change focuses once. There is no focus distance: Sony's function for it hangs |
| zoom | digital zoom 1.0 to 4.0 |
| pan | focus area: left = multi, right = the other choice |
| tilt | face detection off / on |

Metering is only on the camera. Changes on the camera are reported to the computer and the other way round.

After leaving the app Sony's own USB mode comes back by itself (when the app was opened by hand).

## Third choice in the camera's USB setting

With the app installed, Setup > USB Connection has a fourth entry, "Webcam". With it selected,
plugging in the cable opens this app, and so does switching the camera on with the cable already in (webcam on USB about
20 seconds after power-on, about 5 seconds after plugging in later). The choice is stored in Sony's own setting (value 4).

How: `BootReceiver.java` runs at every start of the camera and starts `assets/usbmode.sh` as root. In RAM only it
- lays a copy of Sony's menu file with the longer list over the original (`menu.txt`: the new values, and
  which lines are copied from the camera's own file)
- changes the name of Sony's unused text "PC Remote" to "Webcam" in the loaded language file. After choosing another
  menu language the entry has Sony's old name until the camera is switched off and on
- adds the app to a copy of the list Sony's app starter uses
- changes the three places in Sony's program that read the setting (`usbmode.txt`, `poke.ko`, source in
  `app/jni/usbmode.S`)
- then `replug.sh` tells Sony's program once "cable out, cable in" if the cable was already there (`replug.ko`)
Sony's files are not changed. It does nothing on another firmware (checksum), and after two starts that did not finish
it stays off until the app is opened by hand.

Before removing the app, choose Mass Storage again: without the app the camera ignores the USB cable while "Webcam" is stored.
After leaving the app with the cable in there is no USB until the cable is plugged in again.

From the computer: setting white balance to manual 9100 K, contrast 0, saturation 6 and sharpness 0 together makes the app
store Mass Storage again, used from the next start on. Meant for installing updates.

## How it works

What happens on start (`Setup.java`, `assets/setup.sh`), all in RAM, gone after a restart of the camera:
- a command is run as root through Sony's start service, the same way OpenMemories: Tweak does it (`jni/root.c`)
- `usbg_uvc.ko` also changes five function pointers of Sony's JPEG sequence (`direct.c`, only when all five are the known
  ones): it asks for the next picture while the current one is being packed, and copies the finished JPEG straight into
  the USB buffers. Without that 1080p stops at 25 and every picture costs the app 21 ms.
- `previewmem.ko` changes three picture buffer sizes, needed for 1920x1080
- Sony's USB core never sends the interface association that Windows needs to see one webcam, so `usbg_uvc.ko` adds it to
  the core's answer while the webcam is connected
- `usbg_uvc.ko` is the USB webcam driver; the app writes each picture to `/uvcdev`, the driver sends it as one USB transfer
- `Movie.java` sends the camera control the same messages Sony's own movie mode uses, up to but without the recorder
- With H.264, `Encoder.java` sends the movie encoder the messages of a recording start, without a recorder. The encoder
  writes to a part of memory Sony's software leaves unused, and `h264.c` in the driver hands its pictures to USB. If the
  computer is too slow it goes on with the next key picture (every half second).

Normal settings: shutter 1/50 s, automatic ISO, 16:9. Automatic power off is held back while the app is open. An aperture
set by hand also keeps 1/50 s, so the picture rate does not drop.

`Settings.java` is the list of settings, `WebCamera.java` does all camera calls on one thread, `Overlay.java` draws,
`MainActivity.java` has the pages and keys.

Lessons:
- The encoder's sound has to run too, although it is thrown away: without it the encoder never confirms the stop, and the
  JPEG unit stays nine times slower until the camera is switched off.
- Closing the camera and opening it again at once makes `startPreview` fail, and trying again and again locks up the whole camera
  until the battery is out. So the app restarts without closing, and tries to open three times at most.
- Redrawing the text all the time cost 1.7 pictures/s at 1080p. `Overlay.refresh()` draws only what changed.

JPEG size: about 180 KB (target 60000, ratio 20). Much larger pictures make the encoder run twice, which halves the rate.
Scaling takes 11 ms and packing 17 ms per 1080p picture on one unit, so about 29 to 30 a second is the end with JPEG.
At 720p50 pictures above about 80 KB (noise, effect "Retro") drop to 43 or 44 a second.

Tried and taken out, both crash the camera: two scaling/packing jobs at the same time, and copying the picture after
the next job has started. With NTSC the HDMI output was black on one capture box, with PAL it works.

Measured with a Raspberry Pi 5 and builds from before version 1.0: 9000 pictures each at 1080p (29.97 a second) and 720p50 (50.0), none
late; 1080p25 1500 pictures. H.264: 126000 pictures at 1080p60 (35 minutes, 59.94 a second), all decoded, none broken,
longest gap 39 ms; 1080p50 1500 pictures at 50.0. The menu row, the cable pulled and plugged in, and leaving the app
while H.264 runs work. Not tested: face detection with a real face, the camera's dials.

## Build

1. Install `arm-none-eabi-gcc` (14.2 was used), gcc, make, perl, a JDK, and `aapt`, `zipalign`, `apksigner`.
2. Get `android.jar` (API 23) and `r8.jar`, and point `ANDROID_JAR` and `R8_JAR` to them. Set `JAVA_HOME`.
3. Download the kernel source for the NEX-5R / NEX-6 from [Sony](https://oss.sony.net/Products/Linux/DI/NEX-5R.html).
4. `./prepare-kernel.sh ARCHIVE` once, then `./build.sh`. The result is `build/Webcam.apk`.

The first build makes a signing key, `debug.keystore`. Updates only install if they are signed with the same key,
so keep it (it is not in the repository).

GitHub builds the app as well (`.github/workflows/apk.yml`). A tag with the app's version, like `v1.0`, makes a release
with the APK. That needs the signing key as the repository secret `KEYSTORE_BASE64`: the output of
`base64 debug.keystore`.

`TEST_ACCESS=1 ./build.sh` builds a test version whose driver lets the computer run root commands on the camera over
USB. Never pass that one on.

| Folder | Content |
|---|---|
| `app/src`, `app/test` | the app and its tests |
| `app/stubs` | empty stand-ins for Sony's classes, only for compiling |
| `app/jni` | runs a command as root, sends messages to the camera's own software |
| `app/assets` | scripts that run on the camera, and the changes for the USB menu |
| `kernel/usbg_uvc` | the USB webcam driver |
| `kernel/previewmem`, `poke`, `replug` | small helpers: larger picture buffers, changes in a running program, cable out and in |

## Credits

The way to run a command as root comes from [OpenMemories](https://github.com/ma1co/OpenMemories-Platform) by ma1co (MIT
licence). The code was written with Claude Code.

## Licence

- Everything outside `kernel/`: [PolyForm Noncommercial 1.0.0](LICENSE.md). Free to use, change and share for any
  noncommercial purpose.
- `kernel/`: [GPL version 2](kernel/COPYING), like the Linux kernel these modules are built for and loaded into.

The repository contains no files or code from Sony's software. The app checks the places it changes by checksum and
takes everything else it needs from the camera it runs on.

Not affiliated with Sony.
