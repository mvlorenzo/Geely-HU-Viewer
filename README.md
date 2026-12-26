# HU Viewer

Shows the Android 4.3 head unit live on the PC and lets the mouse touch it. Nothing is installed
on the head unit and it needs no root.

1. Connect the head unit with adb (`adb devices` must list it).
2. Double-click `Head unit.cmd`, or run `python window.py`.

- **Back** opens the CoolPlay menu during CarPlay and Android Auto. **Home** is the car's own home.
- **Save picture** saves what is shown, at full size.
- The corner shows pictures per second and how far the picture is behind the car.
- Closing the window stops the helper on the head unit too.

Touches are real: do not use it while someone is driving.

`src/HeadUnitMirror.java` runs on the head unit through `app_process`; `window.py` rebuilds it when
it changes (JDK and Android SDK needed). The 4.3 emulator cannot encode its screen, so it gets
half-size screenshots instead.

`capture-test/` is the first measurement tool: picture rate, delay and load of H.264 against
screenshots (`python capture-test/capture_test.py -s SERIAL h264 --tick 30`).
