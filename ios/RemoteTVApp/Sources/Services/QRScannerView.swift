import AVFoundation
import SwiftUI
import UIKit

/// Camera QR scanner for `rtv://pair?...` pairing codes shown on the TV or hub console (plan 3.1, 7.4, 8.2).
public struct QRScannerSheetView: View {
    public let onScanned: (String) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var cameraPermissionDenied = false
    @State private var scannerError: String?

    public init(onScanned: @escaping (String) -> Void) {
        self.onScanned = onScanned
    }

    public var body: some View {
        NavigationStack {
            ZStack {
                if cameraPermissionDenied {
                    ContentUnavailableView(
                        "Camera Permission Needed",
                        systemImage: "camera.fill",
                        description: Text("Allow camera access in Settings > RemoteTV to scan the hub's QR code, or close this sheet to type the 8-character pairing code.")
                    )
                } else if let scannerError {
                    ContentUnavailableView(
                        "Camera Unavailable",
                        systemImage: "exclamationmark.triangle.fill",
                        description: Text(scannerError)
                    )
                } else {
                    CameraQRPreviewRepresentable(
                        onCodeFound: { code in
                            HapticFeedback.success()
                            onScanned(code)
                            dismiss()
                        },
                        onError: { message in
                            scannerError = message
                        }
                    )
                    .ignoresSafeArea()

                    VStack {
                        Spacer()
                        RoundedRectangle(cornerRadius: 20)
                            .strokeBorder(.white.opacity(0.9), lineWidth: 3)
                            .frame(width: 240, height: 240)
                            .background(.clear)
                        Spacer()
                        Text("Point at the QR code shown on the TV or hub console")
                            .font(.subheadline.weight(.medium))
                            .foregroundStyle(.white)
                            .padding(.horizontal, 16)
                            .padding(.vertical, 10)
                            .background(.black.opacity(0.65), in: Capsule())
                            .padding(.bottom, 32)
                    }
                }
            }
            .navigationTitle("Scan Hub QR")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { dismiss() }
                }
            }
            .task {
                await checkCameraPermission()
            }
        }
    }

    private func checkCameraPermission() async {
        switch AVCaptureDevice.authorizationStatus(for: .video) {
        case .authorized:
            cameraPermissionDenied = false
        case .notDetermined:
            let granted = await AVCaptureDevice.requestAccess(for: .video)
            cameraPermissionDenied = !granted
        case .denied, .restricted:
            cameraPermissionDenied = true
        @unknown default:
            cameraPermissionDenied = true
        }
    }
}

private struct CameraQRPreviewRepresentable: UIViewControllerRepresentable {
    let onCodeFound: (String) -> Void
    let onError: (String) -> Void

    func makeUIViewController(context: Context) -> QRScannerViewController {
        let vc = QRScannerViewController()
        vc.onCodeFound = onCodeFound
        vc.onError = onError
        return vc
    }

    func updateUIViewController(_ uiViewController: QRScannerViewController, context: Context) {}
}

private final class QRScannerViewController: UIViewController, AVCaptureMetadataOutputObjectsDelegate {
    var onCodeFound: ((String) -> Void)?
    var onError: ((String) -> Void)?

    private let captureSession = AVCaptureSession()
    private var previewLayer: AVCaptureVideoPreviewLayer?
    private var didEmit = false

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .black
        configureSession()
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        previewLayer?.frame = view.bounds
    }

    override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        if captureSession.isRunning {
            captureSession.stopRunning()
        }
    }

    private func configureSession() {
        guard let device = AVCaptureDevice.default(for: .video) else {
            onError?("No camera detected on this device. Enter the pairing code manually instead.")
            return
        }

        do {
            let input = try AVCaptureDeviceInput(device: device)
            guard captureSession.canAddInput(input) else {
                onError?("Unable to attach camera input.")
                return
            }
            captureSession.addInput(input)

            let output = AVCaptureMetadataOutput()
            guard captureSession.canAddOutput(output) else {
                onError?("Unable to attach QR metadata output.")
                return
            }
            captureSession.addOutput(output)
            output.setMetadataObjectsDelegate(self, queue: .main)
            output.metadataObjectTypes = [.qr]

            let preview = AVCaptureVideoPreviewLayer(session: captureSession)
            preview.videoGravity = .resizeAspectFill
            preview.frame = view.bounds
            view.layer.addSublayer(preview)
            self.previewLayer = preview

            let session = captureSession
            DispatchQueue.global(qos: .userInitiated).async {
                session.startRunning()
            }
        } catch {
            onError?("Camera setup failed: \(error.localizedDescription)")
        }
    }

    func metadataOutput(
        _ output: AVCaptureMetadataOutput,
        didOutput metadataObjects: [AVMetadataObject],
        from connection: AVCaptureConnection
    ) {
        guard !didEmit,
              let first = metadataObjects.first as? AVMetadataMachineReadableCodeObject,
              let value = first.stringValue,
              !value.isEmpty else {
            return
        }
        didEmit = true
        captureSession.stopRunning()
        onCodeFound?(value)
    }
}
