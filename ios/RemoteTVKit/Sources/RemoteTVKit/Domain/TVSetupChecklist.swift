import Foundation

/// Samsung TV-side configuration checklist shown during onboarding and Settings (plan 3.1 & 10.3).
public struct TVChecklistEntry: Sendable, Equatable, Identifiable {
    public var id: String
    public var title: String
    public var recommendedValue: String
    public var menuPath: String
    public var note: String
    public var isRequiredForBasics: Bool

    public init(
        id: String,
        title: String,
        recommendedValue: String,
        menuPath: String,
        note: String,
        isRequiredForBasics: Bool
    ) {
        self.id = id
        self.title = title
        self.recommendedValue = recommendedValue
        self.menuPath = menuPath
        self.note = note
        self.isRequiredForBasics = isRequiredForBasics
    }
}

public enum TVModelYearGroup: String, CaseIterable, Sendable, Identifiable {
    case y2020_2021 = "2020–2021 (Tizen 5.5–6.0)"
    case y2022_2023 = "2022–2023 (Tizen 6.5–7.0)"
    case y2024Plus = "2024+ (Tizen 8.0+)"

    public var id: String { rawValue }
}

public enum TVSetupChecklist {
    public static func entries(for yearGroup: TVModelYearGroup) -> [TVChecklistEntry] {
        let networkExpertPath: String
        let externalDevicePath: String
        let ecoPath: String
        let pinPath: String

        switch yearGroup {
        case .y2020_2021:
            networkExpertPath = "Settings > General > Network > Expert Settings"
            externalDevicePath = "Settings > General > External Device Manager"
            ecoPath = "Settings > General > Eco Solution"
            pinPath = "Settings > General > System Manager > Change PIN"
        case .y2022_2023:
            networkExpertPath = "All Settings > Connection > Network > Expert Settings"
            externalDevicePath = "All Settings > Connection > External Device Manager"
            ecoPath = "All Settings > General & Privacy > Power and Energy Saving"
            pinPath = "All Settings > General & Privacy > System Manager > Change PIN"
        case .y2024Plus:
            networkExpertPath = "All Settings > Connection > Network > Expert Settings"
            externalDevicePath = "All Settings > Connection > External Device Manager"
            ecoPath = "All Settings > General & Privacy > Power and Energy Saving"
            pinPath = "All Settings > General & Privacy > System Manager > Change PIN"
        }

        return [
            TVChecklistEntry(
                id: "power_on_mobile",
                title: "Power On With Mobile",
                recommendedValue: "ON",
                menuPath: "\(networkExpertPath) > Power On With Mobile",
                note: "Required for Wake-on-LAN and network power control.",
                isRequiredForBasics: true
            ),
            TVChecklistEntry(
                id: "access_notification",
                title: "Access Notification",
                recommendedValue: "First Time Only",
                menuPath: "\(externalDevicePath) > Device Connection Manager > Access Notification",
                note: "Prevents repeated 'Allow' pop-ups on the TV after initial hub pairing.",
                isRequiredForBasics: true
            ),
            TVChecklistEntry(
                id: "ip_remote",
                title: "IP Remote",
                recommendedValue: "ON (if present)",
                menuPath: "\(networkExpertPath) > IP Remote",
                note: "Enables local IP control on models that expose this toggle.",
                isRequiredForBasics: false
            ),
            TVChecklistEntry(
                id: "anynet_cec",
                title: "Anynet+ (HDMI-CEC)",
                recommendedValue: "ON (for HDMI hub / soundbar)",
                menuPath: "\(externalDevicePath) > Anynet+ (HDMI-CEC)",
                note: "Needed for CEC standby/wake and soundbar audio status.",
                isRequiredForBasics: false
            ),
            TVChecklistEntry(
                id: "eco_auto_off",
                title: "Eco & Auto Power Off",
                recommendedValue: "Review / Disable aggressive sleep",
                menuPath: ecoPath,
                note: "Aggressive eco timers can affect wake timing and expected behavior.",
                isRequiredForBasics: false
            ),
            TVChecklistEntry(
                id: "purchase_pin",
                title: "TV Purchase PIN",
                recommendedValue: "ON (Recommended)",
                menuPath: pinPath,
                note: "Protects store purchases from accidental D-pad or keyboard presses.",
                isRequiredForBasics: false
            ),
            TVChecklistEntry(
                id: "router_subnet",
                title: "Router: Static IP & Same Subnet",
                recommendedValue: "DHCP reservation on TV VLAN",
                menuPath: "Router Admin > DHCP Reservations",
                note: "Samsung Smart TVs reject WebSocket connections across subnets or VLANs.",
                isRequiredForBasics: false
            ),
            TVChecklistEntry(
                id: "power_strip",
                title: "Unswitched Power Outlet",
                recommendedValue: "Always powered",
                menuPath: "Wall / surge strip",
                note: "Without standby mains power, nothing can wake the TV.",
                isRequiredForBasics: false
            )
        ]
    }
}
