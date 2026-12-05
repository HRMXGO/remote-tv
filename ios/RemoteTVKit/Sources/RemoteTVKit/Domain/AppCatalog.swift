import Foundation

/// Curated Samsung Smart TV application catalog with candidate app IDs across regions/years
/// (plan 7.5) and merge helper for TV-reported installed apps.
public enum CuratedAppCatalog {
    public static let defaultApps: [TVAppInfo] = [
        TVAppInfo(
            appId: "3201907018807",
            name: "Netflix",
            candidateIds: ["3201907018807", "11101200001"],
            symbolName: "film.fill",
            accentHex: "#E50914"
        ),
        TVAppInfo(
            appId: "111299001912",
            name: "YouTube",
            candidateIds: ["111299001912", "9Ur5IzDKqV.TizenYouTube"],
            symbolName: "play.rectangle.fill",
            accentHex: "#FF0000"
        ),
        TVAppInfo(
            appId: "3201910019365",
            name: "Prime Video",
            candidateIds: ["3201910019365", "3201512006785"],
            symbolName: "play.tv.fill",
            accentHex: "#00A8E1"
        ),
        TVAppInfo(
            appId: "3201901017640",
            name: "Disney+",
            candidateIds: ["3201901017640"],
            symbolName: "sparkles.tv.fill",
            accentHex: "#113CCF"
        ),
        TVAppInfo(
            appId: "3201807016597",
            name: "Apple TV",
            candidateIds: ["3201807016597"],
            symbolName: "appletv.fill",
            accentHex: "#1C1C1E"
        ),
        TVAppInfo(
            appId: "3201601007625",
            name: "Hulu",
            candidateIds: ["3201601007625"],
            symbolName: "tv.fill",
            accentHex: "#1CE783"
        ),
        TVAppInfo(
            appId: "3202301029760",
            name: "Max",
            candidateIds: ["3202301029760", "3201601007230"],
            symbolName: "popcorn.fill",
            accentHex: "#002BE7"
        ),
        TVAppInfo(
            appId: "3201606009684",
            name: "Spotify",
            candidateIds: ["3201606009684"],
            symbolName: "music.note",
            accentHex: "#1DB954"
        ),
        TVAppInfo(
            appId: "3201512006963",
            name: "Plex",
            candidateIds: ["3201512006963"],
            symbolName: "server.rack",
            accentHex: "#E5A00D"
        ),
        TVAppInfo(
            appId: "3201907018784",
            name: "YouTube TV",
            candidateIds: ["3201907018784"],
            symbolName: "dot.radiowaves.left.and.right",
            accentHex: "#CC0000"
        ),
        TVAppInfo(
            appId: "3202004020674",
            name: "Peacock",
            candidateIds: ["3202004020674"],
            symbolName: "theatermasks.fill",
            accentHex: "#F59E0B"
        ),
        TVAppInfo(
            appId: "org.tizen.browser",
            name: "Internet",
            candidateIds: ["org.tizen.browser"],
            symbolName: "globe",
            accentHex: "#2563EB",
            isPointerAware: true
        )
    ]

    public static let defaultInputs: [TVInputItem] = [
        TVInputItem(port: "HDMI1", label: "HDMI 1", symbolName: "cable.connector.horizontal"),
        TVInputItem(port: "HDMI2", label: "HDMI 2", symbolName: "gamecontroller.fill"),
        TVInputItem(port: "HDMI3", label: "HDMI 3", symbolName: "appletv.fill"),
        TVInputItem(port: "HDMI4", label: "HDMI 4", symbolName: "tv.and.mediabox")
    ]

    /// Merges TV/hub-reported installed apps with curated icons & accent colors.
    public static func merge(hubApps: [TVAppInfo]) -> [TVAppInfo] {
        guard !hubApps.isEmpty else { return defaultApps }
        let curatedById = Dictionary(
            uniqueKeysWithValues: defaultApps.flatMap { app in
                app.candidateIds.map { ($0.lowercased(), app) }
            }
        )
        let curatedByName = Dictionary(
            uniqueKeysWithValues: defaultApps.map { ($0.name.lowercased(), $0) }
        )

        return hubApps.map { raw in
            let match = curatedById[raw.appId.lowercased()] ?? curatedByName[raw.name.lowercased()]
            return TVAppInfo(
                appId: raw.appId,
                name: raw.name,
                candidateIds: match?.candidateIds ?? [raw.appId],
                symbolName: match?.symbolName ?? raw.symbolName,
                accentHex: match?.accentHex ?? raw.accentHex,
                isPointerAware: match?.isPointerAware ?? raw.isPointerAware
            )
        }
    }

    /// Resolves a foreground app ID into a human-friendly display name if known.
    public static func displayName(for appIdOrName: String?, apps: [TVAppInfo]) -> String? {
        guard let raw = appIdOrName, !raw.isEmpty else { return nil }
        let lower = raw.lowercased()
        if let match = apps.first(where: {
            $0.appId.lowercased() == lower ||
            $0.name.lowercased() == lower ||
            $0.candidateIds.contains(where: { $0.lowercased() == lower })
        }) {
            return match.name
        }
        return raw
    }
}
