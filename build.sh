#!/usr/bin/env bash
# Constelação (teste) — build reproduzível neste ambiente.
# 1) motores nativos llama.cpp v1.2.0 (MIT) arm64 com GGML_RPC + Vulkan
# 2) stable-diffusion.cpp pinado (MIT) arm64 CPU+Vulkan, sd-cli estático
# Vulkan: stub API28 do NDK (vkGetPhysicalDeviceFeatures2 não existe
# no stub 26; em Android 8.0/8.1 o backend Vulkan só não carrega e o
# app cai para CPU). libvulkan.so é do sistema no aparelho,
# não entra no APK) e glslc do shader-tools do NDK para os shaders.
# ggml-vulkan pede Vulkan 1.2+ no aparelho; sem isso o app cai p/ CPU.
# 3) voz falada offline: MOSS-TTS-Nano quantizado em assets/voz +
#    ONNX Runtime Android arm64 pinado (jar + .so)
# 4) APK via Gradle offline, chave debug padrão do Android
set -euo pipefail
PROJ="$(cd "$(dirname "$0")" && pwd)"
NDK="${ANDROID_NDK_HOME:?defina ANDROID_NDK_HOME (NDK 28)}"
CMAKE="${CMAKE:-cmake}"
NINJA="${NINJA:-ninja}"
export PATH="$NDK/shader-tools/linux-x86_64:$PATH"
SYSROOT="$NDK/toolchains/llvm/prebuilt/linux-x86_64/sysroot"
# NDK não traz vulkan.hpp (C++); headers Khronos pinados na mesma
# versão do NDK (VK_HEADER_VERSION 275).
if [ ! -f "$PROJ/native/Vulkan-Headers-1.3.275/include/vulkan/vulkan.hpp" ]; then
  mkdir -p "$PROJ/native"; cd "$PROJ/native"
  curl -sL -o vulkan-headers.tar.gz \
    https://github.com/KhronosGroup/Vulkan-Headers/archive/refs/tags/v1.3.275.tar.gz
  tar xzf vulkan-headers.tar.gz
  cd "$PROJ"
fi
if [ ! -f "$PROJ/native/SPIRV-Headers-vulkan-sdk-1.3.275.0/include/spirv/unified1/spirv.hpp" ]; then
  mkdir -p "$PROJ/native"; cd "$PROJ/native"
  curl -sL -o spirv-headers.tar.gz \
    https://github.com/KhronosGroup/SPIRV-Headers/archive/refs/tags/vulkan-sdk-1.3.275.0.tar.gz
  tar xzf spirv-headers.tar.gz
  cd "$PROJ"
fi
VK_ARGS="-DVulkan_INCLUDE_DIR=$PROJ/native/Vulkan-Headers-1.3.275/include -DVulkan_LIBRARY=$SYSROOT/usr/lib/aarch64-linux-android/28/libvulkan.so -DVulkan_GLSLC_EXECUTABLE=$NDK/shader-tools/linux-x86_64/glslc"

# --- nativo ---
if [ ! -f "$PROJ/native/llama.cpp-1.2.0/CMakeLists.txt" ]; then
  mkdir -p "$PROJ/native"
  cd "$PROJ/native"
  curl -sL -o llama.cpp-v1.2.0.tar.gz \
    https://github.com/ggml-org/llama.cpp/archive/refs/tags/v1.2.0.tar.gz
  tar xzf llama.cpp-v1.2.0.tar.gz
fi
if [ ! -f "$PROJ/native/build-android-vk/bin/libggml-vulkan.so" ]; then
  "$CMAKE" -S "$PROJ/native/llama.cpp-1.2.0" -B "$PROJ/native/build-android-vk" -G Ninja \
    -DCMAKE_MAKE_PROGRAM="$NINJA" \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-26 \
    -DCMAKE_BUILD_TYPE=Release -DGGML_RPC=ON -DGGML_VULKAN=ON -DGGML_BACKEND_DL=ON -DGGML_NATIVE=OFF $VK_ARGS \
    -DGGML_OPENMP=OFF -DLLAMA_CURL=OFF -DLLAMA_BUILD_TESTS=OFF \
    -DLLAMA_BUILD_EXAMPLES=OFF -DLLAMA_BUILD_TOOLS=ON -DLLAMA_BUILD_SERVER=ON \
    -DBUILD_SHARED_LIBS=ON
  "$CMAKE" --build "$PROJ/native/build-android-vk" \
    --target ggml-rpc-server llama-server -j3
fi


