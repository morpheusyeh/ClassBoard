// 通话视频渲染与协商模型。视图替换或销毁时解除轨道绑定，避免后台持续送帧。
import SwiftUI
import UIKit
import WebRTC

final class NativeVideoHealth: NSObject, RTCVideoRenderer {
    private let lock = NSLock()
    private var lastFrame = ProcessInfo.processInfo.systemUptime

    var stalled: Bool {
        lock.lock()
        defer { lock.unlock() }
        return ProcessInfo.processInfo.systemUptime - lastFrame > 7.5
    }

    func setSize(_ size: CGSize) {}

    func renderFrame(_ frame: RTCVideoFrame?) {
        guard frame != nil else { return }
        lock.lock()
        lastFrame = ProcessInfo.processInfo.systemUptime
        lock.unlock()
    }
}

struct NativeRTCVideo: UIViewRepresentable {
    let track: RTCVideoTrack

    final class Coordinator {
        var track: RTCVideoTrack?
    }

    func makeCoordinator() -> Coordinator { Coordinator() }

    func makeUIView(context: Context) -> RTCMTLVideoView {
        let view = RTCMTLVideoView(frame: .zero)
        view.videoContentMode = .scaleAspectFit
        return view
    }

    func updateUIView(_ view: RTCMTLVideoView, context: Context) {
        let current = context.coordinator.track
        guard current !== track else { return }
        current?.remove(view)
        track.add(view)
        context.coordinator.track = track
    }

    static func dismantleUIView(_ view: RTCMTLVideoView, coordinator: Coordinator) {
        coordinator.track?.remove(view)
    }
}

struct NativeICE: Decodable {
    struct Server: Decodable {
        let urls: [String]
        let username: String?
        let credential: String?

        init(from decoder: Decoder) throws {
            let fields = try decoder.container(keyedBy: CodingKeys.self)
            if let list = try? fields.decode([String].self, forKey: .urls) { urls = list }
            else { urls = [try fields.decode(String.self, forKey: .urls)] }
            username = try fields.decodeIfPresent(String.self, forKey: .username)
            credential = try fields.decodeIfPresent(String.self, forKey: .credential)
        }

        enum CodingKeys: String, CodingKey { case urls, username, credential }
    }
    let iceServers: [Server]
}

struct NativeSignal: Codable {
    let type: String
    var sdp: String? = nil
}
