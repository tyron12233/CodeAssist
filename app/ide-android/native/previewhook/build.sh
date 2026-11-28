#!/usr/bin/env bash
# Builds libpreviewhook.so (see CMakeLists.txt) and copies it into app/ide-android/src/main/jniLibs, where it is
# committed as a prebuilt like libaapt2.so: the IDE's own Gradle build never needs the NDK.
#
# It checks out LSPlant at a pinned commit (with submodules), adds this folder to that checkout as a Gradle module
# (so LSPlant's prefab dependencies, NDK and CMake versions apply), and runs its Gradle. AGP downloads the NDK and
# CMake it asks for into the Android SDK on first use.
#
#     app/ide-android/native/previewhook/build.sh            # every ABI the app ships
#     ABIS="arm64-v8a" app/ide-android/native/previewhook/build.sh
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../../../.." && pwd)"
LSPLANT_URL=https://github.com/LSPosed/LSPlant.git
LSPLANT_COMMIT=3a240637e621677457c202150100d3ebcab924c6   # 2026-11-25, supports API 21-37
WORK="${PREVIEWHOOK_WORK:-${TMPDIR:-/tmp}/codeassist-previewhook}"
ABIS="${ABIS:-arm64-v8a armeabi-v7a x86 x86_64}"
# LSPlant's Gradle (8.14) does not run on JDK 25 (IntelliJ's JBR, which the IDE build uses): a JDK 17-21.
export JAVA_HOME="${PREVIEWHOOK_JAVA_HOME:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"

LSP="$WORK/LSPlant"
if [ ! -d "$LSP/.git" ]; then
    git clone "$LSPLANT_URL" "$LSP"
fi
git -C "$LSP" fetch --quiet origin
git -C "$LSP" checkout --quiet "$LSPLANT_COMMIT"
git -C "$LSP" submodule update --init --recursive --quiet

MOD="$LSP/previewhook"
mkdir -p "$MOD/src/main/cpp"
cp "$HERE/CMakeLists.txt" "$HERE/previewhook.cpp" "$MOD/src/main/cpp/"
cat > "$MOD/src/main/AndroidManifest.xml" <<'XML'
<manifest />
XML
abi_list=""
for a in $ABIS; do abi_list="$abi_list\"$a\", "; done
cat > "$MOD/build.gradle.kts" <<KTS
plugins { alias(libs.plugins.agp.lib) }

android {
    namespace = "dev.ide.previewhook"
    compileSdk = 35
    ndkVersion = libs.versions.ndk.get()
    buildFeatures { prefab = true; buildConfig = false; androidResources = false }
    defaultConfig {
        minSdk = 26
        ndk { abiFilters += listOf($abi_list) }
        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DANDROID_STL=none",
                    "-DLSPLANT_STANDALONE=ON",
                    "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON",
                    "-DLSPLANT_DIR=\${rootDir.absolutePath}",
                )
            }
        }
    }
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.31.6+" } }
}

dependencies {
    implementation(libs.cxx)
    implementation(libs.dobby)
}
KTS
grep -q '":previewhook"' "$LSP/settings.gradle.kts" || printf '\ninclude(":previewhook")\n' >> "$LSP/settings.gradle.kts"
echo "sdk.dir=$ANDROID_HOME" > "$LSP/local.properties"

(cd "$LSP" && ./gradlew --quiet :previewhook:assembleRelease)

AAR="$MOD/build/outputs/aar/previewhook-release.aar"
for a in $ABIS; do
    dest="$REPO/app/ide-android/src/main/jniLibs/$a"
    mkdir -p "$dest"
    unzip -o -j -q "$AAR" "jni/$a/libpreviewhook.so" -d "$dest"
    echo "built $dest/libpreviewhook.so ($(wc -c < "$dest/libpreviewhook.so") bytes)"
done
