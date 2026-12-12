#!/usr/bin/env bash
# setup-binaries.sh — Download sherpa-onnx native libs and Kitten TTS model.
# Run this once after cloning to populate the excluded binary files.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

SHERPA_VERSION="1.12.1"
SHERPA_URL="https://github.com/k2-fsa/sherpa-onnx/releases/download/v${SHERPA_VERSION}/sherpa-onnx-v${SHERPA_VERSION}-android.tar.xz"
KITTEN_REPO="KittenML/kitten-tts-nano-0.8-fp32"
KITTEN_HF_URL="https://huggingface.co/${KITTEN_REPO}/resolve/main"

JNI_DIR="app/src/main/jniLibs"
KITTEN_DIR="app/src/main/assets/kitten"

echo "=== Come Follow Reed — Binary Setup ==="
echo ""

# --- sherpa-onnx native libraries ---
if [ ! -f "$JNI_DIR/arm64-v8a/libonnxruntime.so" ]; then
    echo "[1/2] Downloading sherpa-onnx v${SHERPA_VERSION} Android libs..."
    TMPDIR=$(mktemp -d)
    curl -L -o "$TMPDIR/sherpa.tar.xz" "$SHERPA_URL"
    tar -xf "$TMPDIR/sherpa.tar.xz" -C "$TMPDIR"

    # The archive contains sherpa-onnx-v*/sherpa-onnx-v*/lib/*/
    LIB_DIR=$(find "$TMPDIR" -type d -name "arm64-v8a" | head -1)
    if [ -z "$LIB_DIR" ]; then
        echo "ERROR: Could not find arm64-v8a in extracted archive." >&2
        rm -rf "$TMPDIR"
        exit 1
    fi

    for ABI in arm64-v8a x86_64; do
        SRC=$(echo "$LIB_DIR" | sed "s/arm64-v8a/$ABI/")
        if [ -d "$SRC" ]; then
            mkdir -p "$JNI_DIR/$ABI"
            cp "$SRC"/*.so "$JNI_DIR/$ABI/" 2>/dev/null || true
            echo "  Copied $ABI libs."
        fi
    done

    rm -rf "$TMPDIR"
    echo "  Done."
else
    echo "[1/2] sherpa-onnx libs already present, skipping."
fi

# --- Kitten TTS model ---
if [ ! -f "$KITTEN_DIR/model.fp16.onnx" ]; then
    echo "[2/2] Downloading Kitten TTS model from Hugging Face..."
    mkdir -p "$KITTEN_DIR"
    curl -L -o "$KITTEN_DIR/model.fp16.onnx" "$KITTEN_HF_URL/model.fp16.onnx"
    curl -L -o "$KITTEN_DIR/voices.bin" "$KITTEN_HF_URL/voices.bin" 2>/dev/null || true
    curl -L -o "$KITTEN_DIR/tokens.txt" "$KITTEN_HF_URL/tokens.txt" 2>/dev/null || true
    curl -L -o "$KITTEN_DIR/lexicon-en-us.txt" "$KITTEN_HF_URL/lexicon-en-us.txt" 2>/dev/null || true
    echo "  Done."
else
    echo "[2/2] Kitten TTS model already present, skipping."
fi

echo ""
echo "=== Setup complete! Build with: ./gradlew assembleDebug ==="