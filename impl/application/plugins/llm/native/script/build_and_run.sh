#!/bin/bash
set -euo pipefail
if ! [[ $# == 0 || ${1-} == --build && ( $# == 1 || $# == 3 || $# == 4 ) ]]; then
  echo 'Usage: build_and_run.sh [--build [INFO_PLIST CHECKOUT_LAUNCHER [OPENROUTER_KEY_FILE]]]' >&2
  exit 2
fi
native=$(cd "$(dirname "$0")/.." && pwd -P)
llm=$(dirname "$native")
root=$(cd "$native/../../../../.." && pwd -P)
out="$native/.build"
plist=${2:-"$native/Info.plist"}
plist="$(cd "$(dirname "$plist")" && pwd -P)/$(basename "$plist")"
launcher=${3-}
name=$(/usr/bin/plutil -extract CFBundleName raw "$plist")
binary=$(/usr/bin/plutil -extract CFBundleExecutable raw "$plist")
icon=$(/usr/bin/plutil -extract CFBundleIconFile raw "$plist" 2>/dev/null) || icon=""
icon_sync="$(dirname "$plist")/sync-app-icon.sh"
if [[ -x "$icon_sync" ]]; then
  "$icon_sync" --verify
fi
if [[ -n "$launcher" ]]; then
  [[ -x "$launcher" ]] || { echo "Missing development launcher: $launcher" >&2; exit 1; }
  launcher="$(cd "$(dirname "$launcher")" && pwd -P)/$(basename "$launcher")"
  clojure_bin=$(command -v clojure) || { echo 'Missing Clojure development launcher.' >&2; exit 1; }
  tool_dir=$(CDPATH= cd -- "$(dirname "$clojure_bin")" && pwd -P)
fi
if [[ $# == 4 ]]; then
  [[ -n "$launcher" && -r "$4" ]] || { echo 'Cannot read the OpenRouter token file for this dev build.' >&2; exit 1; }
  openrouter_key=$(<"$4")
  openrouter_key=${openrouter_key%$'\r'}
  if [[ ! "$openrouter_key" =~ ^sk-or-v1-[A-Za-z0-9_-]+$ ]]; then
    echo 'Expected one OpenRouter token in the specified file.' >&2
    exit 1
  fi
  key_digest=$(printf '%s' "$openrouter_key" | shasum -a 256 | cut -d' ' -f1)
fi
mkdir -p "$out"
cu_build="$llm/computer-use/macos/script/build.sh"
native_fingerprint=$(
  {
    uname -m
    xcrun swiftc --version
    shasum -a 256 "$native"/Sources/*.swift "$native/script/build_and_run.sh"
  } | shasum -a 256 | cut -d' ' -f1
)
if [[ -z "$launcher" ]]; then
  runtime=$(cd "$llm" && clojure -Srepro -M -e '(run! println [(System/getProperty "java.home") (System/getProperty "java.class.path")])')
  { IFS= read -r jdk; IFS=: read -r -a jars; } <<< "$runtime"
  if [[ -d "$root/impl/core/src" && -d "$root/impl/application/src" ]]; then
    cordis_core_src="$root/impl/core/src"
    cordis_app_src="$root/impl/application/src"
    cordis_base_plugins="$root/impl/application/plugins"
  else
    {
      IFS= read -r cordis_core_src
      IFS= read -r cordis_app_src
      IFS= read -r cordis_base_plugins
      IFS= read -r _
    } < <("$root/bin/cordis-paths")
  fi
fi
# Each running window keeps the exact resources it was launched with.
fingerprint=$(
  cd "$root"
  {
    printf '%s\n' "$native_fingerprint" "$launcher" "${tool_dir-}"
    if [[ -n "${key_digest-}" ]]; then printf '%s\n' "$key_digest"; fi
    shasum -a 256 "$plist"
    if [[ -n "$icon" ]]; then shasum -a 256 "$(dirname "$plist")/$icon"; fi
    roots=(impl/application/plugins/llm/native/web)
    if [[ -z "$launcher" ]]; then
      printf '%s\n' "$jdk"
      shasum -a 256 "${jars[@]}"
      roots+=("$cordis_app_src" "$cordis_core_src")
      shasum -a 256 "$cordis_base_plugins"/{startup,settings}.clj impl/application/plugins/llm/{*.clj,provider/*.clj,web-search/*.clj,sandbox/*.clj,computer-use/*.clj,deps.edn}
      if [[ -f "$cordis_base_plugins/secrets.clj" ]]; then shasum -a 256 "$cordis_base_plugins/secrets.clj"; fi
      if [[ -d impl/application/plugins/integrations ]]; then roots+=(impl/application/plugins/integrations); fi
    fi
    if [[ -f "$cu_build" ]]; then
      if [[ -d impl/application/plugins/llm/computer-use/macos/Sources ]]; then
        roots+=(impl/application/plugins/llm/computer-use/macos/Sources)
      fi
      roots+=(impl/application/plugins/llm/computer-use/macos/script)
      if [[ -f impl/application/plugins/llm/computer-use/macos/Info.plist ]]; then
        shasum -a 256 impl/application/plugins/llm/computer-use/macos/Info.plist
      fi
    fi
    find "${roots[@]}" -type f | LC_ALL=C sort | while IFS= read -r source; do
      shasum -a 256 "$source"
    done
    shasum -a 256 LICENSE
  } | shasum -a 256 | cut -d' ' -f1
)
product="$out/products/$fingerprint"
mkdir -p "$product"
stage=$(mktemp -d "$out/stage.XXXXXXXX")
trap 'find "$stage" -depth -delete' EXIT
if [[ ! -d "$product/$name.app" ]]; then
  app="$stage/$name.app"
  resources="$app/Contents/Resources"
  plugins="$resources/plugins"
  mkdir -p "$app/Contents/MacOS" "$resources"
  cp "$plist" "$app/Contents/Info.plist"
  if [[ -n "$icon" ]]; then cp "$(dirname "$plist")/$icon" "$resources/"; fi
  if [[ -x "$icon_sync" ]]; then
    rm -f "$resources/Assets.car"
    "$icon_sync" --verify --bundle "$app"
  fi
  cp -R "$native/web" "$resources/"
  cp "$root/LICENSE" "$resources/"
  if [[ -n "$launcher" ]]; then
    staged_plist="$app/Contents/Info.plist"
    bundle_id=$(/usr/bin/plutil -extract CFBundleIdentifier raw "$plist")
    /usr/bin/plutil -replace CFBundleIdentifier -string "$bundle_id.dev" "$staged_plist"
    /usr/bin/plutil -insert CordisDevelopmentLauncher -string "$launcher" "$staged_plist"
    /usr/bin/plutil -insert CordisDevelopmentTools -string "$tool_dir" "$staged_plist"
    if [[ -n "${openrouter_key-}" ]]; then
      (umask 077; printf '%s\n' "$openrouter_key" > "$resources/OpenRouter.key")
    fi
  else
    mkdir -p "$resources/src" "$plugins/llm/lib" "$plugins/llm/computer-use"
    cp -R "$cordis_core_src/." "$cordis_app_src/." "$resources/src/"
    cp "$cordis_base_plugins/startup.clj" "$cordis_base_plugins/settings.clj" "$plugins/"
    if [[ -f "$cordis_base_plugins/secrets.clj" ]]; then cp "$cordis_base_plugins/secrets.clj" "$plugins/"; fi
    if [[ -d "$llm/../integrations" ]]; then cp -R "$llm/../integrations" "$plugins/"; fi
    cp -R "$llm/provider" "$llm/web-search" "$llm/sandbox" "$plugins/llm/"
    cp "$llm/computer-use"/*.clj "$plugins/llm/computer-use/"
    cp "$llm"/*.clj "$llm/deps.edn" "$plugins/llm/"
    printf '%s\n' "$jdk" > "$resources/build-jdk"
    for jar in "${jars[@]}"; do cp "$jar" "$plugins/llm/lib/"; done
  fi
  executable="$out/executables/$native_fingerprint"
  if [[ ! -x "$executable" ]]; then
    mkdir -p "$out/executables"
    xcrun swiftc -swift-version 5 -parse-as-library -O -target "$(uname -m)-apple-macosx13.0" \
      -module-cache-path "$out/module-cache" \
      -framework AppKit -framework AVFoundation -framework WebKit -framework Security "$native"/Sources/*.swift -o "$stage/Cordis"
    mv -f "$stage/Cordis" "$executable"
  fi
  cp "$executable" "$app/Contents/MacOS/$binary"
  if [[ -f "$cu_build" ]]; then
    cu_built=$(/bin/bash "$cu_build" --build | tail -n 1)
    if [[ -d "$cu_built" && "$cu_built" == *.app ]]; then
      cu_source_app="$cu_built"
    elif [[ -x "$cu_built" && "$cu_built" == *.app/Contents/MacOS/* ]]; then
      cu_source_app="${cu_built%/Contents/MacOS/*}"
    elif [[ -d "$llm/computer-use/macos/.build/CordisComputerUse.app" ]]; then
      cu_source_app="$llm/computer-use/macos/.build/CordisComputerUse.app"
    else
      echo "Could not locate built CordisComputerUse.app from $cu_build (got: $cu_built)" >&2
      exit 1
    fi
    mkdir -p "$app/Contents/Helpers"
    /usr/bin/ditto "$cu_source_app" "$app/Contents/Helpers/CordisComputerUse.app"
    /usr/bin/codesign --force --sign - --timestamp=none "$app/Contents/Helpers/CordisComputerUse.app/Contents/MacOS/CordisComputerUse" >&2
    /usr/bin/codesign --force --sign - --timestamp=none "$app/Contents/Helpers/CordisComputerUse.app" >&2
  fi
  /usr/bin/codesign --force --sign - --timestamp=none "$app" >&2
  mv "$app" "$product/" || [[ -x "$product/$name.app/Contents/MacOS/$binary" ]]
  touch "$product/$name.app" 2>/dev/null || true
fi
ln -s "products/$fingerprint/$name.app" "$stage/latest"
mv -fh "$stage/latest" "$out/$name.app"
if [[ ${1-} == --build ]]; then
  printf '%s\n' "$product/$name.app"
else
  /usr/bin/open -n "$product/$name.app"
fi
