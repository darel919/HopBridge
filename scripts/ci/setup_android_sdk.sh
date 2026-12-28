set -euo pipefail

if [ "$#" -eq 0 ]; then
  printf '%s\n' 'At least one Android SDK package is required.' >&2
  exit 2
fi

: "${RUNNER_TEMP:?}"
: "${GITHUB_ENV:?}"
: "${GITHUB_PATH:?}"

cli_tools_revision=17093898
cli_tools_sha1=004febf4fc1c08a429c3a8bb9811ce5b48c69652
sdk_root="$RUNNER_TEMP/android-sdk"
archive="$RUNNER_TEMP/commandlinetools-linux-${cli_tools_revision}_latest.zip"
extract_root="$RUNNER_TEMP/android-command-line-tools"
archive_url="https://dl.google.com/android/repository/commandlinetools-linux-${cli_tools_revision}_latest.zip"

curl --fail --location --retry 3 --output "$archive" "$archive_url"
printf '%s  %s\n' "$cli_tools_sha1" "$archive" | sha1sum --check
mkdir -p "$extract_root" "$sdk_root/cmdline-tools"
unzip -q "$archive" -d "$extract_root"
test -x "$extract_root/cmdline-tools/bin/sdkmanager"
mv "$extract_root/cmdline-tools" "$sdk_root/cmdline-tools/latest"

sdkmanager="$sdk_root/cmdline-tools/latest/bin/sdkmanager"
export ANDROID_HOME="$sdk_root"
export ANDROID_SDK_ROOT="$sdk_root"
export PATH="$sdk_root/cmdline-tools/latest/bin:$sdk_root/platform-tools:$sdk_root/emulator:$PATH"

set +o pipefail
yes | "$sdkmanager" --sdk_root="$sdk_root" --licenses >/dev/null
set -o pipefail
"$sdkmanager" --sdk_root="$sdk_root" "$@"

for package in "$@"; do
  package_path="$sdk_root/$(printf '%s' "$package" | tr ';' '/')"
  case "$package" in
    platforms\;*) test -f "$package_path/android.jar" ;;
    build-tools\;*)
      test -x "$package_path/aapt"
      test -x "$package_path/apksigner"
      ;;
    platform-tools) test -x "$package_path/adb" ;;
    emulator) test -x "$package_path/emulator" ;;
    system-images\;*) test -d "$package_path" ;;
    *)
      printf 'Unsupported Android SDK package: %s\n' "$package" >&2
      exit 2
      ;;
  esac
done

{
  printf 'ANDROID_HOME=%s\n' "$sdk_root"
  printf 'ANDROID_SDK_ROOT=%s\n' "$sdk_root"
} >> "$GITHUB_ENV"

for sdk_bin in "$sdk_root/cmdline-tools/latest/bin" "$sdk_root/platform-tools" "$sdk_root/emulator"; do
  if [ -d "$sdk_bin" ]; then
    printf '%s\n' "$sdk_bin" >> "$GITHUB_PATH"
  fi
done

printf 'Installed Android SDK packages at %s: %s\n' "$sdk_root" "$*"
