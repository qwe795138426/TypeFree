#!/bin/bash
# Google stable channel-0 archives, exact URLs, sizes and repository checksums.
# Use only a prelicensed runner; no license prompt, update, retry or package substitution.
set -euo pipefail
umask 077
[[ -s $ANDROID_HOME/licenses/android-sdk-license && -c /dev/kvm ]]
[[ $(df -B1 --output=avail "$RUNNER_TEMP" | tail -1) -ge 13421772800 ]]
export JAVA_HOME="$JAVA_HOME_17_X64"
bt="$ANDROID_HOME/build-tools/37.0.0"
jar="$ANDROID_HOME/platforms/android-36/android.jar"
mkdir "$RUNNER_TEMP/dex" "$RUNNER_TEMP/sdk"
"$JAVA_HOME/bin/javac" -proc:none --release 11 -classpath "$jar" -d "$RUNNER_TEMP" Probe.java
"$bt/d8" --min-api 28 --lib "$jar" --output "$RUNNER_TEMP/dex" "$RUNNER_TEMP/Probe.class"
sha256sum Probe.java "$RUNNER_TEMP/dex/classes.dex"
cd "$RUNNER_TEMP/sdk"
ln -s "$ANDROID_HOME/platform-tools" platform-tools
archive() {
    curl -q --proto '=https' --proto-redir '=https' --fail --silent --show-error --location --max-time 420 \
        "https://dl.google.com/android/repository/$1" -o download.zip
    [[ $(stat -c %s download.zip) == "$2" ]]
    printf '%s  download.zip\n' "$3" | sha1sum --check --strict
    sha256sum download.zip
    unzip -q download.zip -d "$4"
    rm -- download.zip
}
archive emulator-linux_x64-16970787.zip 350068887 5f7314368fc6c05c937f6991bb4106214dc389e7 .
img=system-images/android-37.2/google_apis
mkdir -p "$img"
archive sys-img/google_apis/x86_64-37.2_r08.zip 2509408975 3bb0633af633263a067acfcb31ddc957bdea7656 "$img"
grep -Fx 'Pkg.Revision=37.3.10' emulator/source.properties
for prop in 'Pkg.Revision=8' 'AndroidVersion.ApiLevel=37.2' 'SystemImage.Abi=x86_64' 'SystemImage.TagId=google_apis'; do
    grep -Fx "$prop" "$img/x86_64/source.properties"
done
