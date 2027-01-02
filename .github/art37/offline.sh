#!/bin/bash
# Run only as the hosted runner user inside a fresh, loopback-only network namespace.
set -euo pipefail
umask 077
[[ $EUID != 0 && $(ip -o link | awk '{print $2}') == lo: && -z $(ip route) ]]
[[ -c /dev/kvm && -r /dev/kvm && -w /dev/kvm ]]
export HOME="$RUNNER_TEMP/clean" ANDROID_SDK_ROOT="$ANDROID_HOME"
export ANDROID_USER_HOME="$HOME/.android" ANDROID_AVD_HOME="$HOME/avd" TMPDIR="$HOME/tmp" XDG_RUNTIME_DIR="$HOME/runtime"
mkdir "$HOME"
mkdir -p "$ANDROID_USER_HOME" "$ANDROID_AVD_HOME/probe.avd" "$TMPDIR" "$XDG_RUNTIME_DIR"
timeout 20 emulator -accel-check > "$HOME/accel" 2>&1
grep -E '^KVM .*installed and usable' "$HOME/accel"
img=system-images/android-37.2/google_apis/x86_64
printf 'path=%s\ntarget=android-37.2\n' "$ANDROID_AVD_HOME/probe.avd" > "$ANDROID_AVD_HOME/probe.ini"
printf '%s\n' 'AvdId=probe' 'abi.type=x86_64' 'hw.cpu.arch=x86_64' 'hw.cpu.ncore=2' 'hw.ramSize=2048' 'hw.lcd.width=480' 'hw.lcd.height=800' 'hw.lcd.density=240' 'hw.audioInput=no' 'hw.audioOutput=no' 'hw.camera.back=none' 'hw.camera.front=none' 'disk.dataPartition.size=3G' "image.sysdir.1=$img/" 'tag.id=google_apis' > "$ANDROID_AVD_HOME/probe.avd/config.ini"
timeout 20 adb start-server
emulator @probe -port 5582 -no-window -no-audio -no-boot-anim -no-snapshot -no-metrics -gpu swiftshader -accel on -cores 2 -memory 2048 > "$HOME/boot.txt" 2>&1 &
export EMU_PID=$!
cleanup() {
    kill "$EMU_PID" 2>/dev/null || :
    timeout 12 adb kill-server >/dev/null 2>&1 || :
    wait "$EMU_PID" || :
}
trap cleanup EXIT
python3 -B probe.py
