#!/bin/sh
# Builds the SDK with complete concurrency checking, every warning an error, with the current Xcode: for macOS (the
# code without UIKit) and for the iOS simulator (the code under `canImport(UIKit)` too).
set -eu
cd "$(dirname "$0")/.."

xcrun swift build --scratch-path .build-strict --target MagnusSDK \
    -Xswiftc -strict-concurrency=complete -Xswiftc -warnings-as-errors
echo "Strict concurrency (macOS): OK"

xcodebuild build -quiet -scheme MagnusSDK -destination 'generic/platform=iOS Simulator' \
    -derivedDataPath .build-strict-ios \
    OTHER_SWIFT_FLAGS='$(inherited) -strict-concurrency=complete' SWIFT_TREAT_WARNINGS_AS_ERRORS=YES
echo "Strict concurrency (iOS simulator): OK"
