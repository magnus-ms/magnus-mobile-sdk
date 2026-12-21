import Foundation

/// Options of `Magnus.start`.
public struct MagnusOptions {
    /// Remote config and A/B experiments (Mutator). `nil`: Mutator does not run and `config` gives an empty
    /// config with source `.defaults`.
    public var remoteConfig: RemoteConfigOptions?
    /// Seconds the first config request waits for `setAttribution` while no attribution was ever stored
    /// (once per install). `0`: no wait.
    public var attributionTimeout: TimeInterval = 0
    /// Seconds the first EvTruck send waits for `setAdjustId` / `setAppsFlyerId` while neither id is stored.
    /// `0`: no wait. Apps with an MMP SDK are advised to use `8`, as the React Native SDK does.
    public var mmpIdTimeout: TimeInterval = 0
    /// The app version sent with every request. `nil`: `CFBundleShortVersionString`.
    public var appVersion: String?
    /// Debug messages in the unified log (subsystem `ms.magnus.sdk`). Warnings are always logged.
    public var debug = false

    public init(remoteConfig: RemoteConfigOptions? = nil, attributionTimeout: TimeInterval = 0,
                mmpIdTimeout: TimeInterval = 0, appVersion: String? = nil, debug: Bool = false) {
        self.remoteConfig = remoteConfig
        self.attributionTimeout = attributionTimeout
        self.mmpIdTimeout = mmpIdTimeout
        self.appVersion = appVersion
        self.debug = debug
    }
}

/// What `Magnus.ready` hands to the app once the identifier and the session are known.
public struct ReadyInfo: Sendable {
    /// The Magnus device id: a lowercase UUID, created on the first `start` and never changed.
    public let idfm: String
    /// The number of this session (from 1); `0` in quiet mode (empty token), where no session is counted.
    public let sessionNumber: Int
}
