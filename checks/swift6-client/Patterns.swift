// Compiled in the Swift 6 language mode, data-race analysis included, by scripts/check-swift6-client.sh: how a Swift 6 app uses the SDK.
import Foundation
import MagnusSDK

actor ConfigStore {
    var config: MagnusConfig?
    var meta: ConfigMeta?
    func set(_ c: MagnusConfig, _ m: ConfigMeta) { config = c; meta = m }
}

@MainActor final class ViewModel {
    var title = ""
    var idfm = ""
    func load() async {
        let (c, m) = await Magnus.config()
        title = c.string("title") + m.source.rawValue
    }
    func bind() {
        Magnus.config { config, _ in self.title = config.string("title") }
        Magnus.ready { info in self.idfm = info.idfm }
    }
}

final class NonIsolatedService {
    func bind() {
        Magnus.config { config, meta in
            Task { @MainActor in _ = config.string("t"); _ = meta.source }
        }
    }
}

/// Compiles only because the callbacks are `@MainActor`: a nonisolated type reads and writes main-actor state in them
/// directly, with no `Task` or hop of its own.
final class NonIsolatedBinder {
    let model: ViewModel
    init(model: ViewModel) { self.model = model }
    func bind() {
        let model = model
        Magnus.config { config, meta in model.title = config.string("title") + model.idfm + meta.source.rawValue }
        Magnus.ready { info in model.idfm = info.idfm + model.title }
    }
}

func swift6Patterns(store: ConfigStore) async {
    let (c, m) = await Magnus.config()
    await store.set(c, m)
    Task.detached {
        let (c2, _) = await Magnus.config()
        await MainActor.run { _ = c2.string("x") }
    }
    Magnus.config { config, meta in
        DispatchQueue.main.async { _ = config.bool("x"); _ = meta.experiments.count }
    }
    Magnus.ready { info in
        DispatchQueue.global().async { _ = info.idfm; _ = info.sessionNumber }
    }
    let p = MagnusPurchase(transactionId: "1", productId: "p", revenue: 1, currency: "USD", isSubscription: false)
    Task.detached { Magnus.trackPurchase(p) }
    let options = MagnusOptions(remoteConfig: RemoteConfigOptions(defaults: ["k": 1]), debug: true)
    Task.detached { Magnus.start(token: "", options: options) }
    Task.detached { Magnus.track("e", params: ["a": 1]); Magnus.set("k", "v") }
}
