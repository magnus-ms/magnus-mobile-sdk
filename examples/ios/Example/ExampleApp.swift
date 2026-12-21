import MagnusSDK
import SwiftUI

@main
struct ExampleApp: App {
    init() {
        // Set MAGNUS_TOKEN in the scheme's environment variables. An empty token puts the SDK in quiet mode.
        Magnus.start(
            token: ProcessInfo.processInfo.environment["MAGNUS_TOKEN"] ?? "",
            options: MagnusOptions(
                remoteConfig: RemoteConfigOptions(defaults: ["title": "Hello"]),
                debug: true
            )
        )
    }

    var body: some Scene {
        WindowGroup { ContentView() }
    }
}

struct ContentView: View {
    @State private var title = "(waiting for config)"
    @State private var source = ""
    @State private var idfm = "(waiting for ready)"

    var body: some View {
        VStack(spacing: 12) {
            Text(title).font(.title)
            Text("config source: \(source)").font(.footnote)
            Text("idfm: \(idfm)").font(.footnote).textSelection(.enabled)

            Button("track") {
                Magnus.track("example_button", params: ["count": 1, "tags": ["a", "b"]])
            }
            Button("set") {
                Magnus.set("example_plan", "premium")
            }
            Button("setAttribution") {
                Magnus.setAttribution(source: "example_network", campaignId: "example_campaign")
            }
            Button("trackPurchase") {
                Magnus.trackPurchase(MagnusPurchase(
                    transactionId: UUID().uuidString,
                    productId: "example.monthly",
                    revenue: Decimal(string: "9.99") ?? 0,
                    currency: "USD",
                    isSubscription: true
                ))
            }
        }
        .buttonStyle(.bordered)
        .padding()
        .task {
            let (config, meta) = await Magnus.config()
            title = config.string("title")
            source = meta.source.rawValue
        }
        .onAppear {
            Magnus.ready { idfm = $0.idfm }
        }
    }
}
