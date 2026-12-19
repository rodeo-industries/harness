#!/bin/bash
set -euo pipefail

macos_dir=$(cd "$(dirname "$0")/.." && pwd -P)
out="$macos_dir/.build"
plist="$macos_dir/Info.plist"
target_os="13.0"
arch="$(uname -m)"
print_mode="binary"
run_tests=0

usage() {
  echo 'Usage: build.sh [--build] [--print-binary] [--test] [--target-os VERSION] [--arch ARCH]' >&2
  exit 2
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --build)
      print_mode="app"
      shift
      ;;
    --print-binary)
      print_mode="binary"
      shift
      ;;
    --test)
      run_tests=1
      shift
      ;;
    --target-os)
      [[ $# -ge 2 ]] || usage
      target_os="$2"
      shift 2
      ;;
    --arch)
      [[ $# -ge 2 ]] || usage
      arch="$2"
      shift 2
      ;;
    -h|--help)
      usage
      ;;
    *)
      usage
      ;;
  esac
done

if ! [[ "$target_os" =~ ^[0-9]+(\.[0-9]+)?$ ]]; then
  echo "Invalid --target-os version: $target_os" >&2
  exit 2
fi

name=$(/usr/bin/plutil -extract CFBundleName raw "$plist")
binary=$(/usr/bin/plutil -extract CFBundleExecutable raw "$plist")

mkdir -p "$out"

sources=()
while IFS= read -r src; do
  sources+=("$src")
done < <(find "$macos_dir/Sources" -maxdepth 1 -type f -name '*.swift' | LC_ALL=C sort)

if [[ ${#sources[@]} -eq 0 ]]; then
  echo "No Swift source files found under $macos_dir/Sources" >&2
  exit 1
fi

frameworks=(
  -framework AppKit
  -framework ApplicationServices
  -framework CoreGraphics
  -framework CoreImage
  -framework CoreMedia
  -framework CoreVideo
  -framework ImageIO
  -framework ScreenCaptureKit
  -framework UniformTypeIdentifiers
)

if [[ "$run_tests" -eq 1 ]]; then
  test_sources=()
  while IFS= read -r src; do
    test_sources+=("$src")
  done < <(find "$macos_dir/Tests" -maxdepth 1 -type f -name '*.swift' | LC_ALL=C sort)
  mkdir -p "$out/module-cache"
  test_bin="$out/CordisComputerUseTests"
  xcrun swiftc -swift-version 5 -parse-as-library -DCORDIS_TEST \
    -target "${arch}-apple-macosx${target_os}" \
    -module-cache-path "$out/module-cache" \
    "${frameworks[@]}" \
    "${sources[@]}" "${test_sources[@]}" \
    -o "$test_bin"
  exec "$test_bin"
fi

native_fingerprint=$(
  {
    printf '%s\n' "$arch" "$target_os"
    xcrun swiftc --version 2>&1
    shasum -a 256 "${sources[@]}" "$macos_dir/script/build.sh"
  } | shasum -a 256 | cut -d' ' -f1
)

bundle_fingerprint=$(
  {
    printf '%s\n' "$native_fingerprint" "$target_os"
    shasum -a 256 "$plist"
  } | shasum -a 256 | cut -d' ' -f1
)

product="$out/products/$bundle_fingerprint"
mkdir -p "$product"
stage=$(mktemp -d "$out/stage.XXXXXXXX")
trap 'find "$stage" -depth -delete' EXIT

if [[ ! -x "$product/$name.app/Contents/MacOS/$binary" ]]; then
  executable="$out/executables/$native_fingerprint"
  if [[ ! -x "$executable" ]]; then
    mkdir -p "$out/executables" "$out/module-cache"
    xcrun swiftc -swift-version 5 -parse-as-library -O \
      -target "${arch}-apple-macosx${target_os}" \
      -module-cache-path "$out/module-cache" \
      "${frameworks[@]}" \
      "${sources[@]}" \
      -o "$stage/$binary"
    mv -f "$stage/$binary" "$executable"
  fi

  app="$stage/$name.app"
  mkdir -p "$app/Contents/MacOS"
  cp "$plist" "$app/Contents/Info.plist"
  /usr/bin/plutil -replace LSMinimumSystemVersion -string "$target_os" "$app/Contents/Info.plist"
  cp "$executable" "$app/Contents/MacOS/$binary"
  chmod 755 "$app/Contents/MacOS/$binary"
  /usr/bin/codesign --force --sign - --timestamp=none "$app" >&2
  rm -rf "$product/$name.app"
  mv "$app" "$product/" || [[ -x "$product/$name.app/Contents/MacOS/$binary" ]]
fi

ln -s "products/$bundle_fingerprint/$name.app" "$stage/latest"
mv -fh "$stage/latest" "$out/$name.app"

if [[ "$print_mode" == "app" ]]; then
  printf '%s\n' "$product/$name.app"
else
  printf '%s\n' "$out/$name.app/Contents/MacOS/$binary"
fi
