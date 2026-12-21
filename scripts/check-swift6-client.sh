#!/bin/sh
# Compiles checks/swift6-client/Patterns.swift in the Swift 6 language mode against the SDK, through SIL so the
# data-race analysis ("sending ... risks causing data races") runs too (macOS with Xcode).
set -eu
cd "$(dirname "$0")/.."

xcrun swift build --scratch-path .build-swift6 --target MagnusSDK
BIN="$(xcrun swift build --scratch-path .build-swift6 --show-bin-path)"
# The module lands in <bin>/Modules or <bin>, depending on the SwiftPM version: the current layout is searched first.
xcrun swiftc -swift-version 6 -warnings-as-errors -emit-sil -o /dev/null -parse-as-library \
    -I "$BIN/Modules" -I "$BIN" \
    checks/swift6-client/Patterns.swift
echo "Swift 6 client check: OK"