# --- imagem local: stable-diffusion.cpp pinado, CPU+Vulkan, estático ---
# Estático de propósito: o sd-cli carrega a própria cópia do ggml e não
# colide com libggml*.so do llama.cpp no mesmo nativeLibraryDir.
SD_COMMIT="baf7eda1e4eeeefb87a2ca4ad0257977b95cf538"
# Fetch raso só do commit pinado + submódulo ggml: clone --recursive
# baixa cutlass/libwebp/libwebm/frontend à toa (centenas de MB) e nada
# disso entra no build CPU com SD_WEBP/SD_WEBM=OFF.
if [ "$(git -C "$PROJ/native/stable-diffusion.cpp" rev-parse HEAD 2>/dev/null || true)" != "$SD_COMMIT" ] \
   || [ ! -f "$PROJ/native/stable-diffusion.cpp/ggml/CMakeLists.txt" ]; then
  mkdir -p "$PROJ/native/stable-diffusion.cpp"
  cd "$PROJ/native/stable-diffusion.cpp"
  [ -d .git ] || git init -q
  git remote get-url origin >/dev/null 2>&1 || \
    git remote add origin https://github.com/leejet/stable-diffusion.cpp.git
  git fetch --depth 1 origin "$SD_COMMIT"
  git checkout -q "$SD_COMMIT"
  git submodule update --init --depth 1 ggml
fi
# Dois binários de imagem: CPU (libsd-cli.so, roda em qualquer
# Android 8+) e Vulkan (libsd-cli-vk.so). O Vulkan referencia
# vkGetPhysicalDeviceFeatures2 (Android 9+); como o executável usa
# BIND_NOW, um binário único não abriria em Android 8.0/8.1 nem em CPU.
# SD_WEBM=OFF e SD_WEBP=OFF explícitos: upstream liga SD_WEBM quando o
# submódulo libwebm existe, e SD_WEBM sem SD_WEBP quebra o configure.
# Auditoria das opções SD_* deste commit: é a única dependência cruzada.
build_sd() { # $1=dir $2=SD_VULKAN ON/OFF
  # ggml do sd.cpp pede spirv/unified1/spirv.hpp (SPIRV-Headers).
  local extra=""
  if [ "$2" = "ON" ]; then
    extra="-DCMAKE_CXX_FLAGS=-I$PROJ/native/SPIRV-Headers-vulkan-sdk-1.3.275.0/include"
  fi
  if [ ! -f "$PROJ/native/$1/bin/sd-cli" ]; then
    "$CMAKE" -S "$PROJ/native/stable-diffusion.cpp" -B "$PROJ/native/$1" -G Ninja \
      -DCMAKE_MAKE_PROGRAM="$NINJA" \
      -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
      -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-26 \
      -DCMAKE_BUILD_TYPE=Release -DGGML_NATIVE=OFF -DGGML_OPENMP=OFF $VK_ARGS \
      -DSD_BUILD_EXAMPLES=ON -DSD_SERVER_BUILD_FRONTEND=OFF \
      -DSD_WEBP=OFF -DSD_WEBM=OFF \
      -DSD_CUDA=OFF -DSD_HIPBLAS=OFF -DSD_METAL=OFF -DSD_VULKAN=$2 \
      -DSD_OPENCL=OFF -DSD_SYCL=OFF -DSD_MUSA=OFF \
      -DSD_BUILD_SHARED_LIBS=OFF -DSD_BUILD_SHARED_GGML_LIB=OFF \
      -DBUILD_SHARED_LIBS=OFF $extra
    "$CMAKE" --build "$PROJ/native/$1" --target sd-cli -j1
  fi
}
build_sd build-sd-android OFF
build_sd build-sd-android-vk ON

# --- WhatsApp: whatsmeow (Go, MPL-2.0) como sidecar nativo ---
# Mesmo padrão dos outros motores: executável arm64 em jniLibs,
# falando JSON-lines com o app. Fonte em whatsapp/ (go.mod pinado).
# O whatsmeow atual pede Go 1.26; toolchain baixada uma vez.
if [ ! -x "$PROJ/native/go/bin/go" ] || ! "$PROJ/native/go/bin/go" version | grep -q 'go1.26'; then
  curl -sL -o /tmp/go-constelacao.tar.gz https://go.dev/dl/go1.26.5.linux-amd64.tar.gz
  rm -rf "$PROJ/native/go"
  tar xzf /tmp/go-constelacao.tar.gz -C "$PROJ/native"
