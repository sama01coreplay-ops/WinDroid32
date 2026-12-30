#!/usr/bin/env bash
# One-time toolchain setup for GitHub Codespaces (see .devcontainer/devcontainer.json).
# Mirrors .github/workflows/apk.yml: Temurin/sdkmanager JDK 21, Android SDK 36,
# NDK 28.2.13676358, Rust (minimal) with Android targets. Idempotent.
set -euo pipefail

export DEBIAN_FRONTEND=noninteractive
if command -v sudo >/dev/null; then SUDO=sudo; else SUDO=""; fi
$SUDO apt-get update -qq
$SUDO apt-get install -yq ninja-build jq unzip curl python3 python3-pip || true
# hivex (offline registry hive patching, M1): best effort, checked again in M1
$SUDO apt-get install -yq hivex python3-hivex libhivex-dev || echo "[setup] hivex packages unavailable, continuing"

# --- JDK 21 (Gradle 9/AGP of this repo; codespace default may be newer) ---
JAVA21=""
for d in "$HOME"/.sdkman/candidates/java/21* /usr/local/sdkman/candidates/java/21* "$HOME"/.local/jdk21; do
  [ -d "$d" ] && JAVA21="$d" && break
done
if [ -z "$JAVA21" ]; then
  mkdir -p "$HOME/.local"
  curl -sL "https://api.adoptium.net/v3/binary/latest/21/ga/linux/x64/jdk/hotspot/normal/eclipse" \
    | tar -xz -C "$HOME/.local"
  JAVA21=$(ls -d "$HOME"/.local/jdk-21* | head -1)
  ln -sfn "$JAVA21" "$HOME/.local/jdk21"; JAVA21="$HOME/.local/jdk21"
fi
echo "[setup] JAVA_HOME=$JAVA21"; "$JAVA21/bin/java" -version 2>&1 | head -1

# --- Android SDK 36 + NDK 28.2.13676358 ---
export ANDROID_HOME="$HOME/android-sdk"
SDKMANAGER="$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager"
if [ ! -x "$SDKMANAGER" ]; then
  mkdir -p "$ANDROID_HOME/cmdline-tools"
  curl -sL -o /tmp/cmdtools.zip "https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip"
  unzip -q -o /tmp/cmdtools.zip -d "$ANDROID_HOME/cmdline-tools"
  mv "$ANDROID_HOME/cmdline-tools/cmdline-tools" "$ANDROID_HOME/cmdline-tools/latest"
  rm -f /tmp/cmdtools.zip
fi
yes | "$SDKMANAGER" --licenses >/dev/null 2>&1 || true
"$SDKMANAGER" "ndk;28.2.13676358" "platforms;android-36" "build-tools;36.0.0" "platform-tools"
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/28.2.13676358"

# --- Rust (minimal) + Android targets (arm64 now, armv7 for host-arm32 phase) ---
if ! command -v cargo >/dev/null; then
  curl -sSf https://sh.rustup.rs | sh -s -- -y --profile minimal --default-toolchain stable
fi
. "$HOME/.cargo/env"
rustup target add aarch64-linux-android armv7-linux-androideabi

# --- Env file for later ssh sessions ---
cat > "$HOME/windroid-env.sh" <<EOF
export JAVA_HOME=$JAVA21
export ANDROID_HOME=$ANDROID_HOME
export ANDROID_NDK_HOME=$ANDROID_NDK_HOME
export PATH="\$JAVA_HOME/bin:\$ANDROID_HOME/platform-tools:\$HOME/.cargo/bin:\$PATH"
EOF
echo "[setup] wrote ~/windroid-env.sh"; df -h "$HOME" | tail -1
echo "[setup] done. Source with: . ~/windroid-env.sh"
