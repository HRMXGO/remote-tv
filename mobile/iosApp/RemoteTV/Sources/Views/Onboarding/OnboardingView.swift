import RemoteTVCore
import SwiftUI

/// First run for the phone-brain product (addendum 01): find the TV, set two TV settings, answer
/// the soundbar question, press Allow on the TV, optionally set up the gadget. No hub, no account.
struct OnboardingView: View {
    @Environment(BrainController.self) private var brain
    enum Step: Int, CaseIterable { case welcome, findTV, tvSettings, audio, pair, gadget }
    @State private var step: Step = .welcome

    var body: some View {
        NavigationStack {
            VStack {
                ProgressView(value: Double(step.rawValue), total: Double(Step.allCases.count - 1))
                    .padding(.horizontal)
                Group {
                    switch step {
                    case .welcome: welcome
                    case .findTV: FindTVStep { step = .tvSettings }
                    case .tvSettings: tvSettings
                    case .audio: audio
                    case .pair: PairTVStep { step = .gadget }
                    case .gadget: GadgetSetupView(onDone: finish, allowSkip: true)
                    }
                }
                .frame(maxHeight: .infinity)
            }
            .navigationTitle("Set up")
            .rtvInlineTitle()
        }
    }

    private func finish() {
        brain.update { $0.onboarded = true }
    }

    private var welcome: some View {
        VStack(spacing: 18) {
            Image(systemName: "av.remote.fill").font(.system(size: 64)).foregroundStyle(.tint)
            Text("Your phone is the remote").font(.title.bold())
            Text("RemoteTV talks to your Samsung TV over Wi-Fi. The optional RemoteTV gadget, plugged into the TV's USB port, adds a keyboard, a pointer and infrared. Everything runs on this phone: no account and no cloud.")
                .multilineTextAlignment(.center).foregroundStyle(.secondary)
            Text("You need: the TV on, and this phone on the same Wi-Fi.").font(.callout)
            Button("Start") { step = .findTV }.buttonStyle(.borderedProminent).controlSize(.large)
        }
        .padding()
    }

    private var tvSettings: some View {
        VStack(alignment: .leading, spacing: 16) {
            Text("Two TV settings").font(.title2.bold())
            Label {
                VStack(alignment: .leading) {
                    Text("Power On with Mobile").bold()
                    Text("Settings › General › Network › Expert Settings. Lets the phone wake the TV.")
                        .font(.callout).foregroundStyle(.secondary)
                }
            } icon: { Image(systemName: "power") }
            Label {
                VStack(alignment: .leading) {
                    Text("Device Connection Manager › Access Notification").bold()
                    Text("Settings › General › External Device Manager. Set it to “First Time Only” so the TV asks once.")
                        .font(.callout).foregroundStyle(.secondary)
                }
            } icon: { Image(systemName: "bell.badge") }
            Text("Menu names differ a little by model year.").font(.footnote).foregroundStyle(.secondary)
            Spacer()
            Button("Done") { step = .audio }.buttonStyle(.borderedProminent).frame(maxWidth: .infinity)
        }
        .padding()
    }

    private var audio: some View {
        VStack(spacing: 16) {
            Text("Do you use a soundbar or receiver?").font(.title2.bold()).multilineTextAlignment(.center)
            Text("With TV speakers the app can set an exact volume. With a soundbar or receiver it can only step it up or down.")
                .multilineTextAlignment(.center).foregroundStyle(.secondary)
            Button("TV speakers") { brain.update { $0.audioOutput = "tv_speakers" }; step = .pair }
                .buttonStyle(.borderedProminent)
            Button("Soundbar or receiver") { brain.update { $0.audioOutput = "soundbar" }; step = .pair }
                .buttonStyle(.bordered)
        }
        .padding()
    }
}