fi
export GOPATH="$PROJ/native/gopath" GOCACHE="$PROJ/native/gocache"
if [ ! -f "$PROJ/native/libwhatsapp.so" ] || [ "$PROJ/whatsapp/main.go" -nt "$PROJ/native/libwhatsapp.so" ]; then
  (cd "$PROJ/whatsapp" && GOOS=android GOARCH=arm64 CGO_ENABLED=1 \
    CC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang" \
    "$PROJ/native/go/bin/go" build -trimpath -ldflags='-s -w' \
    -o "$PROJ/native/libwhatsapp.so" .)
fi

# --- voz falada offline: MOSS-TTS-Nano quantizado + ONNX Runtime ---
# Tudo dentro do APK, nada baixa depois no aparelho: modelos
# quantizados em assets/voz (tools/preparar_voz.py baixa os originais
# do Hugging Face pinados por SHA-256, quantiza e extrai só a voz
# Adam) e ONNX Runtime Android arm64 pinado do Maven Central.
ORT_AAR="$PROJ/native/ort/onnxruntime-android-1.20.0.aar"
ORT_SHA="07a8f71ef890afed8c6087a56220e6d558a492804276ee2dd7cb7f6262242027"
if [ ! -f "$ORT_AAR" ] || ! echo "$ORT_SHA  $ORT_AAR" | sha256sum -c - >/dev/null 2>&1; then
  mkdir -p "$PROJ/native/ort"
  curl -sL -o "$ORT_AAR" \
    https://repo1.maven.org/maven2/com/microsoft/onnxruntime/onnxruntime-android/1.20.0/onnxruntime-android-1.20.0.aar
  echo "$ORT_SHA  $ORT_AAR" | sha256sum -c -
fi
mkdir -p "$PROJ/app/libs"
python3 - "$ORT_AAR" "$PROJ" <<'PYEOF'
import shutil, sys, zipfile
aar, proj = sys.argv[1], sys.argv[2]
z = zipfile.ZipFile(aar)
with z.open("classes.jar") as src, open(f"{proj}/app/libs/onnxruntime.jar", "wb") as dst:
    shutil.copyfileobj(src, dst)
for name in ("libonnxruntime.so", "libonnxruntime4j_jni.so"):
    with z.open(f"jni/arm64-v8a/{name}") as src, \
         open(f"{proj}/native/ort/{name}", "wb") as dst:
        shutil.copyfileobj(src, dst)
PYEOF
if [ ! -f "$PROJ/app/src/main/assets/voz/voz.json" ]; then
  if [ ! -x "$PROJ/native/voz-venv/bin/python" ]; then
    python3 -m venv "$PROJ/native/voz-venv"
    "$PROJ/native/voz-venv/bin/pip" install -q "onnx==1.24.0" numpy
  fi
  "$PROJ/native/voz-venv/bin/python" "$PROJ/tools/preparar_voz.py" \
    "$PROJ/native/voz-modelos" "$PROJ/app/src/main/assets/voz"
fi
ls -la "$PROJ/app/src/main/assets/voz"

# Executáveis entram como lib*.so em jniLibs para serem extraídos ao
# nativeLibraryDir (único lugar de onde o Android deixa executar).
JNI="$PROJ/app/src/main/jniLibs/arm64-v8a"
mkdir -p "$JNI"
BIN="$PROJ/native/build-android-vk/bin"
cp "$BIN/ggml-rpc-server" "$JNI/libggml-rpc-server.so"
cp "$BIN/llama-server"    "$JNI/libllama-server.so"
cp "$PROJ/native/libwhatsapp.so" "$JNI/libwhatsapp.so"
cp "$PROJ/native/build-sd-android/bin/sd-cli"    "$JNI/libsd-cli.so"
cp "$PROJ/native/build-sd-android-vk/bin/sd-cli" "$JNI/libsd-cli-vk.so"
cp "$PROJ/native/ort/libonnxruntime.so" "$JNI/libonnxruntime.so"
cp "$PROJ/native/ort/libonnxruntime4j_jni.so" "$JNI/libonnxruntime4j_jni.so"
for lib in "$BIN"/lib*.so; do cp "$lib" "$JNI/"; done
# Strip: sem isso o libllama.so sozinho passa de 50 MB. WhatsApp (Go)
# e ONNX Runtime (pré-compilado oficial) ficam como vieram.
STRIP="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"
for lib in "$JNI"/*.so; do
  case "$(basename "$lib")" in
    libwhatsapp.so|libonnxruntime.so|libonnxruntime4j_jni.so) ;;
    *) "$STRIP" "$lib" ;;
  esac
done
ls -la "$JNI"

# --- APK ---
cd "$PROJ"
"${GRADLE:-gradle}" :app:assembleDebug --no-daemon --console=plain

cp "$PROJ/app/build/outputs/apk/debug/app-debug.apk" "$PROJ/Constelacao-teste.apk"
sha256sum "$PROJ/Constelacao-teste.apk"
ls -la "$PROJ/Constelacao-teste.apk"
