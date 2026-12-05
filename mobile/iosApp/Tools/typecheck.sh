#!/bin/bash
# Typecheck the iOS app and the Control Center extension with Command Line Tools only (no Xcode).
#
# The app targets iOS, but SwiftUI, FoundationModels, Speech, CoreBluetooth, AppIntents and WidgetKit
# also exist in the macOS 26 SDK, so every source is typechecked against macOS 26 with iOS-only APIs
# behind `#if os(iOS)`. The KMP framework `Shared` is replaced by Tools/SharedStub/Shared.swift, a
# Swift mirror of its Objective-C export. A real Xcode build remains the judge (README.md).
set -euo pipefail
HERE="$(cd "$(dirname "$0")/.." && pwd)"
OUT="${TMPDIR:-/tmp}/rtv-ios-typecheck"
TARGET="arm64-apple-macos26.0"
rm -rf "$OUT" && mkdir -p "$OUT"

echo "== RemoteTVCore (swift build)"
(cd "$HERE/RemoteTVCore" && swift build -q)
CORE_MODS="$(cd "$HERE/RemoteTVCore" && swift build --show-bin-path)/Modules"

echo "== Shared stub module"
swiftc -emit-module -parse-as-library -module-name Shared -swift-version 5 -target "$TARGET" \
  "$HERE/Tools/SharedStub/Shared.swift" -emit-module-path "$OUT/Shared.swiftmodule"

echo "== App sources"
find "$HERE/RemoteTV/Sources" -name '*.swift' -print0 | xargs -0 \
  swiftc -typecheck -swift-version 6 -target "$TARGET" -I "$OUT" -I "$CORE_MODS" -module-name RemoteTV

echo "== App sources again at the iOS 18-era deployment floor (macOS 15): catches unguarded iOS 26 APIs"
swiftc -emit-module -parse-as-library -module-name Shared -swift-version 5 -target arm64-apple-macos15.0 \
  "$HERE/Tools/SharedStub/Shared.swift" -emit-module-path "$OUT/15/Shared.swiftmodule" 2>/dev/null || {
  mkdir -p "$OUT/15"; swiftc -emit-module -parse-as-library -module-name Shared -swift-version 5 -target arm64-apple-macos15.0 \
  "$HERE/Tools/SharedStub/Shared.swift" -emit-module-path "$OUT/15/Shared.swiftmodule"; }
find "$HERE/RemoteTV/Sources" -name '*.swift' -print0 | xargs -0 \
  swiftc -typecheck -swift-version 6 -target arm64-apple-macos15.0 -I "$OUT/15" -I "$CORE_MODS" -module-name RemoteTV

echo "== App sources with the proposed socket hook (-D RTV_SWIFT_SOCKETS)"
find "$HERE/RemoteTV/Sources" -name '*.swift' -print0 | xargs -0 \
  swiftc -typecheck -swift-version 6 -target "$TARGET" -D RTV_SWIFT_SOCKETS -I "$OUT" -I "$CORE_MODS" -module-name RemoteTV

echo "== Control Center extension sources"
find "$HERE/RemoteTVControls/Sources" -name '*.swift' -print0 | xargs -0 \
  swiftc -typecheck -swift-version 6 -target "$TARGET" -I "$CORE_MODS" -module-name RemoteTVControls -parse-as-library

echo "== plists"
plutil -lint "$HERE"/RemoteTV/Info.plist "$HERE"/RemoteTV/RemoteTV.entitlements \
  "$HERE"/RemoteTVControls/Info.plist "$HERE"/RemoteTVControls/RemoteTVControls.entitlements

echo "typecheck OK"