/// Finds the TV by Bonjour or a typed address, and confirms it is a Samsung TV.
struct FindTVStep: View {
    @Environment(BrainController.self) private var brain
    let onFound: () -> Void
    @State private var browser = TVBrowser()
    @State private var names: [String] = []
    @State private var address = ""
    @State private var probing = false
    @State private var message: String?
    @State private var info: TVDeviceInfo?

    var body: some View {
        Form {
            Section("TVs on this Wi-Fi") {
                if names.isEmpty { HStack { ProgressView(); Text("Looking…").foregroundStyle(.secondary) } }
                ForEach(names, id: \.self) { name in
                    Button(name) { Task { await resolveAndProbe(name) } }
                }
            }
            Section {
                TextField("TV address, e.g. 192.168.1.20", text: $address)
                    .rtvNumbers()
                Button("Use this address") { Task { await probe(address.trimmingCharacters(in: .whitespaces)) } }
                    .disabled(address.isEmpty || probing)
            } header: { Text("Or type its address") } footer: {
                Text("On the TV: Settings › General › Network › Network Status › IP Settings.")
            }
            if let info {
                Section("Found") {
                    LabeledContent("Name", value: info.name)
                    if let m = info.model { LabeledContent("Model", value: m) }
                    LabeledContent("Address", value: info.host)
                    Button("Use this TV") {
                        brain.setTV(host: info.host, mac: info.wifiMac, name: info.name)
                        onFound()
                    }.buttonStyle(.borderedProminent)
                }
            }
            if let message { Section { Text(message).foregroundStyle(.orange) } }
        }
        .onAppear {
            browser.start { event in
                Task { @MainActor in
                    switch event {
                    case .found(let n): names = n
                    case .denied: message = "Allow Local Network for RemoteTV in Settings › Privacy & Security › Local Network, or type the address."
                    case .failed: break
                    }
                }
            }
        }
        .onDisappear { browser.stop() }
    }

    private func resolveAndProbe(_ name: String) async {
        probing = true
        defer { probing = false }
        guard let host = await browser.resolve(serviceName: name) else {
            message = "Could not reach \(name). Type its address instead."
            return
        }
        await probe(host)
    }

    private func probe(_ host: String) async {
        probing = true
        defer { probing = false }
        message = nil
        do {
            info = try await SamsungTVProbe.probe(host: host, restPort: brain.settings.restPort)
        } catch {
            info = nil
            message = "No Samsung TV answered at \(host). Is the TV on and on this Wi-Fi?"
        }
    }
}

/// Pairs the phone with the TV: one Allow prompt on the TV per phone (addendum 01 section 4).
struct PairTVStep: View {
    @Environment(BrainController.self) private var brain
    let onPaired: () -> Void
    @State private var result: PairOutcome?
    @State private var working = false

    var body: some View {
        VStack(spacing: 18) {
            Image(systemName: "tv.badge.wifi").font(.system(size: 56)).foregroundStyle(.tint)
            Text("Allow this phone on the TV").font(.title2.bold())
            Text("Tap Connect, then choose **Allow** on the TV screen with the Samsung remote.")
                .multilineTextAlignment(.center).foregroundStyle(.secondary)
            if working { ProgressView("Waiting for Allow on the TV…") }
            if let r = result {
                Label(r.message, systemImage: r.ok ? "checkmark.circle.fill" : "exclamationmark.triangle.fill")
                    .foregroundStyle(r.ok ? .green : .orange)
            }
            if result?.ok == true {
                Button("Continue", action: onPaired).buttonStyle(.borderedProminent).controlSize(.large)
            } else {
                Button(result == nil ? "Connect" : "Try again") {
                    Task {
                        working = true
                        result = await brain.pairTV()
                        working = false
                    }
                }
                .buttonStyle(.borderedProminent).controlSize(.large).disabled(working)
            }
            if result?.state == .denied {
                Text("The TV refused. On the TV: Settings › General › External Device Manager › Device Connection Manager › Device List, remove RemoteTV, then try again.")
                    .font(.footnote).foregroundStyle(.secondary).multilineTextAlignment(.center)
            }
        }
        .padding()
    }
}
