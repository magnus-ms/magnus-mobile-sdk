import Foundation
#if canImport(UIKit)
import UIKit
import AdSupport
import AppTrackingTransparency
#endif

protocol DeviceInfoProvider: AnyObject {
    func idfa() -> String
    func idfv() -> String
    /// Keys: app_version, os_version, device_type, device_vendor, device_model, device_vid, device_locale, device_country.
    var props: [String: String] { get }
}

/// Splits a BCP 47 tag such as `en-US`, `zh-Hans-CN`, `es-419` into language and region.
enum DeviceLocale {
    static func split(_ tag: String?, fallbackRegion: String) -> (language: String, country: String) {
        guard let tag = tag, !tag.isEmpty else { return ("", fallbackRegion) }
        let parts = tag.split(whereSeparator: { $0 == "-" || $0 == "_" }).map(String.init)
        let language = parts.first ?? ""
        for p in parts.dropFirst() {
            let isAlpha2 = p.count == 2 && p.allSatisfy { $0.isLetter }
            let isNum3 = p.count == 3 && p.allSatisfy { $0.isNumber }
            if isAlpha2 || isNum3 { return (language, p.uppercased()) }
        }
        return (language, fallbackRegion)
    }
}

/// On iOS reads UIKit/AdSupport/ATT; on other platforms (host tests) returns empty values except the vendor.
final class SystemDeviceInfo: DeviceInfoProvider {
    private let appVersion: String?
    // UIDevice is main-actor isolated: every UIDevice-derived value is read once in `init`.
    private let osVersionValue: String
    private let deviceTypeValue: String
    private let idfvValue: String

    /// Must be created on the main thread (it reads `UIDevice`). `props` and `idfv()` return that snapshot;
    /// `idfa()` stays live because the ATT status changes after the app's prompt.
    init(appVersion: String?) {
        self.appVersion = appVersion
        #if canImport(UIKit)
        // On the main thread: `MagnusEnvironment.makeDevice` is called there.
        (osVersionValue, deviceTypeValue, idfvValue) = MainActor.assumeIsolated {
            let device = UIDevice.current
            return (device.systemVersion, device.userInterfaceIdiom == .pad ? "tablet" : "phone",
                    device.identifierForVendor?.uuidString ?? "")
        }
        #else
        osVersionValue = ""
        deviceTypeValue = "phone"
        idfvValue = ""
        #endif
    }

    func idfa() -> String {
        #if canImport(UIKit)
        let allowed: Bool
        if #available(iOS 14, *) {
            allowed = ATTrackingManager.trackingAuthorizationStatus == .authorized
        } else {
            allowed = ASIdentifierManager.shared().isAdvertisingTrackingEnabled
        }
        return allowed ? ASIdentifierManager.shared().advertisingIdentifier.uuidString : ""
        #else
        return ""
        #endif
    }

    func idfv() -> String { idfvValue }

    var props: [String: String] {
        let vid = hardwareIdentifier()
        let loc = DeviceLocale.split(Locale.preferredLanguages.first, fallbackRegion: Locale.current.regionCode ?? "")
        return [
            "app_version": appVersion ?? bundleVersion(),
            "os_version": osVersionValue,
            "device_type": deviceTypeValue,
            "device_vendor": "Apple",
            "device_model": DeviceModels.marketingName(vid),
            "device_vid": vid,
            "device_locale": loc.language,
            "device_country": loc.country,
        ]
    }

    private func bundleVersion() -> String {
        (Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String) ?? ""
    }

    private func hardwareIdentifier() -> String {
        #if canImport(UIKit)
        if let sim = ProcessInfo.processInfo.environment["SIMULATOR_MODEL_IDENTIFIER"], !sim.isEmpty { return sim }
        var info = utsname()
        uname(&info)
        return withUnsafeBytes(of: &info.machine) { raw in
            String(decoding: raw.prefix(while: { $0 != 0 }), as: UTF8.self)
        }
        #else
        return ""
        #endif
    }
}
