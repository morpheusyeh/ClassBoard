// 原生教师端将学校会话、白板直连和用户界面分开管理。异步回调需保留发起操作时的教室身份。
import SwiftUI
import AppIntents
import Combine
import Security
import CryptoKit
import CoreTransferable
import PhotosUI
import Photos
import ImageIO
import UniformTypeIdentifiers
import UIKit
import AVFoundation
import Speech
import WebRTC
import BackgroundTasks
import UserNotifications

private enum BoardLanguage: String {
    case system, chinese, english

    static let storageKey = "appearance.language"
    static let englishBundle = Bundle.main.path(forResource: "en", ofType: "lproj").flatMap { Bundle(path: $0) }

    var resourceCode: String {
        switch self {
        case .system:
            let preferred = Bundle.main.preferredLocalizations.first ?? Locale.preferredLanguages.first
            return preferred?.lowercased().hasPrefix("zh") == true ? "zh-Hans" : "en"
        case .chinese: return "zh-Hans"
        case .english: return "en"
        }
    }
}

private func boardString(_ key: String, _ arguments: CVarArg...) -> String {
    let preference = UserDefaults.standard.string(forKey: BoardLanguage.storageKey)
    let code = (preference.flatMap { BoardLanguage(rawValue: $0) } ?? .system).resourceCode
    let english = code == "en" ? BoardLanguage.englishBundle : nil
    let text = english?.localizedString(forKey: key, value: key, table: nil) ?? key
    return arguments.isEmpty ? text : String(format: text, locale: Locale(identifier: code), arguments: arguments)
}

private struct BoardError: LocalizedError {
    let message: String
    var errorDescription: String? { message }
    init(_ message: String) { self.message = message }
}

private struct TransferReplyError: LocalizedError {
    let code: Int
    let reply: String
    var errorDescription: String? {
        if code == 415 { return boardString("白板不支持该媒体格式。") }
        if reply == "upload-expired" { return boardString("续传已过期，请重新发送。") }
        if reply == "upload-changed" { return boardString("白板展示已改变，请重新发送。") }
        if reply == "quiet" { return boardString("教室处于免打扰时段。") }
        return boardString("白板未能完成操作，请重试。")
    }
    var retryable: Bool { code == 408 || code == 503 || (code == 409 && reply == "changed") }
}

private enum PreviewFailure: Error {
    case unsupported
    case denied
    case invalidFrame
}

private enum PreviewFrame {
    case image(UIImage, hash: String?)
    case unchanged
    case idle
    case stopped
}

private struct Connection: Codable {
    var base: URL
    var pin: String
    var token: String
    var name: String? = nil
    var alias: String? = nil
    var roomId: String? {
        guard base.scheme == "https", base.path.hasPrefix("/b/") else { return nil }
        let id = String(base.path.dropFirst(3))
        return id.isEmpty ? nil : id
    }
    var serverOrigin: URL? {
        guard base.scheme == "https", let host = base.host else { return nil }
        var origin = URLComponents()
        origin.scheme = "https"
        origin.host = host
        origin.port = base.port
        return origin.url
    }

    var label: String {
        let baseName = alias ?? name ?? roomId ?? boardString("未命名班级")
        if let id = roomId, baseName != id, !baseName.hasSuffix("（\(id)）") {
            return "\(baseName)（\(id)）"
        }
        return baseName
    }

    static func parse(_ address: String, pin input: String) throws -> Self {
        let trimmed = address.trimmingCharacters(in: .whitespacesAndNewlines)
        let text = trimmed.contains("://") ? trimmed : "http://" + trimmed
        if var remote = URLComponents(string: text), remote.scheme == "https",
           let host = remote.host, remote.user == nil, remote.password == nil, remote.query == nil,
           (1...65535).contains(remote.port ?? 443),
           host.split(separator: ".").count == 4, host.split(separator: ".").allSatisfy({ UInt8($0) != nil }),
           (remote.path.isEmpty || remote.path == "/" || remote.path.range(of: "^/b/[a-z0-9][a-z0-9-]{0,30}/?$", options: .regularExpression) != nil) {
            remote.fragment = nil
            if remote.port == 443 { remote.port = nil }
            if remote.path.hasSuffix("/") { remote.path.removeLast() }
            guard let url = remote.url else { throw BoardError(boardString("服务器地址无效。")) }
            return Self(base: url, pin: "", token: "")
        }
        guard let parts = URLComponents(string: text), parts.scheme == "http",
              let host = parts.host, parts.port == nil || parts.port == 18765,
              parts.user == nil, parts.password == nil, parts.query == nil,
              parts.path.isEmpty || parts.path == "/" else {
            throw BoardError(boardString("请填写白板电脑显示的完整地址。"))
        }
        let fields = host.split(separator: ".", omittingEmptySubsequences: false)
        let octets = fields.compactMap { part -> UInt8? in
            guard !part.isEmpty, part.count <= 3, part.utf8.allSatisfy({ (48...57).contains($0) }) else { return nil }
            return UInt8(part)
        }
        guard fields.count == 4, octets.count == 4 else { throw BoardError(boardString("请使用电脑上显示的 IPv4 地址。")) }
        let a = octets[0], b = octets[1]
        guard a == 10 || (a == 172 && (16...31).contains(b)) || (a == 192 && b == 168)
                || (a == 169 && b == 254) || (a == 100 && (64...127).contains(b)) else {
            throw BoardError(boardString("请使用白板的局域网地址或 Tailscale 异地地址。"))
        }
        let pin = input.isEmpty ? parts.fragment ?? "" : input
        guard pin.utf8.count == 8, pin.utf8.allSatisfy({ (48...57).contains($0) }) else {
            throw BoardError(boardString("请输入电脑上的 8 位配对码。"))
        }
        let ip = octets.map { String($0) }.joined(separator: ".")
        guard let base = URL(string: "http://\(ip):18765") else { throw BoardError(boardString("地址无效。")) }
        return Self(base: base, pin: pin, token: "")
    }
}

private struct RoomList: Codable {
    var rooms: [Connection] = []
    var removed: Set<URL> = []
    var aliases: [String: String] = [:]
}
private enum StoredBoard {
    static var query: [String: Any] {
        [kSecClass as String: kSecClassGenericPassword,
         kSecAttrService as String: Bundle.main.bundleIdentifier ?? "ClassBoard",
         kSecAttrAccount as String: "paired-board"]
    }
    static func load() -> RoomList {
        var q = query
        q[kSecReturnData as String] = true
        var item: CFTypeRef?
        guard SecItemCopyMatching(q as CFDictionary, &item) == errSecSuccess,
              let data = item as? Data else { return RoomList() }
        if let list = try? JSONDecoder().decode(RoomList.self, from: data) { return list }
        if let rooms = try? JSONDecoder().decode([Connection].self, from: data) { return RoomList(rooms: rooms) }
        if let old = try? JSONDecoder().decode(Connection.self, from: data) { return RoomList(rooms: [old]) }
        return RoomList()
    }
    static func save(_ connection: [Connection], removed: Set<URL>, aliases: [String: String]) -> Bool {
        guard let data = try? JSONEncoder().encode(RoomList(rooms: connection, removed: removed, aliases: aliases)) else { return false }
        let values: [String: Any] = [kSecValueData as String: data,
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly]
        let result = SecItemUpdate(query as CFDictionary, values as CFDictionary)
        if result == errSecItemNotFound {
            return SecItemAdd(query.merging(values) { _, value in value } as CFDictionary, nil) == errSecSuccess
        }
        return result == errSecSuccess
    }
    // 升级旧版钥匙串条目的访问级别，使锁屏状态下后台刷新也能读取学校令牌。
    static func migrateAccessibilityIfNeeded() {
        let values: [String: Any] = [kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly]
        _ = SecItemUpdate(query as CFDictionary, values as CFDictionary)
    }
    static func clear() { SecItemDelete(query as CFDictionary) }
}

private final class NoRedirect: NSObject, URLSessionTaskDelegate {
    func urlSession(_ session: URLSession, task: URLSessionTask,
                    willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest,
                    completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}

@MainActor private final class LocalBoardRoute {
    static let revisionBase = 1_000_000_000
    let id: String
    let key: SymmetricKey
    let expires: TimeInterval
    let account: String
    var address: URL?
    var sequence = 0

    init(id: String, key: Data, account: String) {
        self.id = id
        self.account = account
        self.key = SymmetricKey(data: key)
        expires = ProcessInfo.processInfo.systemUptime + 23
    }

    static func hex(_ data: some Sequence<UInt8>) -> String {
        data.map { String(format: "%02x", $0) }.joined()
    }

    func exchange(using session: URLSession, address: URL, action: String, body: Data,
                  revision: Int?, timeout: TimeInterval) async throws -> (Data, Int) {
        sequence += 1
        let serial = sequence
        let prefix = "request|\(id)|\(serial)|\(action)|\(revision ?? -1)|"
        let authentication = HMAC<SHA256>.authenticationCode(
            for: Data((prefix + Self.hex(SHA256.hash(data: body))).utf8), using: key
        )
        var request = URLRequest(url: address.appendingPathComponent("api").appendingPathComponent(action),
                                 cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: timeout)
        request.httpMethod = "POST"
        request.httpBody = body
        request.allowsCellularAccess = false
        request.setValue("1", forHTTPHeaderField: "X-Board-Client")
        request.setValue(id, forHTTPHeaderField: "X-Lan-Grant")
        request.setValue(String(serial), forHTTPHeaderField: "X-Lan-Sequence")
        request.setValue(Self.hex(authentication), forHTTPHeaderField: "X-Lan-Mac")
        if let revision { request.setValue(String(revision), forHTTPHeaderField: "X-Board-Revision") }
        let (data, response) = try await session.data(for: request)
        guard let http = response as? HTTPURLResponse,
              let proof = http.value(forHTTPHeaderField: "X-Lan-Mac"),
              let signature = Self.decodeHex(proof), signature.count == 32 else {
            throw BoardError(boardString("局域网连接已失效。请重试。"))
        }
        let signed = "response|\(id)|\(serial)|\(http.statusCode)|" + Self.hex(SHA256.hash(data: data))
        guard HMAC<SHA256>.isValidAuthenticationCode(signature, authenticating: Data(signed.utf8), using: key) else {
            throw BoardError(boardString("局域网连接已失效。请重试。"))
        }
        return (data, http.statusCode)
    }

    static func decodeHex(_ text: String) -> Data? {
        let characters = Array(text.utf8)
        guard characters.count.isMultiple(of: 2) else { return nil }
        var bytes = Data()
        for index in stride(from: 0, to: characters.count, by: 2) {
            let pair = String(decoding: characters[index..<index+2], as: UTF8.self)
            guard let byte = UInt8(pair, radix: 16) else { return nil }
            bytes.append(byte)
        }
        return bytes
    }
}

@MainActor private final class BoardControl: ObservableObject {
    @Published var connection: Connection?
    @Published var rooms: [Connection] = []
    @Published var nickname = ""
    @Published var username = ""
    @Published var password = ""
    private var aliases: [String: String]
    private var removed: Set<URL>
    init() {
        let seconds = UserDefaults.standard.integer(forKey: Self.expiryKey)
        expiry = [0, 60, 600, 3600, 86400].contains(seconds) ? seconds : 0
        let saved = StoredBoard.load()
        StoredBoard.migrateAccessibilityIfNeeded()
        aliases = saved.aliases
        removed = saved.removed
        let list = saved.rooms
        rooms = list
        connection = list.first(where: { $0.base.absoluteString == UserDefaults.standard.string(forKey: "classboard.active") }) ?? list.first
    }
    func choose(_ room: Connection?) {
        connection = room; password = ""; pin = ""; address = ""; nickname = ""; status = ""; text = ""
        UserDefaults.standard.set(room?.base.absoluteString, forKey: "classboard.active")
    }
    func signOut() throws {
        guard let room = connection, let origin = room.serverOrigin else { return }
        let signedOut = rooms.filter { $0.serverOrigin == origin && $0.token == room.token }
        let remaining = rooms.filter { $0.serverOrigin != origin || $0.token != room.token }
        guard StoredBoard.save(remaining, removed: removed, aliases: aliases) else {
            throw BoardError(boardString("无法保存到本机，请重试。"))
        }
        for item in signedOut {
            localProbes.removeValue(forKey: item.base)?.cancel()
            localRoutes[item.base] = nil
            nextLocalProbe[item.base] = nil
            UserDefaults.standard.removeObject(forKey: "classboard.inbox.latest." + item.base.absoluteString)
        }
        rooms = remaining
        choose(nil)
        username = ""
        address = origin.absoluteString
        var request = URLRequest(url: origin.appendingPathComponent("account/logout"), timeoutInterval: 8)
        request.httpMethod = "POST"
        request.setValue("1", forHTTPHeaderField: "X-Board-Client")
        request.setValue(room.token, forHTTPHeaderField: "X-Board-Key")
        Task { _ = try? await network.data(for: request) }
    }

    func rename(_ base: URL, to input: String) throws {
        let value = input.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !value.isEmpty && value.count <= 40 else { throw BoardError(boardString("请输入 1 至 40 个字的班级名称。")) }
        guard let i = rooms.firstIndex(where: { $0.base == base }) else { throw BoardError(boardString("找不到这个班级。")) }
        var next = rooms
        next[i].alias = value
        var names = aliases
        names[base.absoluteString] = value
        guard StoredBoard.save(next, removed: removed, aliases: names) else { throw BoardError(boardString("无法保存到本机，请重试。")) }
        aliases = names
        rooms = next
        if connection?.base == base { connection = next[i] }
    }
    func forget(_ base: URL) throws {
        let next = rooms.filter { $0.base != base }
        var hidden = removed
        if base.scheme == "https" { hidden.insert(base) }
        var names = aliases
        names.removeValue(forKey: base.absoluteString)
        guard StoredBoard.save(next, removed: hidden, aliases: names) else { throw BoardError(boardString("无法保存到本机，请重试。")) }
        aliases = names
        removed = hidden
        rooms = next
        localRoutes[base] = nil
        localProbes.removeValue(forKey: base)?.cancel()
        if connection?.base == base { choose(next.first) }
    }
    @Published var address = ""
    @Published var pin = ""
    private static let expiryKey = "teacher.delivery.expiry"
    @Published var expiry: Int {
        didSet { UserDefaults.standard.set(expiry, forKey: Self.expiryKey) }
    }
    @Published var text = ""
    @Published var status = "" { didSet { statusTone = .progress } }
    @Published private(set) var statusTone: BoardNoticeTone = .progress
    @Published var busy = false
    private var operation: Task<Void, Never>?
    private var generation = 0
    private let network = URLSession(configuration: .ephemeral, delegate: NoRedirect(), delegateQueue: nil)

    private var localRoutes: [URL: LocalBoardRoute] = [:]
    private var nextLocalProbe: [URL: TimeInterval] = [:]
    private var localProbes: [URL: Task<LocalBoardRoute?, Never>] = [:]
    private lazy var localNetwork: URLSession = {
        let config = URLSessionConfiguration.ephemeral
        config.allowsCellularAccess = false
        config.timeoutIntervalForResource = 12
        return URLSession(configuration: config, delegate: NoRedirect(), delegateQueue: nil)
    }()

    // 同网探测只提供候选地址。校验临时授权后才能复用连接，学校令牌不应直接交给候选地址。
    private func localRoute(for room: Connection) async -> LocalBoardRoute? {
        guard room.base.scheme == "https", !room.token.isEmpty,
              rooms.contains(where: { $0.base == room.base && $0.token == room.token }) else { return nil }
        let tick = ProcessInfo.processInfo.systemUptime
        if let cached = localRoutes[room.base], cached.account == room.token, cached.expires > tick { return cached }
        if let running = localProbes[room.base] {
            let result = await running.value
            return result?.account == room.token ? result : nil
        }
        guard tick >= nextLocalProbe[room.base, default: 0] else { return nil }
        let probe = Task { @MainActor in await probeLocalRoute(room) }
        localProbes[room.base] = probe
        let result = await probe.value
        localProbes[room.base] = nil
        guard rooms.contains(where: { $0.base == room.base && $0.token == room.token }) else { return nil }
        localRoutes[room.base] = result
        nextLocalProbe[room.base] = ProcessInfo.processInfo.systemUptime + (result == nil ? 12 : 0)
        return result
    }

    private func probeLocalRoute(_ room: Connection) async -> LocalBoardRoute? {
        var request = URLRequest(url: room.base.appendingPathComponent("api").appendingPathComponent("plan"), timeoutInterval: 2)
        request.httpMethod = "POST"
        request.httpBody = Data("lan1".utf8)
        request.setValue("1", forHTTPHeaderField: "X-Board-Client")
        request.setValue(room.token, forHTTPHeaderField: "X-Board-Key")
        guard let (data, response) = try? await network.data(for: request),
              (response as? HTTPURLResponse)?.statusCode == 200 else { return nil }
        let fields = String(decoding: data, as: UTF8.self).split(separator: "|")
        guard fields.count >= 4, fields[0] == "L1", fields[1].count == 32, fields[2].count == 64,
              LocalBoardRoute.decodeHex(String(fields[1])) != nil,
              let key = LocalBoardRoute.decodeHex(String(fields[2])) else { return nil }
        let grant = LocalBoardRoute(id: String(fields[1]), key: key, account: room.token)
        for host in fields.dropFirst(3).prefix(4) {
            guard let candidate = try? Connection.parse(String(host), pin: "00000000"),
                  candidate.base.scheme == "http", candidate.base.host?.hasPrefix("100.") == false else { continue }
            let check = try? await grant.exchange(using: localNetwork, address: candidate.base, action: "status",
                                                   body: Data(), revision: nil, timeout: 0.4)
            if check?.1 == 200 {
                grant.address = candidate.base
                return grant
            }
        }
        return nil
    }

    private func invalidateLocalRoute(_ room: Connection) {
        localRoutes[room.base] = nil
        nextLocalProbe[room.base] = ProcessInfo.processInfo.systemUptime + 4
    }

    private func advanceLocalRevision(_ data: Data) -> Data {
        let parts = String(decoding: data, as: UTF8.self).split(separator: "|")
        guard parts.count == 2, ["idle", "text", "read", "photo", "audio"].contains(String(parts[0])),
              let revision = Int(parts[1]) else { return data }
        return Data("\(parts[0])|\(revision + LocalBoardRoute.revisionBase)".utf8)
    }

    func supportsLocalFiles(_ room: Connection) async -> Bool {
        if room.base.scheme != "https" { return true }
        return (try? await classroomFile(room, "filefeatures", local: true)) == "file1"
    }

    func classroomFile(_ room: Connection, _ action: String, _ text: String = "",
                       revision: Int? = nil, payload: Data? = nil, local: Bool) async throws -> String {
        guard local, room.base.scheme == "https" else {
            return try await call(room, action, text, revision: revision, payload: payload,
                                  observing: true, allowLocal: false)
        }
        guard let grant = await localRoute(for: room), let address = grant.address else {
            throw BoardError(boardString("局域网连接已失效。请重试。"))
        }
        let (response, code) = try await grant.exchange(using: localNetwork, address: address, action: action,
                                                       body: payload ?? Data(text.utf8), revision: revision, timeout: 10)
        let value = String(decoding: response, as: UTF8.self)
        guard code == 200 else {
            switch value {
            case "file-name": throw BoardError(boardString("文件名不适用于 Windows，请重命名后再发送。"))
            case "file-busy": throw BoardError(boardString("这个教室还有文件等待保存，请稍后重试。"))
            case "storage": throw BoardError(boardString("白板无法保存文件，请检查磁盘空间和文件夹权限。"))
            default: throw BoardError(boardString("白板未能完成操作，请重试。"))
            }
        }
        return value
    }

    func barkSettings(_ room: Connection, command: String) async throws -> Bool {
        guard room.base.scheme == "https", !room.token.isEmpty,
              var origin = URLComponents(url: room.base, resolvingAgainstBaseURL: false) else {
            throw BoardError(boardString("请先登录学校教师账号。"))
        }
        origin.path = "/account/bark"
        guard let url = origin.url else { throw BoardError(boardString("服务器地址无效。")) }
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 10)
        request.httpMethod = "POST"
        request.httpBody = Data(command.utf8)
        request.setValue("1", forHTTPHeaderField: "X-Board-Client")
        request.setValue(room.token, forHTTPHeaderField: "X-Board-Key")
        let (data, response) = try await network.data(for: request)
        try Task.checkCancellation()
        switch (response as? HTTPURLResponse)?.statusCode {
        case 200:
            switch String(decoding: data, as: UTF8.self) {
            case "enabled": return true
            case "disabled": return false
            default: break
            }
        case 400: throw BoardError(boardString("Bark 推送地址无效。"))
        case 403: throw BoardError(boardString("请重新登录学校账号。"))
        case 404: throw BoardError(boardString("请更新学校服务器以启用 Bark。"))
        default: break
        }
        throw BoardError(boardString("无法读取或保存 Bark 设置。"))
    }

    func call(_ board: Connection, _ action: String, _ text: String = "", revision: Int? = nil, payload: Data? = nil, channel: String = "api", observing: Bool = false,
              allowLocal: Bool = true) async throws -> String {
        let data = try await exchange(board, action, text, revision: revision, payload: payload,
                                      channel: channel, observing: observing, allowLocal: allowLocal)
        return String(decoding: data, as: UTF8.self)
    }

    func openPhotoSocket(_ room: Connection) -> URLSessionWebSocketTask? {
        guard room.base.scheme == "https",
              var components = URLComponents(url: room.base.appendingPathComponent("api").appendingPathComponent("photo-ws"),
                                             resolvingAgainstBaseURL: false) else { return nil }
        components.scheme = "wss"
        guard let url = components.url else { return nil }
        var request = URLRequest(url: url, timeoutInterval: 4)
        request.setValue(room.token, forHTTPHeaderField: "X-Board-Key")
        let socket = network.webSocketTask(with: request)
        socket.resume()
        return socket
    }

    func previewFrame(for room: Connection, hash: String?, original: Bool) async throws -> PreviewFrame {
        let remote = room.base.scheme == "https"
        if remote, let hash {
            let data = try await exchange(room, "plan", (original ? "hdframe3|" : "hdframe2|") + hash, observing: true, preview: true)
            if data == Data("F3|same".utf8) { return .unchanged }
            if data == Data("F3|stopped".utf8) { return .stopped }
            guard data.starts(with: "F3|".utf8) else { throw PreviewFailure.unsupported }
            guard data.count > 12, data.count - 12 <= 1572864, data[11] == 124 else {
                throw PreviewFailure.invalidFrame
            }
            let bytes = data[3..<11]
            guard bytes.allSatisfy({ (48...57).contains($0) || (97...102).contains($0) }),
                  let image = decodePreviewJPEG(Data(data.dropFirst(12)), original: original) else {
                throw PreviewFailure.invalidFrame
            }
            return .image(image, hash: String(decoding: bytes, as: UTF8.self))
        }

        let data = try await exchange(room, "plan", remote ? "hdframe" : "display", observing: true, preview: true)
        if data == Data("F2|stopped".utf8) { return .stopped }
        if data == Data("F1|idle".utf8) { return .idle }
        let prefix = remote ? "F2|/9j/" : "F1|/9j/"
        guard data.count <= 2097155, data.starts(with: prefix.utf8),
              let jpeg = Data(base64Encoded: Data(data.dropFirst(3))),
              let image = UIImage(data: jpeg) else { throw PreviewFailure.invalidFrame }
        return .image(image, hash: nil)
    }

    private func decodePreviewJPEG(_ data: Data, original: Bool) -> UIImage? {
        guard let source = CGImageSourceCreateWithData(data as CFData, nil),
              let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [String: Any],
              let width = properties[kCGImagePropertyPixelWidth as String] as? Int,
              let height = properties[kCGImagePropertyPixelHeight as String] as? Int else { return nil }
        let limit = original ? 8192 : 1920
        guard (1...limit).contains(width), (1...limit).contains(height), width * height <= 9_000_000 else { return nil }
        return UIImage(data: data)
    }

    private func exchange(_ board: Connection, _ action: String, _ text: String, revision: Int? = nil,
                          payload: Data? = nil, channel: String = "api", observing: Bool,
                          preview: Bool = false, allowLocal: Bool = true) async throws -> Data {
        if allowLocal, channel == "api", board.base.scheme == "https" {
            let localRevision = revision.map { $0 >= LocalBoardRoute.revisionBase } ?? false
            let body = payload ?? Data(text.utf8)
            let isUpload = action == "scene" && body.first == 85
            let eligible = localRevision || (revision == nil && [
                "status", "plan", "scene", "addtask", "hide", "receiptdetails"
            ].contains(action))
            if eligible {
                if let grant = await localRoute(for: board), let address = grant.address {
                    let route = action == "receiptdetails" ? "plan" : action
                    let localBody = action == "receiptdetails" ? Data("receipts2".utf8) : body
                    let localRev = revision.map { $0 - LocalBoardRoute.revisionBase }
                    let result: (Data, Int)?
                    do {
                        result = try await grant.exchange(using: localNetwork, address: address, action: route,
                                                          body: localBody, revision: localRev, timeout: observing ? 3 : 10)
                    } catch {
                        try Task.checkCancellation()
                        invalidateLocalRoute(board)
                        if action != "status" && !preview && !isUpload {
                            throw BoardError(boardString("局域网连接已失效。请重试。"))
                        }
                        result = nil
                    }
                    if let (data, code) = result {
                        if code == 200 { return action == "status" || action == "scene" ? advanceLocalRevision(data) : data }
                        if isUpload { throw TransferReplyError(code: code, reply: String(decoding: data, as: UTF8.self)) }
                        if preview && code == 403 { throw PreviewFailure.denied }
                        if code == 403 && data == Data("remote-stopped".utf8) {
                            throw BoardError(boardString("白板端已停止远程桌面操控。"))
                        }
                        if action == "receiptdetails" && (code == 400 || code == 404) {
                            throw DetailedPlaybackHistoryUnavailable()
                        }
                        throw BoardError(code == 409 ? boardString("画面刚刚改变，请再点一次。") :
                                         boardString("白板未能完成操作，请重试。"))
                    }
                }
                if localRevision { throw BoardError(boardString("局域网连接已失效。请重试。")) }
            }
        }
        let url = board.base.appendingPathComponent(channel).appendingPathComponent(action)
        var req = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: action == "inboximage" ? 60 : action.hasPrefix("file") ? 30 : observing ? (action == "scene" ? 10 : 4) : 20)
        req.httpMethod = "POST"
        req.httpBody = payload ?? Data(text.utf8)
        req.setValue("1", forHTTPHeaderField: "X-Board-Client")
        req.setValue(payload == nil ? "text/plain; charset=utf-8" : "application/octet-stream", forHTTPHeaderField: "Content-Type")
        if !board.token.isEmpty { req.setValue(board.token, forHTTPHeaderField: "X-Board-Key") }
        if let revision { req.setValue(String(revision), forHTTPHeaderField: "X-Board-Revision") }
        try Task.checkCancellation()
        let (data, response) = try await network.data(for: req)
        try Task.checkCancellation()
        let code = (response as? HTTPURLResponse)?.statusCode
        if code == 200 { return data }
        if preview && code == 403 { throw PreviewFailure.denied }
        if preview && (text.hasPrefix("hdframe2|") || text.hasPrefix("hdframe3|")) && (code == 400 || code == 404) {
            throw PreviewFailure.unsupported
        }
        let reply = String(decoding: data, as: UTF8.self)
        if action == "scene", payload?.first == 85, let code {
            throw TransferReplyError(code: code, reply: reply)
        }
        if (code == 400 || code == 404) && (action == "receiptdetails" || (action == "plan" && (text == "receipts2" || text.hasPrefix("receipts2|")))) {
            throw DetailedPlaybackHistoryUnavailable()
        }
        switch code {
        case 400 where reply == "file-name": throw BoardError(boardString("文件名不适用于 Windows，请重命名后再发送。"))
        case 409 where reply == "file-busy": throw BoardError(boardString("这个教室还有文件等待保存，请稍后重试。"))
        case 404 where reply == "source-missing": throw InboxReplySourceExpired()
        case 404 where action == "replydisplay": throw BoardError(boardString("请先更新学校服务器，以记录全屏回复。"))
        case 409 where reply == "reply-in-progress": throw BoardError(boardString("正在等待白板确认，请稍后查看回复记录。"))
        case 503 where reply == "reply-record": throw BoardError(boardString("白板已展示，回复记录暂未保存。"))
        case 404 where action == "filebegin":
            throw BoardError(board.base.scheme == "https" ? boardString("学校服务器需要更新后才能发送文件。") :
                             boardString("请更新白板程序后再走局域网发送文件。"))
        case 404 where action == "filestatus": throw BoardError(boardString("服务器已没有这条送达记录，请到白板下载文件夹核对。"))
        case 403 where reply == "remote-stopped":
            throw BoardError(boardString("白板端已停止远程桌面操控。"))
        case 403:
            if !observing && action != "pair" { rooms.removeAll { $0.base == board.base }; _ = StoredBoard.save(rooms, removed: removed, aliases: aliases); if connection?.base == board.base { choose(nil); address = board.base.absoluteString } }
            if board.base.scheme == "https" { throw BoardError(boardString("登录失效或教室授权已撤销，请重新登录。")) }
            throw BoardError(action == "pair" ? boardString("配对码有误，请核对 8 位数字。") : boardString("接收端的配对已失效，请重新配对。"))
        case 409 where reply == "quiet": throw BoardError(boardString("教室处于免打扰时段。"))
        case 409 where reply == "plan-changed": throw BoardError(boardString("其他教师刚修改了队列或设置，请刷新后重试。"))
        case 409: throw BoardError(boardString("画面刚刚改变，请再点一次。"))
        case 429: throw BoardError(boardString("配对尝试太多，请稍后再试。"))
        case 503 where reply == "offline": throw BoardError(boardString("本教室白板离线，消息未发送。"))
        case 503 where reply == "unconfirmed": throw BoardError(boardString("未收到白板确认，请先查看状态。"))
        case 503 where reply == "input-blocked": throw BoardError(boardString("Windows 拒绝了这次操作。请检查白板是否处于锁屏或管理员窗口。"))
        case 503 where reply == "sound": throw BoardError(boardString("请在 Windows 声音设置中选择白板扬声器或 HDMI 输出。"))
        case 503 where reply == "voice": throw BoardError(boardString("请在白板点“测试中文朗读”，检查是否安装了中文文本转语音。"))
        default: throw BoardError(boardString("白板未能完成操作，请重试。"))
        }
    }

    private func perform(_ work: @escaping @MainActor () async throws -> String) {
        operation?.cancel()
        generation += 1
        let id = generation
        busy = true
        operation = Task {
            do {
                let result = try await work()
                if id == generation {
                    status = result
                    statusTone = result == boardString("已加入有效期队列。") ? .progress : .success
                }
            } catch {
                if id == generation {
                    status = (error as? BoardError)?.message ?? boardString("无法连接当前教室，请检查服务器地址、手机网络和电脑接收端。")
                    statusTone = .error
                }
            }
            if id == generation { busy = false; operation = nil }
        }
    }

    private func parseRooms(_ rows: String, origin: URL, token: String) -> [Connection] {
        return rows.split(separator: "\n").compactMap { row -> Connection? in
            let fields = row.split(separator: "\t", maxSplits: 1)
            guard fields.count == 2, String(fields[0]).range(of: "^[a-z0-9][a-z0-9-]{0,30}$", options: .regularExpression) != nil else { return nil }
            let base = origin.appendingPathComponent("b").appendingPathComponent(String(fields[0]))
            return Connection(base: base, pin: "", token: token, name: String(fields[1]), alias: aliases[base.absoluteString])
        }
    }

    // nil means a legacy server. A failed request must not advance any cursors.
    private var retryInboxHeads: [URL: Date] = [:]
    // 旧服务返回 404 时暂时跳过汇总接口。其他网络错误不能当作空收件箱，否则会丢失补读位置。
    func inboxHeads(for room: Connection) async throws -> [String: Int64]? {
        guard let origin = room.serverOrigin, (retryInboxHeads[origin] ?? .distantPast) <= Date() else { return nil }
        var request = URLRequest(url: origin.appendingPathComponent("account/inbox-heads"), timeoutInterval: 4)
        request.httpMethod = "POST"
        request.setValue("1", forHTTPHeaderField: "X-Board-Client")
        request.setValue(room.token, forHTTPHeaderField: "X-Board-Key")
        let (data, response) = try await network.data(for: request)
        try Task.checkCancellation()
        let code = (response as? HTTPURLResponse)?.statusCode
        if code == 404 {
            retryInboxHeads[origin] = Date().addingTimeInterval(300)
            return nil
        }
        guard code == 200 else { throw BoardError(boardString("无法读取授权教室。")) }
        var heads: [String: Int64] = [:]
        for row in String(decoding: data, as: UTF8.self).split(separator: "\n") {
            let fields = row.split(separator: "\t")
            guard fields.count == 2, let seq = Int64(fields[1]), seq >= 0 else { return nil }
            heads[String(fields[0])] = seq
        }
        return heads
    }

    func inboxRooms(for room: Connection) async throws -> [Connection] {
        let origin = room.base.deletingLastPathComponent().deletingLastPathComponent()
        var req = URLRequest(url: origin.appendingPathComponent("account/rooms"))
        req.httpMethod = "POST"
        req.setValue("1", forHTTPHeaderField: "X-Board-Client")
        req.setValue(room.token, forHTTPHeaderField: "X-Board-Key")
        let (data, response) = try await network.data(for: req)
        guard (response as? HTTPURLResponse)?.statusCode == 200 else { throw BoardError(boardString("无法读取授权教室。")) }
        return parseRooms(String(decoding: data, as: UTF8.self), origin: origin, token: room.token)
    }

    // 判断汇总结果中是否出现本机尚未收录且未被手动移除的新授权教室。
    func hasNewAuthorizedRooms(in heads: [String: Int64], for source: Connection) -> Bool {
        guard let origin = source.serverOrigin else { return false }
        let existing = Set(rooms.map(\.base))
        return heads.keys.contains { id in
            let url = origin.appendingPathComponent("b").appendingPathComponent(id)
            return !existing.contains(url) && !removed.contains(url)
        }
    }

    // 自动增量追加学校账号新授权的教室，不切换当前班级、不恢复本机已手动移除的班级。
    func syncNewAuthorizedRooms(for source: Connection) async {
        guard source.roomId != nil, !source.token.isEmpty else { return }
        // 请求期间可能已退出或切换账号。只允许仍在本机的同一学校会话写回，不能恢复旧凭据。
        guard let allowed = try? await inboxRooms(for: source), !Task.isCancelled,
              rooms.contains(where: { $0.serverOrigin == source.serverOrigin && $0.token == source.token }) else { return }
        let existing = Set(rooms.map(\.base))
        let additions = allowed.filter { !existing.contains($0.base) && !removed.contains($0.base) }
        guard !additions.isEmpty else { return }
        let updated = rooms + additions
        guard StoredBoard.save(updated, removed: removed, aliases: aliases) else { return }
        rooms = updated
    }

    // 回到前台时按学校会话逐一检查并增量同步新增授权教室。
    func syncAllAuthorizedRooms() async {
        let schoolRooms = rooms.filter { $0.roomId != nil && !$0.token.isEmpty }
        let groups = Dictionary(grouping: schoolRooms) { [$0.serverOrigin?.absoluteString ?? "", $0.token] }
        for group in groups.values {
            guard !Task.isCancelled, let source = group.first else { return }
            await syncNewAuthorizedRooms(for: source)
        }
    }

    private func loginToServer(_ entered: Connection) async throws -> String {
        guard var components = URLComponents(url: entered.base, resolvingAgainstBaseURL: false) else { throw BoardError(boardString("地址无效。")) }
        components.path = ""
        guard let origin = components.url else { throw BoardError(boardString("地址无效。")) }
        func exchange(_ action: String, _ body: String, _ token: String = "") async throws -> String {
            var req = URLRequest(url: origin.appendingPathComponent("account").appendingPathComponent(action))
            req.timeoutInterval = 20
            req.httpMethod = "POST"
            req.httpBody = Data(body.utf8)
            req.setValue("1", forHTTPHeaderField: "X-Board-Client")
            req.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
            if !token.isEmpty { req.setValue(token, forHTTPHeaderField: "X-Board-Key") }
            let (data, response) = try await network.data(for: req)
            guard (response as? HTTPURLResponse)?.statusCode == 200 else { throw BoardError(boardString("登录失败，请核对账号、密码或稍后重试。")) }
            return String(decoding: data, as: UTF8.self)
        }
        let safe = CharacterSet(charactersIn: "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-._~")
        guard let user = username.trimmingCharacters(in: .whitespacesAndNewlines).addingPercentEncoding(withAllowedCharacters: safe),
              let secret = password.addingPercentEncoding(withAllowedCharacters: safe) else { throw BoardError(boardString("账号或密码无效。")) }
        let token = try await exchange("login", "user="+user+"&password="+secret)
        guard token.range(of: "^[0-9a-f]{32}$", options: .regularExpression) != nil else { throw BoardError(boardString("登录响应无效。")) }
        password = ""
        let rows = try await exchange("rooms", "", token)
        let allowed = parseRooms(rows, origin: origin, token: token)
        guard !allowed.isEmpty else { throw BoardError(boardString("请让管理员给这个账号分配教室。")) }
        let explicit = entered.base.path.hasPrefix("/b/")
        if explicit && !allowed.contains(where: { $0.base == entered.base }) { throw BoardError(boardString("账号没有这间教室的权限。")) }
        let visible = allowed.filter { !removed.contains($0.base) || (explicit && $0.base == entered.base) }
        let previous = UserDefaults.standard.string(forKey: "classboard.active")
        let selected = explicit ? visible.first { $0.base == entered.base } : (visible.first { $0.base.absoluteString == previous } ?? visible.first)
        if explicit { removed.remove(entered.base) }
        rooms.removeAll { $0.base.scheme == "https" && $0.base.host == origin.host && ($0.base.port ?? 443) == (origin.port ?? 443) }
        rooms.append(contentsOf: visible)
        choose(selected)
        let saved = StoredBoard.save(rooms, removed: removed, aliases: aliases)
        if selected == nil { return boardString("已移除本服务器的班级。可扫描班级二维码或输入完整班级地址重新添加。") }
        return saved ? boardString("已登录，授权教室已载入。") : boardString("已登录，本次连接可用。")
    }
    func scanned(_ result: Result<String, BoardError>) {
        do {
            let raw = try result.get()
            guard raw.hasPrefix("https://") || raw.hasPrefix("http://") else { throw BoardError(boardString("请扫描白板接收端显示的教室二维码。")) }
            let target = try Connection.parse(raw, pin: "")
            if let saved = rooms.first(where: { $0.base == target.base && (target.base.scheme == "https" || $0.pin == target.pin) }) {
                choose(saved)
                status = boardString("已切换到扫描的教室。")
            } else {
                choose(nil)
                address = target.base.absoluteString
                pin = target.pin
                status = target.base.scheme == "https" ? boardString("已识别教室地址，请输入手机账号和密码。") : boardString("已识别地址和配对码，请点连接。")
            }
        } catch { status = (error as? BoardError)?.message ?? boardString("未能识别白板二维码。") }
    }

    func pair() {
        perform {
            var board = try Connection.parse(self.address, pin: self.pin)
            if board.base.scheme == "https" { return try await self.loginToServer(board) }
            board.token = try await self.call(board, "pair", board.pin)
            guard board.token.utf8.count == 32,
                  board.token.utf8.allSatisfy({ (48...57).contains($0) || (97...102).contains($0) }) else {
                throw BoardError(boardString("未收到有效配对确认。"))
            }
            if !self.nickname.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { board.name = self.nickname }
            board.alias = self.aliases[board.base.absoluteString]
            self.rooms.removeAll { $0.base == board.base }; self.rooms.append(board)
            self.choose(board)
            return StoredBoard.save(self.rooms, removed: self.removed, aliases: self.aliases) ? boardString("已配对。") : boardString("已配对，本次连接可用。")
        }
    }

    // 上传编号标识同一次投递。切换传输路径后按白板确认的位置续传，避免重复展示。
    private func uploadMedia(_ room: Connection, type: UInt8, payload: Data) async throws {
        guard !payload.isEmpty, payload.count <= 64 * 1024 * 1024 else {
            throw BoardError(boardString("白板未能完成操作，请重试。"))
        }
        var id = UUID().uuid
        let identifier = withUnsafeBytes(of: &id) { Data($0) }
        func packet(_ phase: UInt8, _ offset: Int, _ length: Int) -> Data {
            var data = Data([85, phase, type]) + identifier
            for count in [payload.count, offset] {
                var wire = UInt32(count).littleEndian
                withUnsafeBytes(of: &wire) { data.append(contentsOf: $0) }
            }
            if length > 0 { data.append(payload.subdata(in: offset..<offset+length)) }
            return data
        }
        func send(_ data: Data) async throws -> (Int, Bool) {
            let until = ProcessInfo.processInfo.systemUptime + 45
            var delay = 500_000_000 as UInt64
            while true {
                do {
                    guard rooms.contains(where: { $0.base == room.base && $0.token == room.token }) else {
                        throw CancellationError()
                    }
                    let reply = try await call(room, "scene", payload: data, observing: true)
                    let parts = reply.split(separator: "|")
                    guard parts.count == 2, parts[0] == "U1" || parts[0] == "U2",
                          let offset = Int(parts[1]), (0...payload.count).contains(offset) else {
                        throw TransferReplyError(code: 400, reply: "upload")
                    }
                    return (offset, parts[0] == "U2")
                } catch {
                    try Task.checkCancellation()
                    if error is CancellationError { throw error }
                    if let rejection = error as? TransferReplyError, !rejection.retryable { throw error }
                    guard ProcessInfo.processInfo.systemUptime < until else { throw error }
                    try await Task.sleep(nanoseconds: delay)
                    delay = min(delay * 2, 3_000_000_000)
                }
            }
        }
        var (offset, done) = try await send(packet(66, 0, 0))
        while !done && offset < payload.count {
            let slice = min(256 * 1024, payload.count - offset)
            let (next, finished) = try await send(packet(68, offset, slice))
            guard next > offset else { throw TransferReplyError(code: 400, reply: "upload") }
            offset = next
            done = finished
        }
        guard done, offset == payload.count else { throw TransferReplyError(code: 400, reply: "upload") }
    }

    func deliver(_ room: Connection, _ action: String, _ payload: Data) async throws {
        let type: UInt8? = action == "photo" ? 80 : action == "audio" ? 65 :
            action == "scene" && payload.first == 86 ? payload.first : nil
        if let type {
            let capability = try? await call(room, "uploadfeatures", observing: true, allowLocal: false)
            try Task.checkCancellation()
            if capability == "B1|upload1" {
                try await uploadMedia(room, type: type, payload: payload)
                return
            }
        }
        let state = try await call(room, "status", allowLocal: action != "replydisplay").components(separatedBy: "|")
        guard state.count == 2, let revision = Int(state[1]) else { throw BoardError(boardString("白板状态无效。")) }
        guard state[0] != "offline" else { throw BoardError(boardString("白板当前离线。")) }
        _ = try await call(room,action,revision:revision,payload:payload)
    }

    func submit(_ room: Connection, action: String, payload: Data) async throws -> String {
        if expiry > 0 && room.base.scheme == "https" {
            _ = try await call(room,action,revision:expiry,payload:payload,channel:"later")
            return boardString("已加入有效期队列。")
        }
        try await deliver(room,action,payload)
        return boardString("白板已确认接收。")
    }

    func quickNotice(_ hold:Int,_ ask:Bool,_ read:Bool,_ first:String,_ second:String) {
        guard let room=connection else{return}
        let value=text.trimmingCharacters(in:.whitespacesAndNewlines)
        guard !value.isEmpty,value.utf16.count<=600,value.components(separatedBy:"\n").count<=16 else {status=boardString("请输入最多 600 字、16 行的文字");return}
        let a=first.trimmingCharacters(in:.whitespacesAndNewlines), b=second.trimmingCharacters(in:.whitespacesAndNewlines)
        if ask && (a.isEmpty || b.isEmpty || a==b || max(a.utf16.count,b.utf16.count)>16 || (a+b).rangeOfCharacter(from:.controlCharacters) != nil){status=boardString("请填写两个不同的单行选项，每项最多 16 字");return}
        let prefix="Q"+String(hold)+(ask ? "2":"0")+(read ? "1":"0")
        let data=Data((prefix+(ask ? a+"\n"+b+"\n":"")+value).utf8)
        perform {try await self.deliver(room,"scene",data);return boardString("白板已确认展示")}
    }

    func send(read: Bool, count: Int = 0, scene: String? = nil) {
        guard let room = connection else { return }
        let message = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !message.isEmpty, message.utf16.count <= 600, message.components(separatedBy:"\n").count <= 16 else {
            status = boardString("请输入 1 至 600 个字符，最多 16 行。"); return
        }
        perform {
            if let scene {
                try await self.deliver(room,"scene",Data((scene+message).utf8))
                return boardString("白板已开始朗读。")
            }
            let action = read ? (count > 0 ? "readn" : "read") : "text"
            let content = (read && count > 0 ? String(count-1) : "") + message
            return try await self.submit(room,action:action,payload:Data(content.utf8))
        }
    }

    func sendShortcutText(_ text: String, to target: Connection, read: Bool) {
        guard !busy else { status = boardString("请等当前操作完成后再发送。"); return }
        guard let room = connection, room.base == target.base, room.token == target.token else {
            status = boardString("当前班级或连接已改变，请重新发起指令。")
            return
        }
        perform {
            try await self.deliver(room, read ? "read" : "text", Data(text.utf8))
            return boardString("白板已确认接收。")
        }
    }

    // 群发的目标集合在发起时确定。各班的在线状态和展示版本独立，不能复用第一个班的确认。
    func sendGroup(to selected: Set<URL>, stop: Bool, message: String, count: Int = 0) {
        let targets = rooms.filter { selected.contains($0.base) }
        let content = message.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !targets.isEmpty else { return }
        guard stop || (!content.isEmpty && content.utf16.count <= 600 && content.components(separatedBy: "\n").count <= 16) else {
            status = boardString("请输入 1 至 600 个字符，最多 16 行。"); return
        }
        perform {
            var results: [String] = []
            for room in targets {
                try Task.checkCancellation()
                do {
                    if stop { _ = try await self.call(room, "hide") }
                    else {
                        let value = try await self.call(room, "status")
                        if value.hasPrefix("offline|") { throw BoardError(boardString("离线")) }
                        let fields = value.split(separator: "|")
                        guard fields.count == 2, let rev = Int(fields[1]) else { throw BoardError(boardString("状态无效")) }
                        _ = try await self.call(room, count > 0 ? "readn" : "read", count > 0 ? String(count - 1) + content : content, revision: rev)
                    }
                    results.append(room.label + boardString(" · 已确认"))
                } catch { results.append(room.label + " · " + ((error as? BoardError)?.message ?? boardString("未收到确认"))) }
            }
            return results.joined(separator: "\n")
        }
    }

    func stop() {
        guard let board = connection else { return }
        perform { _ = try await self.call(board, "hide"); return boardString("已停止朗读并退出全屏。") }
    }


}

private struct LocalShelf: View {
    let kind: String
    let current: () throws -> Data
    let choose: (Data) throws -> Void
    @State private var name = ""
    @State private var entries: [URL] = []
    @State private var note = ""
    private var directory: URL {
        FileManager.default.urls(for:.applicationSupportDirectory,in:.userDomainMask)[0]
            .appendingPathComponent("ClassBoardShelf").appendingPathComponent(kind)
    }
    private func reload() {
        entries = ((try? FileManager.default.contentsOfDirectory(at:directory, includingPropertiesForKeys:nil)) ?? [])
            .sorted { $0.lastPathComponent < $1.lastPathComponent }
    }
    var body: some View {
        DisclosureGroup(boardString("本机常用")+kind) {
            TextField(boardString("素材名称"),text:$name)
            BoardRowButton(boardString("保存到素材库")) {
                do {
                    let n = name.trimmingCharacters(in:.whitespacesAndNewlines)
                    guard !n.isEmpty, n.count<=40, !n.hasPrefix("."), !n.contains("/"), !n.contains(":") else { throw BoardError(boardString("请输入有效的素材名称，最多 40 字。")) }
                    let data = try current()
                    guard !data.isEmpty else { throw BoardError(boardString("请先准备素材。")) }
                    try FileManager.default.createDirectory(at:directory,withIntermediateDirectories:true)
                    try data.write(to:directory.appendingPathComponent(n),options:.withoutOverwriting)
                    reload(); name=""; note=boardString("已保存")
                } catch { note=error.localizedDescription }
            }
            ForEach(entries,id:\.self) { file in
                HStack {
                    Button {
                        do { try choose(Data(contentsOf: file)); note = boardString("已载入") }
                        catch { note = error.localizedDescription }
                    } label: {
                        Text(file.lastPathComponent).frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
                    }
                    Button(role: .destructive) {
                        do { try FileManager.default.removeItem(at: file); reload() }
                        catch { note = error.localizedDescription }
                    } label: {
                        Image(systemName: "trash").frame(minWidth: 44, minHeight: 44)
                    }.accessibilityLabel(boardString("删除素材"))
                }.buttonStyle(BoardPressStyle(.plain))
            }
            if !note.isEmpty { Text(note).font(.caption) }
        }.onAppear { reload() }
    }
}

private struct VoiceClip: Identifiable {
    let id = UUID()
    let data: Data
    let recordedAt: Date

    var name: String {
        let date = Calendar.current.dateComponents([.year, .month, .day, .hour, .minute, .second], from: recordedAt)
        return String(format: "录音-%04d%02d%02d-%02d%02d%02d", date.year ?? 0, date.month ?? 0, date.day ?? 0,
                      date.hour ?? 0, date.minute ?? 0, date.second ?? 0)
    }
    var duration: String {
        let seconds = max(0, data.count - 44) / 48_000
        return String(format: "%d:%02d", seconds / 60, seconds % 60)
    }
}

@MainActor private struct VoiceComposer: View {
    @Environment(\.boardFamily) private var boardFamily
    @ObservedObject var board: BoardControl
    let room: Connection
    @ObservedObject var live: SpeechSession
    let beforeRecord: () -> Void
    let onClip: (VoiceClip) -> Void
    @State private var audioOwner = UUID()
    @State private var recorder: AVAudioRecorder?
    @State private var clip: URL?
    @State private var hasRecorded = false
    @State private var prompt = ""
    @State private var requesting = false
    @State private var recording = false
    @State private var visible = false
    @State private var levels = [CGFloat](repeating: 0.08, count: 12)
    @State private var startedAt = Date()
    @State private var elapsed = 0
    @State private var blink = false
    private let pulse = Timer.publish(every: 0.15, on: .main, in: .common).autoconnect()

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            if recording {
                // 录音中横幅：闪烁红点 + 计时 + 实时音量条
                HStack(spacing: 10) {
                    Circle().fill(Color.red).frame(width: 10, height: 10).opacity(blink ? 0.25 : 1)
                    Text(boardString("正在录音")).font(.subheadline.bold()).foregroundColor(.red)
                    Text(String(format: "%02d:%02d / 01:59", elapsed / 60, elapsed % 60))
                        .font(.subheadline.monospacedDigit()).foregroundColor(.red)
                    Spacer(minLength: 4)
                    HStack(alignment: .center, spacing: 3) {
                        ForEach(levels.indices, id: \.self) { i in
                            Capsule().fill(Color.red).frame(width: 3, height: max(3, 22 * levels[i]))
                        }
                    }.frame(height: 22).animation(.easeOut(duration: 0.12), value: levels)
                }
                .padding(.horizontal, 12).padding(.vertical, 10)
                .background(RoundedRectangle(cornerRadius: 12).fill(Color.red.opacity(0.12)))
                .transition(.opacity)
            }
            GeometryReader { geometry in
                let unit = max(0, geometry.size.width - 8) / 4
                HStack(spacing: 8) {
                    Button {
                        if recording { finish() } else { beforeRecord(); start() }
                    } label: {
                        Label(recording ? String(format: boardString("结束录音 %02d:%02d"), elapsed / 60, elapsed % 60) : (hasRecorded ? boardString("重新录音") : boardString("开始录音")),
                              systemImage: recording ? "stop.circle.fill" : "mic.fill")
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(BoardPressStyle(.prominent)).tint(recording ? BoardPalette.recording : boardFamily.action)
                    .frame(width: unit * 3)
                    .disabled(requesting || board.busy || live.active)
                    LiveSpeechButton(board: board, room: room, live: live, iconOnly: true, beforeStart: beforeRecord)
                        .frame(width: unit)
                        .disabled(requesting || recording)
                }
            }.frame(height: 52)
            if !prompt.isEmpty { Text(prompt).font(.footnote) }
        }
        .animation(.easeInOut(duration: 0.2), value: recording)
        .onAppear { visible = true }
        .onReceive(pulse) { _ in
            guard recording else { return }
            if recorder?.isRecording == false { finish(); return }
            elapsed = max(0, Int(Date().timeIntervalSince(startedAt)))
            blink.toggle()
            recorder?.updateMeters()
            let db = recorder?.averagePower(forChannel: 0) ?? -60
            let level = CGFloat(max(0.06, min(1, (db + 50) / 50)))
            levels = Array(levels.dropFirst()) + [level]
        }
        .onDisappear {
            visible = false
            if recording { finish() }
            recorder = nil
            if let url = clip { try? FileManager.default.removeItem(at: url) }
            clip = nil
            recording = false
            deactivate()
        }
    }
    private func deactivate() {
        if TeacherDictation.releaseAudio(audioOwner) {
            try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
        }
    }
    private func finish() {
        recorder?.stop()
        recorder = nil
        recording = false
        deactivate()
        prompt = boardString("录音已结束，可试听或发送。")
        if let url = clip {
            defer { try? FileManager.default.removeItem(at: url); clip = nil }
            do {
                onClip(VoiceClip(data: try packet(url), recordedAt: startedAt))
                hasRecorded = true
            } catch { prompt = boardString("录音未能读取，请重录。") }
        }
    }
    private func start() {
        requesting = true
        let session = AVAudioSession.sharedInstance()
        session.requestRecordPermission { allowed in
            DispatchQueue.main.async {
                requesting = false
                guard visible else { return }
                guard allowed else { prompt = boardString("请在 iPhone 设置中允许课堂白板使用麦克风。"); return }
                let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString + ".caf")
                do {
                    TeacherDictation.claimAudio(audioOwner)
                    try session.setCategory(.playAndRecord, mode: .default, options: [.defaultToSpeaker])
                    try session.setActive(true)
                    let settings: [String: Any] = [AVFormatIDKey: kAudioFormatLinearPCM,
                        AVSampleRateKey: 24000.0, AVNumberOfChannelsKey: 1,
                        AVLinearPCMBitDepthKey: 16, AVLinearPCMIsFloatKey: false, AVLinearPCMIsBigEndianKey: false]
                    let mic = try AVAudioRecorder(url: url, settings: settings)
                    mic.isMeteringEnabled = true
                    guard mic.record(forDuration: 119) else { throw BoardError(boardString("无法开始录音。")) }
                    if let old = clip { try? FileManager.default.removeItem(at: old) }
                    clip = url
                    recorder = mic
                    startedAt = Date()
                    elapsed = 0
                    levels = [CGFloat](repeating: 0.08, count: 12)
                    recording = true
                    prompt = boardString("录音中，点结束后可试听。")
                } catch {
                    try? FileManager.default.removeItem(at: url)
                    deactivate()
                    prompt = boardString("无法开始录音，请检查麦克风。")
                }
            }
        }
    }
    private func packet(_ url: URL) throws -> Data {
        let file = try AVAudioFile(forReading: url, commonFormat: .pcmFormatInt16, interleaved: false)
        let format = file.processingFormat
        guard format.sampleRate == 24000, format.channelCount == 1, file.length > 0, file.length <= 2880000,
              let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(file.length)) else {
            throw BoardError(boardString("录音格式有误。"))
        }
        try file.read(into: buffer)
        guard let samples = buffer.int16ChannelData?[0], buffer.frameLength > 0 else { throw BoardError(boardString("录音为空。")) }
        let bytes = UInt32(buffer.frameLength) * 2
        var data = Data()
        func appendLE<T: FixedWidthInteger>(_ value: T) {
            var le = value.littleEndian
            withUnsafeBytes(of: &le) { data.append(contentsOf: $0) }
        }
        data.append(contentsOf: "RIFF".utf8)
        appendLE(bytes + 36)
        data.append(contentsOf: "WAVEfmt ".utf8)
        appendLE(UInt32(16))
        appendLE(UInt16(1))
        appendLE(UInt16(1))
        appendLE(UInt32(24000))
        appendLE(UInt32(48000))
        appendLE(UInt16(2))
        appendLE(UInt16(16))
        data.append(contentsOf: "data".utf8)
        appendLE(bytes)
        data.append(Data(bytes: samples, count: Int(bytes)))
        return data
    }
}

@MainActor private struct RoomTools: View {
    @Environment(\.colorScheme) private var scheme
    @State private var tone: BoardNoticeTone = .progress
    @ObservedObject var board: BoardControl
    let room: Connection
    @AppStorage("teacher.timer.minutes") private var minutes = 3
    @AppStorage("teacher.timer.bell") private var bell = true
    @State private var start = Date()
    @State private var end = Date()
    @State private var note = ""
    @State private var busy = false
    var body: some View {
        Section(boardString("课堂工具")) {
            Picker(boardString("倒计时"), selection:$minutes) {
                Text(boardString("3 分钟")).tag(3); Text(boardString("5 分钟")).tag(5); Text(boardString("10 分钟")).tag(10)
            }
            Toggle(boardString("结束时响铃"),isOn:$bell)
            BoardRowButton(boardString("开始倒计时")) { scene("K" + (bell ? "1" : "0") + String(minutes*60)) }
            BoardRowButton(boardString("暂停 / 继续")) { scene("KP") }
            BoardRowButton(boardString("加一分钟")) { scene("KA") }
            BoardRowButton(boardString("测试白板中文语音")) { scene("I同学们好，这是课堂白板中文试音。") }
        }.disabled(busy)
        if room.base.scheme == "https" {
            Section(boardString("每日免打扰（手机当地时间）")) {
                DatePicker(boardString("开始"),selection:$start,displayedComponents:.hourAndMinute)
                DatePicker(boardString("结束"),selection:$end,displayedComponents:.hourAndMinute)
                BoardRowButton(boardString("保存免打扰")) {
                    let a = minute(start), b = minute(end)
                    if a == b { note = boardString("请选择不同的开始和结束时间。"); return }
                    quiet("\(a)|\(b)|\(TimeZone.current.secondsFromGMT()/60)")
                }
                BoardRowButton(boardString("查询免打扰")) { quiet("") }
                BoardRowButton(boardString("关闭免打扰")) { quiet("0|0|0") }
            }.disabled(busy)
        }
        if !note.isEmpty { Text(note).font(.footnote).foregroundStyle(tone.color(scheme)) }
    }
    func minute(_ date: Date) -> Int { Calendar.current.component(.hour,from:date)*60 + Calendar.current.component(.minute,from:date) }
    func quiet(_ cmd: String) {
        guard !busy else { return }; busy = true
        Task {
            defer { busy = false }
            do {
                let raw = try await board.call(room,"quiet",cmd)
                if cmd.isEmpty {
                    let v = raw.split(separator:"|").compactMap { Int($0) }
                    guard v.count == 3 else { throw BoardError(boardString("无法读取免打扰设置。")) }
                    note = v[0] == v[1] ? boardString("免打扰已关闭。") : String(format:boardString("%02d:%02d 至 %02d:%02d（UTC 偏移 %d 分钟）"),v[0]/60,v[0]%60,v[1]/60,v[1]%60,v[2])
                } else { note = boardString("白板免打扰设置已保存。") }
            } catch { note = error.localizedDescription }
        }
    }
    func scene(_ text: String) {
        guard !busy else { return }; busy = true
        tone = .progress
        Task {
            defer { busy = false }
            do {
                try await board.deliver(room, "scene", Data(text.utf8))
                tone = .success
                note = boardString("白板已确认。")
            } catch {
                tone = .error
                note = error.localizedDescription
            }
        }
    }
}
private struct ExpiryPicker: View {
    @Binding var value: Int
    var body: some View {
        Picker(boardString("消息有效期"),selection:$value) {
            Text(boardString("立即发送")).tag(0); Text(boardString("1 分钟")).tag(60); Text(boardString("10 分钟")).tag(600); Text(boardString("1 小时")).tag(3600); Text(boardString("24 小时")).tag(86400)
        }
    }
}

private struct NativeCamera: UIViewControllerRepresentable {
    let receive: (UIImage?) -> Void
    final class Delegate: NSObject, UIImagePickerControllerDelegate, UINavigationControllerDelegate {
        let receive: (UIImage?) -> Void
        init(_ receive: @escaping (UIImage?) -> Void) { self.receive = receive }
        func imagePickerControllerDidCancel(_ picker: UIImagePickerController) { receive(nil) }
        func imagePickerController(_ picker: UIImagePickerController, didFinishPickingMediaWithInfo info: [UIImagePickerController.InfoKey: Any]) {
            receive(info[.originalImage] as? UIImage)
        }
    }
    func makeCoordinator() -> Delegate { Delegate(receive) }
    func makeUIViewController(context: Context) -> UIImagePickerController {
        let picker = UIImagePickerController()
        picker.sourceType = .camera
        picker.delegate = context.coordinator
        return picker
    }
    func updateUIViewController(_ controller: UIImagePickerController, context: Context) {}
}

private enum MediaFile {
    static func jpeg(_ source: CGImageSource) throws -> Data {
        let options: [CFString: Any] = [kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true, kCGImageSourceThumbnailMaxPixelSize: 3840]
        guard let cg = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary),
              let data = UIImage(cgImage: cg).jpegData(compressionQuality: 0.92), data.count <= 6*1024*1024 else {
            throw BoardError(boardString("图片无法读取或太大，请换一张。"))
        }
        return data
    }
    static let maxVoiceBytes = 600 * 24_000 * 2
    static func wave(_ url: URL) throws -> Data {
        let file = try AVAudioFile(forReading: url)
        let input = file.processingFormat
        guard Double(file.length) <= input.sampleRate * 600 else {
            throw BoardError(boardString("本地语音不能超过 10 分钟。"))
        }
        guard file.length > 0,
              let target = AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: 24000, channels: 1, interleaved: false),
              let converter = AVAudioConverter(from: input, to: target),
              let chunk = AVAudioPCMBuffer(pcmFormat: input, frameCapacity: 8192),
              let output = AVAudioPCMBuffer(pcmFormat: target, frameCapacity: 8192) else { throw BoardError(boardString("无法读取这个音频文件。")) }
        var pcm = Data()
        var failed = false
        while true {
            var err: NSError?
            let result = converter.convert(to: output, error: &err) { count, state in
                do { try file.read(into: chunk, frameCount: min(count, chunk.frameCapacity)) }
                catch { failed = true; state.pointee = .endOfStream; return nil }
                state.pointee = chunk.frameLength > 0 ? .haveData : .endOfStream
                return chunk.frameLength > 0 ? chunk : nil
            }
            if failed || result == .error { throw BoardError(boardString("无法转换这个音频文件。")) }
            if let p = output.int16ChannelData?[0], output.frameLength > 0 {
                pcm.append(Data(bytes: p, count: Int(output.frameLength)*2))
            }
            guard pcm.count <= maxVoiceBytes else { throw BoardError(boardString("本地语音不能超过 10 分钟。")) }
            if result == .endOfStream { break }
            if output.frameLength == 0 { throw BoardError(boardString("音频解码中断。")) }
        }
        guard !pcm.isEmpty else { throw BoardError(boardString("音频为空。")) }
        var data = Data("RIFF".utf8)
        func number<T: FixedWidthInteger>(_ n: T) {
            var le = n.littleEndian
            withUnsafeBytes(of: &le) { data.append(contentsOf: $0) }
        }
        number(UInt32(36+pcm.count)); data.append(Data("WAVEfmt ".utf8)); number(UInt32(16))
        number(UInt16(1)); number(UInt16(1)); number(UInt32(24000)); number(UInt32(48000))
        number(UInt16(2)); number(UInt16(16)); data.append(Data("data".utf8)); number(UInt32(pcm.count)); data.append(pcm)
        return data
    }
}
private struct WaveDocument: FileDocument {
    static var readableContentTypes: [UTType] { [.wav] }
    var data: Data
    init(data: Data) { self.data = data }
    init(configuration: ReadConfiguration) throws { data = configuration.file.regularFileContents ?? Data() }
    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper { FileWrapper(regularFileWithContents: data) }
}
private enum ClassroomFileSize {
    static let chunk = 1_048_576
    static let local = 2048 * chunk
    static let relay = 512 * chunk
}

private struct ClassroomAlbumFile: Transferable {
    let url: URL

    static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(importedContentType: .movie) { try copy($0.file) }
        FileRepresentation(importedContentType: .image) { try copy($0.file) }
    }

    private static func copy(_ source: URL) throws -> Self {
        let manager = FileManager.default
        let directory = manager.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        let size = try source.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0
        guard (1...ClassroomFileSize.local).contains(size) else {
            throw BoardError(boardString("请选择 1 字节至 2048 MiB 的文件。"))
        }
        try manager.createDirectory(at: directory, withIntermediateDirectories: true)
        let target = directory.appendingPathComponent(source.lastPathComponent)
        do {
            try manager.copyItem(at: source, to: target)
            return Self(url: target)
        } catch {
            try? manager.removeItem(at: directory)
            throw error
        }
    }
}

private enum BoardNoticeTone {
    case progress, success, error

    func color(_ scheme: ColorScheme) -> Color {
        let dark = scheme == .dark
        switch self {
        case .progress: return dark ? Color(red: 0.57, green: 0.78, blue: 1) : Color(red: 0.12, green: 0.35, blue: 0.69)
        case .success: return dark ? Color(red: 0.51, green: 0.88, blue: 0.67) : Color(red: 0.08, green: 0.39, blue: 0.23)
        case .error: return dark ? Color(red: 1, green: 0.61, blue: 0.60) : Color(red: 0.69, green: 0.16, blue: 0.18)
        }
    }
}

@MainActor private struct ClassroomFileDelivery: View {
    @ObservedObject var board: BoardControl
    let room: Connection
    @ObservedObject private var sharedItem = SharedIncomingItem.shared
    @Environment(\.colorScheme) private var scheme
    @State private var importing = false
    @State private var picked: PhotosPickerItem?
    @State private var preparing: Task<Void, Never>?
    @State private var receiptLocal = false
    @State private var tone: BoardNoticeTone = .progress
    @State private var upload: Task<Void, Never>?
    @State private var receipt: String?
    @State private var checking = false
    @State private var note = ""

    private func send(_ url: URL, temporary: Bool = false) {
        guard upload == nil else { return }
        receipt = nil
        tone = .progress
        note = boardString("正在准备 %@…", url.lastPathComponent)
        upload = Task {
            defer {
                upload = nil
                if temporary { try? FileManager.default.removeItem(at: url.deletingLastPathComponent()) }
            }
            let scoped = url.startAccessingSecurityScopedResource()
            defer { if scoped { url.stopAccessingSecurityScopedResource() } }
            var id: String?
            var local = false
            do {
                let size = try url.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0
                let chunkSize = ClassroomFileSize.chunk
                guard (1...ClassroomFileSize.local).contains(size) else {
                    throw BoardError(boardString("请选择 1 字节至 2048 MiB 的文件。"))
                }
                local = await board.supportsLocalFiles(room)
                try Task.checkCancellation()
                guard local || size <= ClassroomFileSize.relay else {
                    throw BoardError(boardString("学校服务器中转每个文件最多 512 MiB。大文件请连接白板所在的局域网。"))
                }
                let file = try FileHandle(forReadingFrom: url)
                defer { try? file.close() }
                let token = try await board.classroomFile(room, "filebegin", "\(size)\n\(url.lastPathComponent)", local: local)
                guard token.range(of: "^[a-f0-9]{32}$", options: .regularExpression) != nil else {
                    throw BoardError(boardString("未收到有效的文件编号。"))
                }
                id = token
                var offset = 0
                while offset < size {
                    try Task.checkCancellation()
                    guard let data = try file.read(upToCount: min(chunkSize, size - offset)), !data.isEmpty else {
                        throw BoardError(boardString("文件已更改，请重新选择。"))
                    }
                    var packet = Data(token.utf8)
                    packet.append(data)
                    _ = try await board.classroomFile(room, "filechunk", revision: offset, payload: packet, local: local)
                    offset += data.count
                    note = boardString("正在上传 %d%%", Int(offset * 100 / size))
                }
                _ = try await board.classroomFile(room, "filefinish", token, local: local)
                receipt = token
                receiptLocal = local
                tone = local ? .success : .progress
                note = local ? boardString("文件已保存到白板的下载文件夹。") : boardString("文件已上传，等待白板保存。")
            } catch {
                tone = Task.isCancelled ? .progress : .error
                note = Task.isCancelled ? boardString("发送已停止。") : error.localizedDescription
                if let id {
                    let useLocal = local
                    let cancel = Task { try? await board.classroomFile(room, "filecancel", id, local: useLocal) }
                    _ = await cancel.value
                }
            }
        }
    }

    var body: some View {
        if let pendingURL = sharedItem.stagedFileURL {
            Section(boardString("已接收的分享文件")) {
                Label(pendingURL.lastPathComponent, systemImage: "doc.fill")
                    .font(.headline)
                BoardRowButton(boardString("发送到当前教室白板")) {
                    let target = pendingURL
                    sharedItem.stagedFileURL = nil
                    send(target, temporary: true)
                }
                .disabled(upload != nil || preparing != nil)
                BoardRowButton(boardString("取消分享文件"), role: .destructive) {
                    sharedItem.replaceStagedFile(with: nil)
                }
                .disabled(upload != nil)
            }
        }
        Section(boardString("发送文件到白板")) {
            Text(boardString("文件会保存到当前教室白板的 Windows 下载文件夹。局域网直传最多 2048 MiB，学校服务器中转最多 512 MiB。"))
                .font(.footnote).foregroundStyle(.secondary)
            Button { importing = true } label: { Label(boardString("选择并发送文件"), systemImage: "doc.badge.plus") }
                .disabled(upload != nil || preparing != nil || checking)
            PhotosPicker(selection: $picked, matching: .any(of: [.images, .videos]), preferredItemEncoding: .current) {
                Label(boardString("从相册选照片或视频"), systemImage: "photo.on.rectangle")
            }.disabled(upload != nil || preparing != nil || checking)
            if upload != nil {
                Button(boardString("停止上传"), role: .cancel) { upload?.cancel() }
            }
            if let receipt {
                BoardRowButton(boardString("查看保存状态")) {
                    checking = true
                    Task {
                        defer { checking = false }
                        do {
                            let reply = try await board.classroomFile(room, "filestatus", receipt, local: receiptLocal)
                            tone = reply == "saved" ? .success : reply == "failed" ? .error : .progress
                            note = reply == "saved" ? boardString("文件已保存到白板的下载文件夹。") :
                                reply == "failed" ? boardString("白板无法保存文件，请检查磁盘空间和文件夹权限。") :
                                boardString("文件已上传，等待白板保存。")
                        } catch { tone = .error; note = error.localizedDescription }
                    }
                }.disabled(checking || upload != nil)
            }
            if !note.isEmpty { Text(note).font(.footnote).foregroundStyle(tone.color(scheme)) }
        }
        .fileImporter(isPresented: $importing, allowedContentTypes: [.data]) { result in
            do { send(try result.get()) } catch { tone = .error; note = error.localizedDescription }
        }
        .onChange(of: picked) { item in
            guard let item else { return }
            picked = nil
            tone = .progress
            note = boardString("正在从相册准备文件…")
            preparing = Task {
                defer { preparing = nil }
                do {
                    guard let media = try await item.loadTransferable(type: ClassroomAlbumFile.self) else {
                        throw BoardError(boardString("无法读取相册中的文件。"))
                    }
                    if Task.isCancelled {
                        try? FileManager.default.removeItem(at: media.url.deletingLastPathComponent())
                    } else { send(media.url, temporary: true) }
                } catch {
                    if !Task.isCancelled { tone = .error; note = error.localizedDescription }
                }
            }
        }
        .onDisappear { preparing?.cancel(); upload?.cancel() }
    }
}

@MainActor private struct MediaPanel: View {
    @Environment(\.boardFamily) private var boardFamily
    @Environment(\.colorScheme) private var colorScheme
    @ObservedObject var board: BoardControl
    let room: Connection
    @Binding var photo: Data?
    @Binding var sound: Data?
    @Binding var recordings: [VoiceClip]
    @Binding var selectedRecording: UUID?
    @Environment(\.scenePhase) private var phase
    private let playbackClock = Timer.publish(every: 0.2, on: .main, in: .common).autoconnect()
    @State private var pictures: [Data] = []
    @State private var selected = Set<Int>()
    @State private var picked: PhotosPickerItem?
    @State private var camera = false
    @State private var importing = false
    @State private var importingAudio = false
    @State private var exporting = false
    @State private var player: AVAudioPlayer?
    @State private var playbackProgress = 0.0
    private var currentRecording: VoiceClip? { recordings.first { $0.id == selectedRecording } }
    @StateObject private var live = SpeechSession()
    @State private var busy = false
    @State private var note = "" { didSet { noteTone = .progress } }
    @State private var noteTone: BoardNoticeTone = .progress
    @AppStorage("teacher.media.page") private var lastMediaPage = 0
    private var page: Int { lastMediaPage }
    @State private var confirmClearWhiteboard = false
    @State private var showPhotoAdjustment = false
    var body: some View {
        Form {
            Picker(boardString("素材类型"),selection: Binding(get: { page }, set: { lastMediaPage = $0 })) {
                Text(boardString("图片")).tag(0)
                Text(boardString("语音")).tag(1)
                Text(boardString("文件")).tag(2)
            }.pickerStyle(.segmented)
            if !note.isEmpty { Text(note).font(.callout).foregroundStyle(noteTone.color(colorScheme)) }
            if page == 2 {
                ClassroomFileDelivery(board: board, room: room).id(room.base)
            } else {
                if room.base.scheme == "https" { InlineBoard(board: board, room: room, active: !showPhotoAdjustment).id(page) }
                if page == 0 { pictureControls } else { audioControls }
                if !live.note.isEmpty { Text(live.note).font(.footnote) }
                if room.base.scheme == "https" { Section(boardString("投递")) { ExpiryPicker(value: $board.expiry) } }
            }
        }
        .boardForm()
        .safeAreaInset(edge: .bottom, spacing: 0) {
            if page == 0 || page == 1 {
                mediaSendBar
            }
        }
        .sheet(isPresented: $showPhotoAdjustment) { BoardPhotoPanel(board: board, room: room, live: live) }
        .confirmationDialog(boardString("清空白板上已收到的图片？"), isPresented: $confirmClearWhiteboard) {
            Button(boardString("清空白板图片"), role: .destructive) { scene("J") }
        } message: { Text(boardString("将退出当前图片展示，并删除白板本次会话接收的图片。")) }
        .onChange(of: page) { next in
            stopPreview(); note = ""
            if next == 2 { live.stop() }
        }
        .onDisappear { stopPreview(); if !showPhotoAdjustment { live.stop() } }
        .onChange(of: phase) { state in
            if state != .active { stopPreview() }
            if state == .background { live.stop() }
        }
        .onReceive(NotificationCenter.default.publisher(for: AVAudioSession.interruptionNotification)) { _ in live.stop() }
        .onReceive(playbackClock) { _ in
            guard let player else { return }
            if player.isPlaying && player.duration > 0 {
                playbackProgress = player.currentTime / player.duration
            } else { stopPreview() }
        }
        .sheet(isPresented: $camera) {
            NativeCamera { image in
                camera = false
                if let image, let data = image.jpegData(compressionQuality: 0.9) { loadPhoto(data) }
            }
        }
        .onChange(of: picked) { item in
            guard let item else { return }
            Task {
                do {
                    guard let bytes = try await item.loadTransferable(type: Data.self) else { throw BoardError(boardString("无法读取照片。")) }
                    if item == picked { loadPhoto(bytes) }
                } catch { note = error.localizedDescription }
            }
        }
        .fileImporter(isPresented: $importing, allowedContentTypes: importingAudio ? [.audio] : [.image]) { result in
            do {
                let url = try result.get(), audio = importingAudio
                let scoped = url.startAccessingSecurityScopedResource()
                defer { if scoped { url.stopAccessingSecurityScopedResource() } }
                if audio { useAudio(try MediaFile.wave(url)); note = boardString("音频已准备，可试听或发送。") }
                else {
                    guard let src = CGImageSourceCreateWithURL(url as CFURL, nil) else { throw BoardError(boardString("无法读取图片。")) }
                    photo = try MediaFile.jpeg(src); note = boardString("图片已准备。")
                }
            } catch { note = error.localizedDescription }
        }
        .fileExporter(isPresented: $exporting, document: WaveDocument(data: sound ?? Data()), contentType: .wav, defaultFilename: currentRecording?.name ?? boardString("课堂语音")) { result in
            do { _ = try result.get(); note = boardString("录音已保存。") } catch { note = error.localizedDescription }
        }
    }
    // 发送前将本机待发照片/图片旋转 90° 并重新编码为 JPEG。
    private func rotateLocalPhoto(clockwise: Bool) {
        guard let data = photo, let image = UIImage(data: data) else { return }
        let size = CGSize(width: image.size.height, height: image.size.width)
        guard size.width > 0, size.height > 0 else { return }
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = true
        let rotated = UIGraphicsImageRenderer(size: size, format: format).image { ctx in
            UIColor.white.setFill()
            ctx.fill(CGRect(origin: .zero, size: size))
            ctx.cgContext.translateBy(x: size.width / 2, y: size.height / 2)
            ctx.cgContext.rotate(by: clockwise ? .pi / 2 : -.pi / 2)
            image.draw(in: CGRect(x: -image.size.width / 2, y: -image.size.height / 2,
                                  width: image.size.width, height: image.size.height))
        }
        if let jpeg = rotated.jpegData(compressionQuality: 0.90) {
            photo = jpeg
        }
    }
    @ViewBuilder var pictureControls: some View {
        Section(boardString("图片")) {
            HStack(spacing: 8) {
                VStack(alignment: .leading, spacing: 0) {
                    PhotosPicker(selection: $picked, matching: .images) { Label(boardString("从相册选择"), systemImage:"photo.on.rectangle") }
                        .buttonStyle(BoardPressStyle(.row))
                    BoardRowButton { camera = true } label: { Label(boardString("拍照"),systemImage:"camera") }
                        .disabled(!UIImagePickerController.isSourceTypeAvailable(.camera))
                    BoardRowButton { importingAudio = false; importing = true } label: { Label(boardString("从文件选择"),systemImage:"folder") }
                }
                Divider()
                LiveSpeechButton(board: board, room: room, live: live, iconOnly: false, beforeStart: stopPreview)
                    .frame(width: 112)
            }.listRowInsets(EdgeInsets(top: 4, leading: 0, bottom: 4, trailing: 12))
            if let photo, let image = UIImage(data: photo) {
                Image(uiImage: image).resizable().scaledToFit().frame(maxHeight: 180)
                HStack(spacing: 10) {
                    Button { rotateLocalPhoto(clockwise: false) } label: {
                        Label(boardString("左旋"), systemImage: "rotate.left").frame(maxWidth: .infinity)
                    }.buttonStyle(BoardPressStyle(.bordered))
                    Button { rotateLocalPhoto(clockwise: true) } label: {
                        Label(boardString("右旋"), systemImage: "rotate.right").frame(maxWidth: .infinity)
                    }.buttonStyle(BoardPressStyle(.bordered))
                }
                BoardRowButton(boardString("加入并排展示组")) {
                    guard pictures.count<9 else { note=boardString("每组最多 9 张");return }
                    selected.insert(pictures.count);pictures.append(photo)
                }
                BoardRowButton(role: .destructive) {
                    self.photo = nil
                    picked = nil
                    note = ""
                } label: { Label(boardString("删除当前本机图片"), systemImage: "trash") }
            }
            if !pictures.isEmpty {
                ForEach(pictures.indices,id:\.self) { i in
                    Toggle(isOn:Binding(get:{selected.contains(i)},set:{ on in
                        if on {selected.insert(i)}else{selected.remove(i)}
                    })) { HStack {
                        if let im=UIImage(data:pictures[i]) { Image(uiImage:im).resizable().scaledToFit().frame(width:56,height:40) }
                        Text(boardString("图片 ")+String(i+1))
                    }}
                }
                .onDelete { offsets in
                    let kept = pictures.indices.filter { !offsets.contains($0) }
                    let checked = Set(kept.enumerated().filter { selected.contains($0.element) }.map { $0.offset })
                    pictures = kept.map { pictures[$0] }
                    selected = checked
                }
                BoardRowButton(boardString("展示勾选图片")) {
                    let items=selected.sorted().map { pictures[$0] }
                    guard !items.isEmpty else {send("hide",Data());return}
                    let cols=Int(ceil(sqrt(Double(items.count)))),rows=(items.count+cols-1)/cols
                    let size=CGSize(width:1920,height:1080)
                    let format=UIGraphicsImageRendererFormat();format.scale=1;format.opaque=true
                    let sheet=UIGraphicsImageRenderer(size:size,format:format).image { ctx in
                        UIColor.black.setFill();ctx.fill(CGRect(origin:.zero,size:size))
                        let w=size.width/CGFloat(cols),h=size.height/CGFloat(rows)
                        for (i,data) in items.enumerated() {
                            guard let img=UIImage(data:data) else {continue}
                            let f=min((w-8)/img.size.width,(h-8)/img.size.height)
                            let width=img.size.width*f,height=img.size.height*f
                            img.draw(in:CGRect(x:CGFloat(i%cols)*w+(w-width)/2,y:CGFloat(i/cols)*h+(h-height)/2,width:width,height:height))
                        }
                    }
                    if let data=sheet.jpegData(compressionQuality:0.86){send("photo",data)}
                }.disabled(live.active)
                BoardRowButton(boardString("逐张发送，白板可点编号选图")){
                    let items=selected.sorted().map{ pictures[$0] }
                    busy=true;Task {defer{busy=false};do{for item in items{try await board.deliver(room,"photo",item)};note=boardString("图片已发送。")}catch{note=error.localizedDescription}}
                }.disabled(selected.isEmpty||busy||live.active)
                BoardRowButton(boardString("清空本机图片组")){selected.removeAll();pictures.removeAll()}
            }
            BoardRowButton(boardString("清空白板图片"), role: .destructive) { confirmClearWhiteboard = true }
        }.disabled(busy)
    }
    @ViewBuilder var audioControls: some View {
        Section(boardString("录制与选取")) {
            VoiceComposer(board: board, room: room, live: live, beforeRecord: stopPreview) { clip in
                recordings.insert(clip, at: 0)
                if recordings.count > 8 { recordings.removeLast() }
                useAudio(clip.data, recording: clip.id)
            }
            BoardRowButton(boardString("选择本地音频（最多 10 分钟）")) { importingAudio = true; importing = true }
                .disabled(live.active)
        }.disabled(busy)
        if !recordings.isEmpty {
            Section(boardString("本次会话的录音")) {
                ForEach(recordings) { clip in
                    Button {
                        useAudio(clip.data, recording: clip.id)
                    } label: {
                        HStack {
                            VStack(alignment: .leading, spacing: 4) {
                                Text(clip.name + ".wav").font(.subheadline.weight(.medium))
                                Text(clip.recordedAt.formatted(date: .abbreviated, time: .standard) + " · " + clip.duration)
                                    .font(.caption).foregroundStyle(.secondary).monospacedDigit()
                            }
                            Spacer()
                            if selectedRecording == clip.id { Image(systemName: "checkmark.circle.fill") }
                        }
                    }
                    .accessibilityAddTraits(selectedRecording == clip.id ? [.isSelected] : [])
                    .swipeActions(allowsFullSwipe: false) {
                        Button(role: .destructive) { deleteRecording(clip.id) } label: { Label(boardString("删除录音"), systemImage: "trash") }
                    }
                    .contextMenu {
                        Button(boardString("删除录音"), role: .destructive) { deleteRecording(clip.id) }
                    }
                }
            }.disabled(busy)
        }
        Section(boardString("语音播放")) {
            if let sound {
                Button {
                    if player != nil { stopPreview(); return }
                    do {
                        let preview = try AVAudioPlayer(data: sound)
                        try AVAudioSession.sharedInstance().setCategory(.playback, mode: .default)
                        guard preview.play() else { throw BoardError(boardString("无法试听。")) }
                        player = preview
                    } catch { note = boardString("无法试听。") }
                } label: {
                    Label(player == nil ? boardString("试听") : boardString("正在播放 · 停止"), systemImage: player == nil ? "play.fill" : "stop.fill")
                        .frame(maxWidth: .infinity, minHeight: 32)
                }
                .buttonStyle(player == nil ? BoardPressStyle(.bordered) : BoardPressStyle(.prominent))
                .tint(player == nil ? boardFamily.tint(colorScheme) : boardFamily.action)
                if player != nil {
                    ProgressView(value: playbackProgress).accessibilityLabel(boardString("试听进度"))
                }
                BoardRowButton(boardString("保存 WAV 到文件")) { exporting = true }
                if selectedRecording == nil {
                    BoardRowButton(boardString("移除当前本地音频"), role: .destructive) { stopPreview(); self.sound = nil }
                }
                BoardRowButton(boardString("在当前图片上播放讲解")) { send("scene", Data("V0".utf8) + sound) }
            }
            LocalShelf(kind:boardString("语音"),current:{
                guard let sound else {throw BoardError(boardString("请先选择或录制语音。"))};return sound
            },choose:{ data in useAudio(data) })
            BoardRowButton(boardString("停止讲解声音")) { scene("S") }
        }.disabled(busy || live.active)

    }
    private var mediaSendBar: some View {
        VStack(spacing: 6) {
            if page == 0 {
                Button { showPhotoAdjustment = true } label: {
                    Label(boardString("调整白板图片"), systemImage: "arrow.up.and.down.and.arrow.left.and.right")
                        .frame(maxWidth: .infinity)
                }.buttonStyle(BoardPressStyle(.bordered)).disabled(busy || board.busy)
            }
            HStack(spacing: 10) {
                Button {
                    let media = page == 0 ? photo : sound
                    if let media { send(page == 0 ? "photo" : "audio", media) }
                } label: {
                    Label(page == 0 ? boardString("发送图片") : boardString("发送语音"), systemImage: "paperplane.fill")
                        .font(.headline).frame(maxWidth: .infinity, minHeight: 36)
                }
                .buttonStyle(BoardPressStyle(.prominent)).tint(boardFamily.action)
                .disabled(busy || board.busy || live.active || (page == 0 ? photo : sound) == nil)
                StopDisplayButton { live.stop(); send("hide", Data()) }.disabled(busy || board.busy)
            }
        }
        .padding(.horizontal, 16).padding(.vertical, 6)
        .background { BoardActionBar() }
    }

    private func deleteRecording(_ id: UUID) {
        if selectedRecording == id {
            stopPreview()
            selectedRecording = nil
            sound = nil
        }
        recordings.removeAll { $0.id == id }
    }

    private func stopPreview() {
        player?.stop()
        player = nil
        playbackProgress = 0
    }

    private func useAudio(_ data: Data, recording: UUID? = nil) {
        guard data.count <= MediaFile.maxVoiceBytes + 44 else {
            note = boardString("本地语音不能超过 10 分钟。"); return
        }
        stopPreview()
        sound = data
        selectedRecording = recording
    }

    func loadPhoto(_ data: Data) {
        do {
            guard let src = CGImageSourceCreateWithData(data as CFData, nil) else { throw BoardError(boardString("无法读取图片。")) }
            photo = try MediaFile.jpeg(src); note = boardString("图片已准备。")
        } catch { note = error.localizedDescription }
    }
    func scene(_ command: String) { send("scene", Data(command.utf8)) }
    func send(_ action: String, _ payload: Data) {
        guard !busy else { return }
        busy = true; stopPreview(); note = boardString("正在发送…")
        Task {
            defer { busy = false }
            do {
                if action == "audio" || action == "photo" { note = try await board.submit(room,action:action,payload:payload) }
                else { try await board.deliver(room,action,payload); note = boardString("白板已确认。") }
                if note != boardString("已加入有效期队列。") { noteTone = .success }
            } catch { note = error.localizedDescription; noteTone = .error }
        }
    }
}

private struct DetailedPlaybackHistoryUnavailable: Error {}

private struct PlaybackHistoryEntry: Identifiable {
    let id: UInt32
    let title: String
    let detail: String
    let text: String

    init?(line: String, detailed: Bool) {
        let fields = line.components(separatedBy: "|")
        guard fields.count == (detailed ? 12 : 7),
              let serial = UInt32(fields[0]), let start = UInt32(fields[1]), let end = UInt32(fields[2]),
              let state = Int(fields[3]), (1...5).contains(state),
              let kind = ["read":boardString("文字朗读"), "audio":boardString("语音播放"), "text":boardString("文字展示"), "photo":boardString("图片展示")][fields[4]] else { return nil }
        id = serial
        let styles = ["", boardString("保留画面朗读"), boardString("配图讲解"), boardString("插播朗读")]
        let style = detailed ? Int(fields[6]).flatMap { styles.indices.contains($0) ? styles[$0] : nil } ?? "" : ""
        let display = fields[4] == "text" || fields[4] == "photo"
        let states = ["", boardString("播放中"), display ? boardString("已展示") : boardString("已完整播放"), boardString("已中断"), boardString("结束情况未知"), boardString("播放失败")]
        title = "#\(serial) · \(fields[5].isEmpty ? boardString("即时") : boardString("定时")) · \(style.isEmpty ? kind : style) · \(states[state])"
        func stamp(_ value: UInt32) -> String {
            Date(timeIntervalSince1970: Double(value)).formatted(date: .abbreviated, time: .standard)
        }
        var lines = [display ? boardString("展示 %@", stamp(start)) : boardString("开始 %@", stamp(start))]
        if !display && end > 0 { lines.append(boardString("结束 %@", stamp(end))) }
        if !fields[5].isEmpty { lines.append(boardString("任务编号 %@", fields[5])) }
        if detailed {
            guard let decoded = Data(base64Encoded: fields[11]), let content = String(data: decoded, encoding: .utf8) else { return nil }
            text = content
            if let count = UInt32(fields[7]), count > 0 { lines.append(boardString("设定播放 %d 遍", Int(count))) }
            if let ms = UInt32(fields[8]), ms > 0 { lines.append(boardString("单遍时长 %@ 秒", String(format: "%.1f", Double(ms) / 1000))) }
            if let failure = ["1":boardString("语音合成失败"), "2":boardString("音频输出失败"), "3":boardString("音频解码失败")][fields[9]] {
                lines.append(boardString("原因：%@", failure))
            }
            if fields[10] == "1" && !content.isEmpty { lines.append(boardString("旧版文字摘要")) }
        } else { text = fields[6] }
        detail = lines.joined(separator: "\n")
    }
}

private struct PlannedItem: Identifiable {
    let id: String, due: Int, title: String
}
@MainActor private struct NativePlanner: View {
    @ObservedObject var board: BoardControl
    let room: Connection
    let photo: Data?, sound: Data?
    @Binding var pane: Int
    @Binding var message: String
    @State private var version = ""
    @State private var size = 0
    @State private var face = 0
    @State private var repeats = 1
    @State private var speed = 2
    @State private var volume = 75.0
    @State private var ink = Color.white
    @State private var voice = ""
    @State private var voiceIDs: [String] = []
    @State private var labels: [String] = []
    @State private var items: [PlannedItem] = []
    @State private var due = Date().addingTimeInterval(120)
    @State private var end = Date().addingTimeInterval(7*86400)
    @AppStorage("teacher.planner.weekdays") private var weekdays = 62
    private var days: Set<Int> { Set((1...7).filter { weekdays & (1 << ($0 - 1)) != 0 }) }
    @AppStorage("teacher.planner.cycle") private var cycle = 0
    @AppStorage("teacher.planner.hold") private var hold = 10
    @State private var skip = ""
    @AppStorage("teacher.planner.kind") private var kind = "read"
    @State private var confirmHistoryClear = false
    @State private var historyLimit = 30
    @State private var hasOlderHistory = false
    @State private var receipts: [PlaybackHistoryEntry] = []
    @State private var historyWarning = ""
    @State private var note = ""
    @State private var busy = false
    var body: some View {
        Group {
            Picker(boardString("课堂工具"), selection:$pane) {
                Text(boardString("播放设置")).tag(0); Text(boardString("任务队列")).tag(1); Text(boardString("课堂工具")).tag(2)
            }.pickerStyle(.segmented)
            if pane != 2 {
                BoardRowButton(boardString("刷新白板设置与任务")) { run { try await refresh() } }
            }
            if pane == 0, !version.isEmpty { Section(boardString("文字与声音")) { prefs } }
            if pane == 1 {
                Section(boardString("定时任务")) {
                    Picker(boardString("内容"), selection: $kind) {
                        Text(boardString("朗读文字")).tag("read"); Text(boardString("展示文字")).tag("text")
                        Text(boardString("朗读并请学生反馈")).tag("readfeedback"); Text(boardString("展示并请学生反馈")).tag("feedback")
                        Text(boardString("已选图片")).tag("photo"); Text(boardString("已选语音")).tag("audio")
                        Text(boardString("图片并请学生反馈")).tag("photofeedback"); Text(boardString("语音并请学生反馈")).tag("audiofeedback")
                    }
                    if !kind.hasPrefix("photo") && !kind.hasPrefix("audio") { TextField(boardString("通知内容"), text: $message, axis: .vertical) }
                    else { Text(kind.hasPrefix("photo") ? (photo == nil ? boardString("请先到媒体页选图") : boardString("已选择图片")) : (sound == nil ? boardString("请先到媒体页选择或录制语音") : boardString("已选择语音"))) }
                    DatePicker(boardString("首次时间"), selection: $due)
                    Stepper(boardString("至少展示 %d 秒", hold), value: $hold, in: 1...3600)
                    Picker(boardString("循环"), selection: $cycle) {
                        Text(boardString("仅一次")).tag(0); Text(boardString("每周")).tag(1); Text(boardString("单周")).tag(2); Text(boardString("双周")).tag(3)
                    }
                    if cycle != 0 {
                        DatePicker(boardString("有效期至"), selection: $end, displayedComponents: .date)
                        ForEach(1...7, id: \.self) { n in
                            Toggle([boardString("周日"),boardString("周一"),boardString("周二"),boardString("周三"),boardString("周四"),boardString("周五"),boardString("周六")][n-1],
                                   isOn: Binding(get: { days.contains(n) }, set: { enabled in
                                       let bit = 1 << (n - 1)
                                       weekdays = enabled ? weekdays | bit : weekdays & ~bit
                                   }))
                        }
                        TextField(boardString("跳过日期，如 2026-12-25，多个用空格分隔"), text: $skip)
                    }
                    BoardRowButton(boardString("添加到白板")) { run { try await add() } }.disabled(version.isEmpty)
                }
                Section(boardString("白板待执行队列")) {
                    if items.isEmpty { Text(boardString("暂无任务")).foregroundStyle(.secondary) }
                    ForEach(Array(items.enumerated()), id: \.element.id) { index, item in
                        VStack(alignment: .leading) {
                            Text(item.title); Text(Date(timeIntervalSince1970: Double(item.due)).formatted()).font(.caption)
                            HStack {
                                Button(boardString("接在此时间后")) { due = Date(timeIntervalSince1970: Double(item.due)); cycle = 0 }
                                if index > 0 && items[index-1].due == item.due { Button(boardString("上移")) { edit("move|\(version)|\(item.id)|up") } }
                                if index+1 < items.count && items[index+1].due == item.due { Button(boardString("下移")) { edit("move|\(version)|\(item.id)|down") } }
                                Button(boardString("取消任务"), role: .destructive) { edit("drop|\(version)|\(item.id)") }
                            }.buttonStyle(BoardPressStyle(.plain))
                        }
                    }
                }
            }
            if pane == 2 {
                Section(boardString("最近播放记录")) {
                    Text(room.label).font(.subheadline).foregroundStyle(.secondary)
                    BoardRowButton(boardString("刷新播放记录")) { run { try await readHistory() } }
                    if let latest = receipts.first {
                        Button(role: .destructive) { confirmHistoryClear = true } label: {
                            Label(boardString("清空播放记录"), systemImage: "trash")
                        }
                        .confirmationDialog(boardString("清空此白板的全部播放记录？"), isPresented: $confirmHistoryClear) {
                            Button(boardString("清空播放记录"), role: .destructive) {
                                run {
                                    _ = try await board.call(room, "plan", "clearlogs|\(latest.id)")
                                    try await readHistory()
                                }
                            }
                        }
                    }
                    if !historyWarning.isEmpty { Text(historyWarning).font(.footnote).foregroundStyle(.secondary) }
                    ForEach(receipts.prefix(historyLimit)) { record in
                        VStack(alignment: .leading, spacing: 6) {
                            Text(record.title).font(.headline)
                            Text(record.detail).font(.footnote).foregroundStyle(.secondary)
                            if !record.text.isEmpty { MessageBodyText(text: record.text) }
                        }.padding(.vertical, 4)
                    }
                    if hasOlderHistory || receipts.count > historyLimit {
                        BoardRowButton("…") { run { try await readHistory(more: true) } }
                            .accessibilityLabel(boardString("更早的播放记录"))
                    }
                    if historyLimit > 30 {
                        BoardRowButton(boardString("收起播放记录")) { historyLimit = 30 }
                            .disabled(busy)
                    }
                }
                RoomTools(board:board,room:room)
                Section(boardString("音频自检")) {
                    BoardRowButton(boardString("检查白板音频输出")) { run {
                        let s = try await board.call(room,"plan","diag").components(separatedBy:"|")
                        guard s.count >= 7, s[0] == "D1" else { throw BoardError(boardString("白板未提供自检结果。")) }
                        let output = s[5].isEmpty ? boardString("%@ 个输出", s[1]) : s[5]
                        note = boardString("设备：%@\n中文朗读：%@\n播报音量：%@%%\n系统静音：%@", output,
                                           boardString(s[2] == "1" ? "正常" : "不可用"), s[3],
                                           boardString(s[6] == "1" ? "是" : s[6] == "0" ? "否" : "未知"))
                    } }
                }
            }
            if busy { ProgressView() }
            if !note.isEmpty { Text(note).font(.callout) }
        }
        .disabled(busy)
        .onAppear { if version.isEmpty { run { try await refresh() } } }
    }
    @ViewBuilder var prefs: some View {
        Picker(boardString("字号"), selection: $size) {
            ForEach(Array(Set([0,32,48,72,96,144,192,size])).sorted(), id: \.self) { n in Text(n == 0 ? boardString("自动") : String(n)).tag(n) }
        }
        Picker(boardString("字体"), selection: $face) {
            ForEach(0..<5) { n in Text([boardString("微软雅黑"),boardString("宋体"),boardString("楷体"),boardString("黑体"),"Arial"][n]).tag(n) }
        }
        ColorPicker(boardString("文字颜色"), selection: $ink, supportsOpacity: false)
        Text(boardString("白板播报音量 %d%%", Int(volume))); Slider(value: $volume, in: 0...100, step: 1)
        Stepper(boardString("默认播报 %d 遍", repeats), value: $repeats, in: 1...10)
        Picker(boardString("语速"), selection: $speed) { ForEach(0..<5) { n in Text([boardString("很慢"),boardString("较慢"),boardString("标准"),boardString("较快"),boardString("很快")][n]).tag(n) } }
        BoardRowButton(boardString("保存播放设置")) {
            var r: CGFloat = 0, g: CGFloat = 0, b: CGFloat = 0, a: CGFloat = 0
            guard UIColor(ink).getRed(&r, green: &g, blue: &b, alpha: &a) else { note = boardString("请选择 RGB 颜色。"); return }
            let rgb = (Int((r*255).rounded()) << 16) | (Int((g*255).rounded()) << 8) | Int((b*255).rounded())
            edit("prefs4|\(version)|\(size)|\(Int(volume))|\(face)|\(rgb)|\(repeats)|\(speed)")
        }
        BoardRowButton(boardString("读取可用音色")) { run { try await loadVoices("voices") } }
        if !voiceIDs.isEmpty {
            Picker(boardString("朗读音色"), selection: $voice) {
                ForEach(voiceIDs.indices, id: \.self) { i in Text(labels[i]).tag(voiceIDs[i]) }
            }
            BoardRowButton(boardString("保存音色")) { run { try await loadVoices("voice|" + voice); note = boardString("已保存音色。") } }
        }
    }
    func run(_ operation: @escaping @MainActor () async throws -> Void) {
        guard !busy else { return }; busy = true; note = ""
        Task { defer { busy = false }; do { try await operation() } catch { note = error.localizedDescription } }
    }
    func edit(_ command: String) {
        run { try parse(try await board.call(room,"plan",command)); note = boardString("白板已保存。") }
    }
    func refresh() async throws { try parse(try await board.call(room,"plan","list4")) }
    func parse(_ raw: String) throws {
        let lines = raw.split(separator:"\n").map(String.init)
        let h = (lines.first ?? "").components(separatedBy:"|")
        guard [7,9,10,11].contains(h.count), h[0] == "B1", Int(h[1]) != nil, let s = Int(h[2]), let v = Double(h[3]) else { throw BoardError(boardString("请刷新或更新 Windows 白板接收端。")) }
        version = h[1]; size = s; volume = v
        if h.count >= 9, let f = Int(h[7]), let rgb = Int(h[8]) {
            face = f
            ink = Color(red: Double((rgb >> 16) & 255)/255, green: Double((rgb >> 8) & 255)/255, blue: Double(rgb & 255)/255)
        }
        if h.count >= 10, let n = Int(h[9]) { repeats = n }
        if h.count >= 11, let sp = Int(h[10]) { speed = sp }
        items = lines.dropFirst().compactMap {
            let p = $0.components(separatedBy:"|")
            guard p.count >= 5, let time = Int(p[1]) else { return nil }
            return PlannedItem(id: p[0], due: time, title: p[4].isEmpty ? p[3] : p[4])
        }
    }
    func loadVoices(_ cmd: String) async throws {
        let raw = try await board.call(room,"plan",cmd)
        let rows = raw.split(separator:"\n").map { String($0).components(separatedBy:"|") }
        guard let h = rows.first, h.count == 3, h[1] == "voices" else { throw BoardError(boardString("白板未提供音色列表。")) }
        let options = rows.dropFirst().filter { $0.count == 2 }
        voiceIDs = options.map { $0[0] }; labels = options.map { $0[1] }; voice = h[2]
    }
    // 归档页与界面批次长度不同。保留跨页多取的记录，下次展开先消费缓存再向白板请求。
    func readHistory(more: Bool = false) async throws {
        let limit = more ? historyLimit + 30 : 30
        var items: [PlaybackHistoryEntry] = more ? receipts : []
        var older = more ? hasOlderHistory : true
        var notices = more && !historyWarning.isEmpty ? [historyWarning] : []
        // H2 archive blocks contain 20 rows. Keep surplus rows for the next tap.
        while items.count < limit && older {
            let cursor = items.last.map { $0.id - 1 } ?? 0
            let raw: String
            do {
                if cursor > 0 { raw = try await board.call(room, "plan", "receipts2|\(cursor)") }
                else if room.base.scheme == "https" { raw = try await board.call(room, "receiptdetails") }
                else { raw = try await board.call(room, "plan", "receipts2") }
            } catch is DetailedPlaybackHistoryUnavailable {
                if cursor > 0 { older = false; break }
                raw = try await board.call(room, "plan", "receipts")
            } catch {
                if cursor > 0 && !more { break }
                throw error
            }
            let rows = raw.split(separator: "\n")
            guard let head = rows.first, ["H1|0", "H1|1", "H2|0", "H2|1"].contains(String(head)) else {
                throw BoardError(boardString("无法读取播放记录。"))
            }
            let detailed = head.hasPrefix("H2|")
            let batch = rows.dropFirst().compactMap { PlaybackHistoryEntry(line: String($0), detailed: detailed) }
            if cursor > 0, let first = batch.first, first.id != cursor { older = false; break }
            if head.hasSuffix("|1") { notices.append(boardString("白板暂时无法将记录写入磁盘。")) }
            if !detailed { notices.append(boardString("当前白板或服务器提供旧版记录，文字仅保留摘要。")) }
            if batch.count < rows.count - 1 { notices.append(boardString("部分播放记录无法读取。")) }
            items += batch
            older = detailed && (batch.last?.id ?? 0) > 1
        }
        if items.isEmpty { notices.append(boardString("暂无播放记录。")) }
        receipts = items
        hasOlderHistory = older
        historyLimit = min(limit, max(30, items.count))
        historyWarning = notices.joined(separator: "\n")
    }
    func add() async throws {
        let data: Data
        switch kind {
        case "photo", "photofeedback": guard let photo else { throw BoardError(boardString("请先到媒体页选择图片。")) }; data = photo
        case "audio", "audiofeedback": guard let sound else { throw BoardError(boardString("请先选择或录制音频。")) }; data = sound
        default:
            let text = message.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !text.isEmpty, text.utf16.count <= 600, text.components(separatedBy:"\n").count <= 16 else { throw BoardError(boardString("请输入 1 至 600 个字符，最多 16 行。")) }
            data = Data(text.utf8)
        }
        let calendar = Calendar.current
        guard due > Date() else { throw BoardError(boardString("请选择未来的开始时间。")) }
        var dates = [Int(due.timeIntervalSince1970)]
        if cycle != 0 {
            let start = calendar.startOfDay(for: due), last = calendar.startOfDay(for: end)
            let span = calendar.dateComponents([.day], from: start, to: last).day ?? -1
            guard (0...366).contains(span), !days.isEmpty else { throw BoardError(boardString("请选择星期与一年内的截止日期。")) }
            let formatter = DateFormatter()
            formatter.locale = Locale(identifier:"en_US_POSIX"); formatter.dateFormat = "yyyy-MM-dd"
            let skipped = Set(skip.components(separatedBy: CharacterSet.whitespacesAndNewlines.union(CharacterSet(charactersIn:",，"))).filter { !$0.isEmpty })
            guard skipped.allSatisfy({ s in formatter.date(from:s).map { formatter.string(from:$0) == s } ?? false }) else { throw BoardError(boardString("跳过日期请按 YYYY-MM-DD 填写。")) }
            let monday = (calendar.component(.weekday, from: due)+5)%7
            dates = (0...span).compactMap { offset in
                guard let date = calendar.date(byAdding:.day,value:offset,to:due),
                      days.contains(calendar.component(.weekday,from:date)), !skipped.contains(formatter.string(from:date)),
                      cycle == 1 || ((monday+offset)/7)%2 == cycle-2 else { return nil }
                return Int(date.timeIntervalSince1970)
            }
        }
        guard let first = dates.first else { throw BoardError(boardString("有效期内没有匹配的上课日。")) }
        let id = String(UUID().uuidString.replacingOccurrences(of:"-",with:"").lowercased().prefix(16))
        var header = "\(version)|\(id)|\(first)|\(hold)|" + (dates.count > 1 ? "~" : "") + kind + "\n"
        if dates.count > 1 { header += dates.dropFirst().map { String($0) }.joined(separator:",") + "\n" }
        try parse(try await board.call(room,"addtask",payload:Data(header.utf8)+data))
        note = boardString("白板已保存 %d 次任务。", dates.count)
    }
}

private final class SpeechPackets {
    private var phase = 0.0, sum = 0.0
    private var samples = 0
    private var data = Data()
    private let packetBytes: Int
    init(packetBytes: Int = 12800) { self.packetBytes = packetBytes }
    // 将任意采样率（含 8 kHz 蓝牙 HFP 或 48 kHz 机内麦）重采样为 16 kHz 单声道 16-bit PCM。
    func consume(_ buffer: AVAudioPCMBuffer, rate: Double, emit: (Data) -> Void) {
        guard let values = buffer.floatChannelData?[0] else { return }
        for i in 0..<Int(buffer.frameLength) {
            sum += Double(values[i]); samples += 1; phase += 16000
            while phase >= rate {
                phase -= rate
                var value = Int16((min(1,max(-1,sum/Double(samples)))*32767).rounded()).littleEndian
                withUnsafeBytes(of:&value) { data.append(contentsOf:$0) }
                sum = 0; samples = 0
                if data.count == packetBytes { emit(data); data = Data() }
            }
        }
    }
}
@MainActor private final class SpeechSession: ObservableObject {
    @Published var active = false
    @Published var note = ""
    private var job: Task<Void,Never>?
    private var closeInput: (() -> Void)?
    private let audioOwner = UUID()
    func stop() {
        job?.cancel()
        closeInput?()
    }
    func start(_ board: BoardControl, room: Connection) {
        guard job == nil else { return }
        active = true; note = boardString("正在连接白板…")
        job = Task {
            let session = AVAudioSession.sharedInstance()
            let engine = AVAudioEngine()
            let id = String(UUID().uuidString.replacingOccurrences(of:"-",with:"").lowercased().prefix(16))
            var opened = false, tap = false, configured = false
            do {
                let allowed: Bool = await withCheckedContinuation { continuation in
                    session.requestRecordPermission { continuation.resume(returning:$0) }
                }
                try Task.checkCancellation()
                guard allowed else { throw BoardError(boardString("请允许使用 iPhone 麦克风。")) }
                TeacherDictation.claimAudio(audioOwner)
                try session.setCategory(.playAndRecord, mode:.default, options:[.defaultToSpeaker])
                try session.setActive(true); configured = true
                let input = engine.inputNode, format = input.outputFormat(forBus:0)
                guard format.sampleRate >= 16000, format.channelCount > 0, format.commonFormat == .pcmFormatFloat32, !format.isInterleaved else { throw BoardError(boardString("麦克风格式不支持。")) }
                try await board.deliver(room,"scene",Data(("B0" + id).utf8))
                opened = true
                try Task.checkCancellation()
                let packetizer = SpeechPackets()
                typealias Stream = AsyncThrowingStream<Data,Error>
                // Keep recent speech if image traffic briefly delays a send.
                let stream = Stream(bufferingPolicy: .bufferingNewest(3)) { continuation in
                    self.closeInput = { continuation.finish() }
                    input.installTap(onBus:0, bufferSize:2048, format:format) { buffer,_ in
                        packetizer.consume(buffer, rate:format.sampleRate) { data in
                            _ = continuation.yield(data)
                        }
                    }
                }
                let ch = room.base.scheme == "https" ? boardString("HTTPS 单向通道") : boardString("局域网 HTTP 单向通道")
                tap = true; try engine.start(); note = boardString("[%@] 正在把 iPhone 麦克风声音传到白板。", ch)
                for try await data in stream {
                    try Task.checkCancellation()
                    _ = try await board.call(room,"scene",payload:Data(("C"+id).utf8)+data)
                }
                note = boardString("实时讲话已结束。")
            } catch { note = Task.isCancelled ? boardString("实时讲话已结束。") : error.localizedDescription }
            if tap { engine.inputNode.removeTap(onBus:0) }
            engine.stop(); closeInput = nil
            _ = TeacherDictation.releaseAudio(audioOwner)
            if configured { try? session.setActive(false,options:.notifyOthersOnDeactivation) }
            if opened {
                let ending = Task { @MainActor in try await board.call(room,"scene","E"+id) }
                do { _ = try await ending.value } catch { note += boardString(" 白板结束确认未收到。") }
            }
            job = nil; active = false
        }
    }
}
@MainActor private struct LiveSpeechButton: View {
    @ObservedObject var board: BoardControl
    let room: Connection
    @ObservedObject var live: SpeechSession
    let iconOnly: Bool
    let beforeStart: () -> Void

    var body: some View {
        let title = live.active ? boardString("结束讲话") : boardString("开始实时讲话")
        Button {
            if live.active { live.stop() }
            else { beforeStart(); live.start(board, room: room) }
        } label: {
            VStack(spacing: 8) {
                Image(systemName: live.active ? "stop.circle.fill" : "mic.fill")
                    .font(iconOnly ? .title3 : .title)
                if !iconOnly {
                    Text(title).font(.subheadline.weight(.semibold))
                        .multilineTextAlignment(.center).fixedSize(horizontal: false, vertical: true)
                }
            }.frame(maxWidth: .infinity, minHeight: iconOnly ? 36 : 112)
        }
        .buttonStyle(BoardPressStyle(live.active ? .prominent : .bordered))
        .tint(live.active ? Color.red : Color.accentColor)
        .accessibilityLabel(title)
        .disabled(board.busy && !live.active)
    }
}

private final class CallMicrophonePackets {
    private let lock = NSLock()
    private var pending = Data()

    func append(_ data: Data) {
        lock.lock()
        defer { lock.unlock() }
        pending.append(data)
        if pending.count > 12800 { pending.removeFirst(pending.count - 12800) }
    }

    func take() -> Data {
        lock.lock()
        defer { lock.unlock() }
        let output = pending
        pending = Data()
        return output
    }
}

private final class NativeVideoHealth: NSObject, RTCVideoRenderer {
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

private struct NativeRTCVideo: UIViewRepresentable {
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

private struct NativeICE: Decodable {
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

private struct NativeSignal: Codable {
    let type: String
    var sdp: String? = nil
}

private func makeVoicePCMBuffer(_ pcm: Data, format: AVAudioFormat) -> AVAudioPCMBuffer? {
    guard !pcm.isEmpty, pcm.count.isMultiple(of: 2) else { return nil }
    let count = pcm.count / 2
    guard let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(count)),
          let destination = buffer.floatChannelData?[0] else { return nil }
    buffer.frameLength = AVAudioFrameCount(count)
    pcm.withUnsafeBytes { (source: UnsafeRawBufferPointer) in
        for i in 0..<count {
            let bits = UInt16(source[2 * i]) | (UInt16(source[2 * i + 1]) << 8)
            destination[i] = Float(Int16(bitPattern: bits)) / 32768
        }
    }
    return buffer
}

@MainActor private final class BoardListening: ObservableObject {
    @Published private(set) var mask = 0
    @Published private(set) var status = ""
    private let engine = AVAudioEngine()
    private let player = AVAudioPlayerNode()
    private let format = AVAudioFormat(commonFormat: .pcmFormatFloat32, sampleRate: 16000, channels: 1, interleaved: false)!
    private var worker: Task<Void, Never>?
    private var cycle = 0
    private var playbackGeneration = 0
    private var queuedSamples = 0
    private var audioActive = false
    private var prebufferSamples = 4800  // 300 ms of 16 kHz audio
    private var prebufferDeadline: Task<Void, Never>?


    func toggle(_ source: Int, board: BoardControl, room: Connection) {
        mask ^= source
        status = ""
        if mask == 0 {
            stop()
        } else {
            resetPlayback()
            start(board: board, room: room)
        }
    }

    func stop() {
        mask = 0
        cycle += 1
        resetPlayback()
        if audioActive {
            engine.stop()
            try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
            audioActive = false
        }
    }

    private func start(board: BoardControl, room: Connection) {
        guard worker == nil else { return }
        let generation = cycle
        worker = Task {
            var requestedAudio = false
            do {
                if generation == cycle, mask != 0 {
                    try startPlayback()
                    var reconnectAt: TimeInterval?
                    while generation == cycle, mask != 0 {
                        let requested = mask
                        requestedAudio = true
                        let started = ProcessInfo.processInfo.systemUptime
                        let reply: String
                        do {
                            reply = try await board.call(room, "plan", "audmon|\(requested)", observing: true)
                            reconnectAt = nil
                            status = ""
                        } catch {
                            if generation != cycle { break }
                            let tick = ProcessInfo.processInfo.systemUptime
                            if reconnectAt == nil {
                                reconnectAt = tick
                                resetPlayback()
                            }
                            guard tick - (reconnectAt ?? tick) < 45 else { throw error }
                            status = boardString("正在恢复白板声音…")
                            try await Task.sleep(nanoseconds: 1_000_000_000)
                            continue
                        }
                        guard generation == cycle else { break }
                        guard requested == mask else { continue }
                        guard reply.hasPrefix("A1|") else { throw BoardError(boardString("请更新白板端和学校服务器以启用声音监听。")) }
                        if reply == "A1|stopped" { throw BoardError(boardString("白板声音监听已停止。")) }
                        if reply.count > 3 {
                            guard let pcm = Data(base64Encoded: String(reply.dropFirst(3))),
                                  pcm.count <= 32000, pcm.count.isMultiple(of: 2) else {
                                throw BoardError(boardString("白板返回的音频格式无效。"))
                            }
                            play(pcm)
                        }
                        // Count network time toward the polling interval.
                        let interval: TimeInterval = reply == "A1|" ? 0.12 : 0.10
                        let remaining = interval - (ProcessInfo.processInfo.systemUptime - started)
                        if remaining > 0 {
                            try await Task.sleep(nanoseconds: UInt64(remaining * 1_000_000_000))
                        }
                    }
                }
            } catch {
                if generation == cycle {
                    status = error.localizedDescription
                    stop()
                }
            }
            if requestedAudio { _ = try? await board.call(room, "plan", "audmon|0", observing: true) }
            worker = nil
            if mask != 0 { start(board: board, room: room) }
        }
    }

    private func startPlayback() throws {
        let session = AVAudioSession.sharedInstance()
        try session.setCategory(.playback, mode: .default)
        try session.setActive(true)
        audioActive = true
        if player.engine == nil {
            engine.attach(player)
            engine.connect(player, to: engine.mainMixerNode, format: format)
        }
        try engine.start()
    }

    private func resetPlayback() {
        playbackGeneration += 1
        queuedSamples = 0
        prebufferDeadline?.cancel()
        prebufferDeadline = nil
        prebufferSamples = 4800
        if player.engine != nil { player.stop() }
    }

    private func beginBufferedPlayback() {
        prebufferDeadline?.cancel()
        prebufferDeadline = nil
        guard audioActive, queuedSamples > 0, !player.isPlaying else { return }
        player.play()
    }

    private func play(_ pcm: Data) {
        guard let buffer = makeVoicePCMBuffer(pcm, format: format) else { return }
        // Cap accumulated latency after a long suspension without flushing on normal bursts.
        if queuedSamples + Int(buffer.frameLength) > 40000 { resetPlayback() }
        schedule(buffer)
        guard !player.isPlaying else { return }
        if queuedSamples >= prebufferSamples {
            beginBufferedPlayback()
        } else if prebufferDeadline == nil {
            // Play short sounds even if capture goes idle or the next network request stalls.
            let delay = UInt64(prebufferSamples) * 1_000_000_000 / 16000
            prebufferDeadline = Task {
                do { try await Task.sleep(nanoseconds: delay) } catch { return }
                beginBufferedPlayback()
            }
        }
    }

    private func schedule(_ buffer: AVAudioPCMBuffer) {
        let generation = playbackGeneration
        let count = Int(buffer.frameLength)
        queuedSamples += count
        player.scheduleBuffer(buffer, completionCallbackType: .dataPlayedBack) { _ in
            Task { @MainActor [weak self] in
                guard let self, self.playbackGeneration == generation else { return }
                self.queuedSamples = max(0, self.queuedSamples - count)
                if self.queuedSamples == 0 && self.player.isPlaying {
                    self.player.pause()
                    self.prebufferSamples = min(12800, self.prebufferSamples + 1600)
                }
            }
        }
    }
}

@MainActor private struct BoardListeningControls: View {
    @ObservedObject var listening: BoardListening
    let board: BoardControl
    let room: Connection

    var body: some View {
        HStack(spacing: 8) {
            sourceButton(boardString("电脑声音"), icon: "speaker.wave.2", source: 1)
            sourceButton(boardString("教室麦克风"), icon: "mic", source: 2)
        }
        .controlSize(.small)
    }

    private func sourceButton(_ title: String, icon: String, source: Int) -> some View {
        let enabled = listening.mask & source != 0
        return Button { listening.toggle(source, board: board, room: room) } label: {
            Label(title, systemImage: enabled ? icon + ".fill" : icon)
        }
        .buttonStyle(BoardPressStyle(.prominent))
        .tint(enabled ? BoardPalette.active : Color(uiColor: .darkGray))
        .accessibilityValue(enabled ? boardString("开") : boardString("关"))
    }
}

@MainActor private final class NativeCall: ObservableObject {
    @Published private(set) var active = false
    @Published private(set) var microphone = false
    @Published private(set) var frame: UIImage?
    @Published private(set) var outputMuted = false
    @Published private(set) var rtcVideo: RTCVideoTrack?
    @Published private(set) var status = ""
    private let network = URLSession(configuration: .ephemeral, delegate: NoRedirect(), delegateQueue: nil)
    private var engine = AVAudioEngine()
    private var player = AVAudioPlayerNode()
    private let format = AVAudioFormat(commonFormat: .pcmFormatFloat32, sampleRate: 16000, channels: 1, interleaved: false)!
    private let packets = CallMicrophonePackets()
    private var callTask: Task<Void, Never>?
    private let audioOwner = UUID()
    private var videoTask: Task<Void, Never>?
    private var queuedSamples = 0
    private var playbackGeneration = 0
    private var videoSession = false
    private var ready = false
    private var micTap = false
    private var rtcConnected = false
    private var rtcTask: Task<Void, Never>?
    private var rtcConnection: RTCPeerConnection?
    private var rtcAudio: RTCAudioTrack?
    private var health: NativeVideoHealth?
    private lazy var rtcFactory = RTCPeerConnectionFactory(encoderFactory: RTCDefaultVideoEncoderFactory(),
                                                          decoderFactory: RTCDefaultVideoDecoderFactory())

    func toggleOutputMute() {
        outputMuted.toggle()
        applyOutputMute()
    }

    private func applyOutputMute() {
        player.volume = outputMuted ? 0 : 1
        for transceiver in rtcConnection?.transceivers ?? [] {
            if let track = transceiver.receiver.track as? RTCAudioTrack {
                track.isEnabled = !outputMuted
            }
        }
    }

    // 配置实时通话音频图；开启麦克风时先不启动引擎，待 inputNode 挂载 tap 后再启动，避免 iOS 返回 0 Hz 采样率。
    private func configurePlayback(recording: Bool, startEngine: Bool = true) throws {
        playbackGeneration += 1
        queuedSamples = 0
        if player.engine != nil { player.stop() }
        engine.stop()
        // A playback-only graph must not retain the previous microphone input node.
        engine = AVAudioEngine()
        player = AVAudioPlayerNode()
        let session = AVAudioSession.sharedInstance()
        if recording {
            try session.setCategory(.playAndRecord, mode: videoSession ? .default : .voiceChat,
                                    options: [.defaultToSpeaker, .allowBluetooth])
        } else {
            try session.setCategory(.playback, mode: .default)
        }
        try session.setActive(true)
        engine.attach(player)
        engine.connect(player, to: engine.mainMixerNode, format: format)
        player.volume = outputMuted ? 0 : 1
        if startEngine {
            try engine.start()
            player.play()
        }
    }

    func start(room: Connection, video: Bool) {
        guard callTask == nil else { return }
        TeacherDictation.claimAudio(audioOwner)
        active = true
        frame = nil
        status = boardString("正在连接教室…")
        callTask = Task {
            var id: String?
            do {
                videoSession = video
                try configurePlayback(recording: !video)
                let started = try await request(room, "start", body: Data((video ? "V" : "A").utf8))
                let sessionID = String(decoding: started ?? Data(), as: UTF8.self)
                guard sessionID.range(of: "^[a-f0-9]{32}$", options: .regularExpression) != nil else {
                    throw BoardError(boardString("服务器返回的通话会话无效。"))
                }
                id = sessionID
                try Task.checkCancellation()
                ready = true
                RTCAudioSession.sharedInstance().useManualAudio = true
                RTCAudioSession.sharedInstance().isAudioEnabled = false
                rtcTask = Task { await upgrade(room, id: sessionID, video: video) }
                status = video ? boardString("HTTPS 视频通话中") : boardString("HTTPS 语音通话中")
                if video {
                    videoTask = Task {
                        while !Task.isCancelled {
                            do {
                                if rtcConnected {
                                    try await Task.sleep(nanoseconds: 200_000_000)
                                    continue
                                }
                                guard let picture = try await request(room, "video", id: sessionID) else { return }
                                if !rtcConnected, !picture.isEmpty, let image = UIImage(data: picture) { frame = image }
                                try await Task.sleep(nanoseconds: 70_000_000)
                            } catch {
                                if Task.isCancelled { return }
                                try? await Task.sleep(nanoseconds: 400_000_000)
                            }
                        }
                    }
                }
                var split = true
                while !Task.isCancelled {
                    if rtcConnected && !video {
                        _ = try await request(room, split ? "audio" : "media", id: sessionID, body: Data([0, 0]))
                        try await Task.sleep(nanoseconds: 900_000_000)
                        continue
                    }
                    let pcm = packets.take()
                    let payload = Data([UInt8(pcm.count >> 8), UInt8(pcm.count & 255)]) + pcm
                    var audio: Data?
                    if split { audio = try await request(room, "audio", id: sessionID, body: payload) }
                    if audio == nil {
                        split = false
                        videoTask?.cancel()
                        audio = try await request(room, "media", id: sessionID, body: payload)
                    }
                    guard let reply = audio else {
                        throw BoardError(boardString("通话已结束。"))
                    }
                    guard reply.count >= 3 else { throw BoardError(boardString("通话音频格式无效。")) }
                    let length = Int(reply[1]) * 256 + Int(reply[2])
                    guard length.isMultiple(of: 2), length <= reply.count - 3 else {
                        throw BoardError(boardString("通话音频格式无效。"))
                    }
                    if video || !rtcConnected, length > 0 { play(reply.subdata(in: 3..<(3 + length))) }
                    if !rtcConnected, video, !split, reply.count > 3 + length,
                       let image = UIImage(data: reply.subdata(in: (3 + length)..<reply.count)) { frame = image }
                    try await Task.sleep(nanoseconds: 90_000_000)
                }
            } catch {
                if !Task.isCancelled { status = error.localizedDescription }
            }
            if Task.isCancelled { status = boardString("通话已结束") }
            ready = false
            rtcTask?.cancel()
            closeRTC()
            _ = await rtcTask?.value
            rtcTask = nil
            RTCAudioSession.sharedInstance().useManualAudio = false
            videoTask?.cancel()
            videoTask = nil
            disableMicrophone()
            playbackGeneration += 1
            if player.engine != nil { player.stop() }
            engine.stop()
            queuedSamples = 0
            _ = TeacherDictation.releaseAudio(audioOwner)
            try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
            if let id {
                let end = Task { try? await request(room, "end", id: id) }
                _ = await end.value
            }
            frame = nil
            active = false
            callTask = nil
        }
    }

    func stop() { callTask?.cancel(); disableMicrophone() }

    func toggleMicrophone() async {
        if microphone {
            disableMicrophone()
            if videoSession { restoreMediaPlayback() }
            return
        }
        guard ready else { return }
        let allowed = await withCheckedContinuation { continuation in
            AVAudioSession.sharedInstance().requestRecordPermission { continuation.resume(returning: $0) }
        }
        guard ready, !microphone else { return }
        guard allowed else { status = boardString("请在 iPhone 设置中允许使用麦克风。"); return }
        if videoSession {
            do { try configurePlayback(recording: true, startEngine: false) }
            catch {
                status = boardString("无法启用麦克风。")
                restoreMediaPlayback()
                return
            }
        }
        enableMicrophone()
        if videoSession && !microphone { restoreMediaPlayback() }
    }

    private func restoreMediaPlayback() {
        do { try configurePlayback(recording: false) }
        catch { status = boardString("无法恢复媒体播放，请重新连接教室。") }
    }

    // 挂载输入 tap 前先停止 AVAudioEngine，确保 iOS 在 .playAndRecord 下正确初始化硬件 inputNode。
    private func enableMicrophone() {
        if rtcConnected && !videoSession {
            rtcAudio?.isEnabled = true
            microphone = true
            return
        }
        let wasRunning = engine.isRunning
        if wasRunning { engine.stop() }
        let input = engine.inputNode
        let inputFormat = input.outputFormat(forBus: 0)
        guard inputFormat.sampleRate >= 8000, inputFormat.channelCount > 0,
              inputFormat.commonFormat == .pcmFormatFloat32, !inputFormat.isInterleaved else {
            if wasRunning { try? engine.start(); player.play() }
            status = boardString("当前麦克风格式不可用。"); return
        }
        let packetizer = SpeechPackets(packetBytes: 3200)
        let queue = packets
        input.installTap(onBus: 0, bufferSize: 1024, format: inputFormat) { buffer, _ in
            packetizer.consume(buffer, rate: inputFormat.sampleRate) { queue.append($0) }
        }
        do {
            engine.prepare()
            try engine.start()
            player.play()
            micTap = true
            microphone = true
        } catch {
            input.removeTap(onBus: 0)
            status = boardString("无法启用麦克风。")
        }
    }

    private func disableMicrophone() {
        if micTap {
            engine.inputNode.removeTap(onBus: 0)
            micTap = false
        }
        rtcAudio?.isEnabled = false
        microphone = false
        _ = packets.take()
    }

    private func upgrade(_ room: Connection, id: String, video: Bool) async {
        for attempt in 0..<3 {
            guard ready, !Task.isCancelled else { return }
            if attempt != 0 { try? await Task.sleep(nanoseconds: 15_000_000_000) }
            guard ready, !Task.isCancelled else { return }
            do {
                let peer = try await connectRTC(room, id: id, video: video)
                try Task.checkCancellation()
                let track = peer.transceivers.compactMap { $0.receiver.track as? RTCVideoTrack }.first
                if video && track == nil { throw BoardError(boardString("白板 WebRTC 视频不可用。")) }
                let mic = microphone
                if !video {
                    disableMicrophone()
                    playbackGeneration += 1
                    queuedSamples = 0
                    player.stop()
                    engine.stop()
                }

                if video, let track {
                    let tracker = NativeVideoHealth()
                    track.add(tracker)
                    health = tracker
                    rtcVideo = track
                }
                applyOutputMute()
                rtcConnected = true
                if !video {
                    RTCAudioSession.sharedInstance().isAudioEnabled = true
                    if mic { enableMicrophone() }
                }
                status = boardString("WebRTC 通话中")

                var disconnectedSince: Date?
                while ready && !Task.isCancelled {
                    let state = peer.iceConnectionState
                    if state == .failed || state == .closed || health?.stalled == true { break }
                    if state == .disconnected {
                        let now = Date()
                        if let since = disconnectedSince, now.timeIntervalSince(since) > 3.5 { break }
                        if disconnectedSince == nil { disconnectedSince = now }
                    } else { disconnectedSince = nil }
                    try await Task.sleep(nanoseconds: 400_000_000)
                }
            } catch {
                if !ready || Task.isCancelled { return }
            }
            guard ready, !Task.isCancelled else { return }
            let mic = microphone
            if rtcConnected && !video { disableMicrophone() }
            closeRTC()
            if !video && !engine.isRunning {
                do {
                    try AVAudioSession.sharedInstance().setActive(true)
                    try engine.start()
                    player.play()
                    if mic { enableMicrophone() }
                } catch {
                    status = boardString("无法恢复 HTTPS 音频。")
                }
            }
            if engine.isRunning { status = boardString("HTTPS 通话中") }
            if let payload = try? JSONEncoder().encode(NativeSignal(type: "fallback")) {
                _ = try? await request(room, "signal", id: id, body: payload)
            }
        }
    }

    // 信令交换成功不代表首帧已经到达，界面和回退逻辑还需跟踪实际媒体状态。
    private func connectRTC(_ room: Connection, id: String, video: Bool) async throws -> RTCPeerConnection {
        let config = RTCConfiguration()
        config.sdpSemantics = .unifiedPlan
        if let raw = try? await request(room, "ice", id: id),
           let ice = try? JSONDecoder().decode(NativeICE.self, from: raw), !ice.iceServers.isEmpty {
            config.iceServers = ice.iceServers.map {
                RTCIceServer(urlStrings: $0.urls, username: $0.username, credential: $0.credential)
            }
        }
        try Task.checkCancellation()
        let constraints = RTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil)
        guard let peer = rtcFactory.peerConnection(with: config, constraints: constraints, delegate: nil) else {
            throw BoardError(boardString("无法启动 WebRTC。"))
        }
        rtcConnection = peer
        if !video {
            let audio = rtcFactory.audioTrack(with: rtcFactory.audioSource(with: constraints), trackId: "iphone")
            audio.isEnabled = false
            rtcAudio = audio
            let audioInit = RTCRtpTransceiverInit()
            audioInit.direction = .sendRecv
            _ = peer.addTransceiver(with: audio, init: audioInit)
        }
        if video {
            let videoInit = RTCRtpTransceiverInit()
            videoInit.direction = .recvOnly
            _ = peer.addTransceiver(of: .video, init: videoInit)
        }
        let offer: RTCSessionDescription = try await withCheckedThrowingContinuation { continuation in
            peer.offer(for: constraints) { description, error in
                if let description { continuation.resume(returning: description) }
                else { continuation.resume(throwing: error ?? BoardError(boardString("无法生成 WebRTC 握手。"))) }
            }
        }
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            peer.setLocalDescription(offer) { error in
                if let error { continuation.resume(throwing: error) } else { continuation.resume() }
            }
        }
        let gatherUntil = Date().addingTimeInterval(2.5)
        while peer.iceGatheringState != .complete && Date() < gatherUntil {
            try await Task.sleep(nanoseconds: 100_000_000)
        }
        guard let local = peer.localDescription else { throw BoardError(boardString("WebRTC 握手未就绪。")) }
        let payload = try JSONEncoder().encode(NativeSignal(type: "offer", sdp: local.sdp))
        _ = try await request(room, "signal", id: id, body: payload)
        let answerUntil = Date().addingTimeInterval(10)
        var answer: RTCSessionDescription?
        while answer == nil && Date() < answerUntil {
            try Task.checkCancellation()
            if let data = try await request(room, "signal", id: id) {
                for line in String(decoding: data, as: UTF8.self).split(separator: "\n") {
                    guard let reply = try? JSONDecoder().decode(NativeSignal.self, from: Data(line.utf8)) else { continue }
                    if reply.type == "unavailable" { throw BoardError(boardString("白板未启用 WebRTC。")) }
                    if reply.type == "answer", let sdp = reply.sdp {
                        answer = RTCSessionDescription(type: .answer, sdp: sdp)
                        break
                    }
                }
            }
        }
        guard let answer else { throw BoardError(boardString("WebRTC 握手超时。")) }
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            peer.setRemoteDescription(answer) { error in
                if let error { continuation.resume(throwing: error) } else { continuation.resume() }
            }
        }
        let connectUntil = Date().addingTimeInterval(6)
        while Date() < connectUntil {
            try Task.checkCancellation()
            switch peer.iceConnectionState {
            case .connected, .completed: return peer
            case .failed, .closed: throw BoardError(boardString("无法建立 WebRTC 通道。"))
            default: try await Task.sleep(nanoseconds: 100_000_000)
            }
        }
        throw BoardError(boardString("WebRTC 连接超时。"))
    }

    private func closeRTC() {
        if let health { rtcVideo?.remove(health) }
        rtcVideo = nil
        health = nil
        rtcAudio = nil
        rtcConnected = false
        RTCAudioSession.sharedInstance().isAudioEnabled = false
        rtcConnection?.close()
        rtcConnection = nil
    }

    private func play(_ pcm: Data) {
        guard let buffer = makeVoicePCMBuffer(pcm, format: format) else { return }
        let count = Int(buffer.frameLength)
        if queuedSamples > 9600 {
            playbackGeneration += 1
            player.stop()
            player.play()
            queuedSamples = 0
        }
        let generation = playbackGeneration
        queuedSamples += count
        player.scheduleBuffer(buffer, completionCallbackType: .dataPlayedBack) { _ in
            Task { @MainActor [weak self] in
                guard let self, self.playbackGeneration == generation else { return }
                self.queuedSamples = max(0, self.queuedSamples - count)
            }
        }
    }

    private func request(_ room: Connection, _ action: String, id: String? = nil, body: Data = Data()) async throws -> Data? {
        let url = room.base.appendingPathComponent("call").appendingPathComponent(action)
        var req = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: action == "start" ? 10 : 5)
        req.httpMethod = "POST"
        req.httpBody = body
        req.setValue("1", forHTTPHeaderField: "X-Board-Client")
        req.setValue(room.token, forHTTPHeaderField: "X-Board-Key")
        req.setValue(id, forHTTPHeaderField: "X-Device-Session")
        let (data, response) = try await network.data(for: req)
        switch (response as? HTTPURLResponse)?.statusCode {
        case 200, 204: return data
        case 404 where action == "audio" || action == "video": return nil
        default:
            let error = String(decoding: data, as: UTF8.self)
            let errors = ["busy": boardString("教室正在通话。"), "not-ready": boardString("白板离线或通话组件尚未就绪。"),
                          "camera-off": boardString("白板摄像头未启用。"), "denied": boardString("请重新登录并检查教室权限。")]
            throw BoardError(errors[error] ?? boardString("无法连接教室通话。"))
        }
    }
}

@MainActor private struct NativeCallSheet: View {
    @Environment(\.boardFamily) private var boardFamily
    let room: Connection
    @StateObject private var call = NativeCall()
    @AppStorage("teacher.call.video") private var video = true
    @State private var expandedVideo = false
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var phase

    var body: some View {
        ZStack {
            if expandedVideo { fullScreenVideo }
            else { callControls }
        }
        .onChange(of: call.active) { if !$0 { expandedVideo = false } }
        .onDisappear { call.stop() }
        .onChange(of: phase) { if $0 == .background { call.stop() } }
        .onReceive(NotificationCenter.default.publisher(for: AVAudioSession.interruptionNotification)) { _ in call.stop() }
    }

    private var outputMuteButton: some View {
        Button { call.toggleOutputMute() } label: {
            Image(systemName: call.outputMuted ? "speaker.slash.fill" : "speaker.wave.2.fill")
                .frame(minWidth: 32, minHeight: 32)
        }
        .accessibilityLabel(call.outputMuted ? boardString("恢复手机声音") : boardString("静音手机播放"))
    }

    private var hasVideo: Bool { call.rtcVideo != nil || call.frame != nil }

    @ViewBuilder private var videoPicture: some View {
        if let track = call.rtcVideo {
            NativeRTCVideo(track: track)
        } else if let frame = call.frame {
            Image(uiImage: frame).resizable().scaledToFit()
        }
    }

    private var fullScreenVideo: some View {
        GeometryReader { geometry in
            let size = geometry.size
            let portrait = size.height > size.width
            ZStack {
                if hasVideo {
                    videoPicture.frame(maxWidth: .infinity, maxHeight: .infinity)
                } else {
                    ProgressView(boardString("正在接收画面…")).tint(.white).foregroundStyle(.white)
                }
            }
            .frame(width: portrait ? size.height : size.width, height: portrait ? size.width : size.height)
            .overlay(alignment: .topLeading) {
                outputMuteButton
                    .frame(width: 44, height: 44)
                    .foregroundStyle(.white)
                    .background(BoardPalette.mediaBar.opacity(0.90), in: Circle())
                    .padding(12)
            }
            .overlay(alignment: .topTrailing) {
                Button { expandedVideo = false } label: {
                    Image(systemName: "arrow.down.right.and.arrow.up.left")
                        .font(.body.weight(.semibold))
                        .frame(width: 44, height: 44)
                        .foregroundStyle(.white)
                        .background(BoardPalette.mediaBar.opacity(0.90), in: Circle())
                }
                .accessibilityLabel(boardString("退出全屏"))
                .padding(12)
            }
            .rotationEffect(.degrees(portrait ? 90 : 0))
            .position(x: size.width / 2, y: size.height / 2)
        }
        .background(Color.black.ignoresSafeArea())
        .statusBarHidden(true)
        .persistentSystemOverlays(.hidden)
    }

    private var callControls: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    Text(room.label)
                        .font(.title2.weight(.semibold))
                        .accessibilityAddTraits(.isHeader)
                    ZStack {
                        Color.black
                        if hasVideo {
                            videoPicture
                        } else {
                            VStack(spacing: 10) {
                                Image(systemName: video ? "video" : "waveform").font(.largeTitle)
                                Text(call.active ? boardString("正在接通") : video ? boardString("等待视频") : boardString("语音通话"))
                                    .font(.subheadline)
                            }
                            .foregroundStyle(.white.opacity(0.8))
                            .padding(16)
                        }
                    }
                    .aspectRatio(16 / 9, contentMode: .fit)
                    .clipShape(RoundedRectangle(cornerRadius: 20))
                    .overlay(alignment: .bottomTrailing) {
                        if hasVideo {
                            Button { expandedVideo = true } label: {
                                Label(boardString("全屏"), systemImage: "arrow.up.left.and.arrow.down.right")
                                    .font(.subheadline.weight(.semibold))
                                    .padding(9)
                                    .foregroundStyle(.white)
                                    .background(.black.opacity(0.75), in: Capsule())
                            }
                            .padding(12)
                        }
                    }
                    if !call.active {
                        Picker(boardString("通话模式"), selection: $video) {
                            Text(boardString("视频通话")).tag(true)
                            Text(boardString("语音通话")).tag(false)
                        }.pickerStyle(.segmented)
                    }
                    if !call.status.isEmpty {
                        Label(call.status, systemImage: "waveform")
                            .font(.footnote).foregroundStyle(.secondary)
                    }
                }
                .frame(maxWidth: 680)
                .padding(18)
                .frame(maxWidth: .infinity)
            }
            .background { BoardBackdrop() }
            .safeAreaInset(edge: .bottom, spacing: 0) {
                HStack(spacing: 10) {
                    if call.active {
                        outputMuteButton.buttonStyle(BoardPressStyle(.bordered))
                        Button { Task { await call.toggleMicrophone() } } label: {
                            Label(call.microphone ? boardString("关闭麦克风") : boardString("开启麦克风"),
                                  systemImage: call.microphone ? "mic.fill" : "mic.slash")
                                .labelStyle(.iconOnly).frame(minWidth: 32, minHeight: 32)
                        }
                        .buttonStyle(BoardPressStyle(.bordered))
                        .accessibilityValue(call.microphone ? boardString("开") : boardString("关"))
                    }
                    Button {
                        if call.active { call.stop() } else { call.start(room: room, video: video) }
                    } label: {
                        Label(call.active ? boardString("结束通话") : boardString("开始通话"),
                              systemImage: call.active ? "phone.down.fill" : "phone.fill")
                            .frame(maxWidth: .infinity, minHeight: 32)
                    }
                    .buttonStyle(BoardPressStyle(.prominent))
                    .tint(call.active ? BoardPalette.recording : boardFamily.action)
                }
                .padding(.horizontal, 18).padding(.vertical, 10)
                .background { BoardActionBar() }
            }
            .boardBar()
            .navigationTitle(boardString("实时通话"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button(boardString("关闭")) { call.stop(); dismiss() } }
            }
        }
    }
}

private struct ReadCountPicker: View {
    @Binding var count: Int
    var body: some View {
        Picker(boardString("本条朗读次数"), selection: $count) {
            Text(boardString("沿用教室默认")).tag(0)
            ForEach(1...10, id: \.self) { n in Text(boardString("%d 遍", n)).tag(n) }
        }
    }
}

@MainActor private struct GroupPanel: View {
    @ObservedObject var board: BoardControl
    @AppStorage("teacher.group.count") private var count = 0
    @AppStorage("teacher.group.rooms") private var savedRooms = Data()
    @State private var message = ""
    @Environment(\.dismiss) private var dismiss
    private var selected: Set<URL> {
        let saved = (try? JSONDecoder().decode(Set<URL>.self, from: savedRooms)) ?? []
        return saved.intersection(board.rooms.map(\.base))
    }
    var body: some View {
        NavigationStack {
            Form {
                Section(boardString("选择要操作的教室")) {
                    ForEach(board.rooms, id: \.base) { room in
                        Toggle(room.label, isOn: Binding(get: { selected.contains(room.base) }, set: { on in
                            var rooms = selected
                            if on { rooms.insert(room.base) } else { rooms.remove(room.base) }
                            if let encoded = try? JSONEncoder().encode(rooms) { savedRooms = encoded }
                        }))
                    }
                }
                Section(boardString("朗读文字")) { TextEditor(text: $message).frame(minHeight: 90); ReadCountPicker(count: $count) }
                Section {
                    BoardRowButton(boardString("让所选白板朗读")) { board.sendGroup(to: selected, stop: false, message: message, count: count); dismiss() }
                        .disabled(selected.isEmpty || message.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    BoardRowButton(boardString("停止所选白板并退出"), role: .destructive) { board.sendGroup(to: selected, stop: true, message: ""); dismiss() }
                        .disabled(selected.isEmpty)
                }
            }.boardForm().boardBar().navigationTitle(boardString("多教室操作")).onAppear { message = board.text }
             .toolbar { ToolbarItem(placement: .cancellationAction) { Button(boardString("取消")) { dismiss() } } }
        }
    }
}

// The session runs on a serial queue so camera startup and dismissal cannot race.
private final class BoardCameraController: UIViewController, AVCaptureMetadataOutputObjectsDelegate {
    var onResult: ((Result<String, BoardError>) -> Void)?
    private let capture = AVCaptureSession()
    private let cameraQueue = DispatchQueue(label: "classboard.qr.camera")
    private var preview: AVCaptureVideoPreviewLayer?
    private var active = false
    private var returned = false
    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .black
        let layer = AVCaptureVideoPreviewLayer(session: capture)
        layer.videoGravity = .resizeAspectFill
        view.layer.addSublayer(layer)
        preview = layer
    }
    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        active = true
        if AVCaptureDevice.authorizationStatus(for: .video) == .notDetermined {
            AVCaptureDevice.requestAccess(for: .video) { [weak self] _ in
                DispatchQueue.main.async { self?.openCamera() }
            }
        } else { openCamera() }
    }
    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        preview?.frame = view.bounds
        if let c = preview?.connection, c.isVideoOrientationSupported,
           let orientation = view.window?.windowScene?.interfaceOrientation {
            switch orientation {
            case .landscapeLeft: c.videoOrientation = .landscapeLeft
            case .landscapeRight: c.videoOrientation = .landscapeRight
            case .portraitUpsideDown: c.videoOrientation = .portraitUpsideDown
            default: c.videoOrientation = .portrait
            }
        }
    }
    override func viewWillDisappear(_ animated: Bool) {
        active = false
        super.viewWillDisappear(animated)
        let session = capture
        cameraQueue.async { if session.isRunning { session.stopRunning() } }
    }
    private func finish(_ result: Result<String, BoardError>) {
        guard active, !returned else { return }
        returned = true
        onResult?(result)
    }
    private func openCamera() {
        guard active, !returned else { return }
        guard AVCaptureDevice.authorizationStatus(for: .video) == .authorized else {
            finish(.failure(BoardError(boardString("请在 iPhone 设置中允许课堂白板访问相机，或手动填写地址。"))))
            return
        }
        let session = capture
        cameraQueue.async { [weak self] in
            guard let self else { return }
            if session.inputs.isEmpty {
                session.beginConfiguration()
                let output = AVCaptureMetadataOutput()
                guard let camera = AVCaptureDevice.default(for: .video),
                      let input = try? AVCaptureDeviceInput(device: camera), session.canAddInput(input) else {
                    session.commitConfiguration()
                    DispatchQueue.main.async { self.finish(.failure(BoardError(boardString("相机暂时不可用，请手动填写地址。")))) }
                    return
                }
                session.addInput(input)
                guard session.canAddOutput(output) else {
                    session.removeInput(input)
                    session.commitConfiguration()
                    DispatchQueue.main.async { self.finish(.failure(BoardError(boardString("相机不支持扫码，请手动填写地址。")))) }
                    return
                }
                session.addOutput(output)
                guard output.availableMetadataObjectTypes.contains(.qr) else {
                    session.removeOutput(output)
                    session.removeInput(input)
                    session.commitConfiguration()
                    DispatchQueue.main.async { self.finish(.failure(BoardError(boardString("相机不支持二维码，请手动填写地址。")))) }
                    return
                }
                output.setMetadataObjectsDelegate(self, queue: .main)
                output.metadataObjectTypes = [.qr]
                session.commitConfiguration()
            }
            if !session.isRunning { session.startRunning() }
        }
    }
    func metadataOutput(_ output: AVCaptureMetadataOutput, didOutput objects: [AVMetadataObject], from connection: AVCaptureConnection) {
        for case let object as AVMetadataMachineReadableCodeObject in objects where object.type == .qr {
            if let value = object.stringValue { finish(.success(value)); return }
        }
    }
}
private struct CameraScanner: UIViewControllerRepresentable {
    let onResult: (Result<String, BoardError>) -> Void
    func makeUIViewController(context: Context) -> BoardCameraController {
        let camera = BoardCameraController()
        camera.onResult = onResult
        return camera
    }
    func updateUIViewController(_ controller: BoardCameraController, context: Context) {}
}

private enum RemotePacket {
    static func mouse(_ op: UInt8, _ x: UInt16, _ y: UInt16) -> Data {
        Data([77, op, UInt8(x & 255), UInt8(x >> 8), UInt8(y & 255), UInt8(y >> 8)])
    }
    static func drag(_ x1: UInt16, _ y1: UInt16, _ x2: UInt16, _ y2: UInt16) -> Data {
        Data([77, 71, UInt8(x1 & 255), UInt8(x1 >> 8), UInt8(y1 & 255), UInt8(y1 >> 8),
              UInt8(x2 & 255), UInt8(x2 >> 8), UInt8(y2 & 255), UInt8(y2 >> 8)])
    }
    static func wheel(_ x: UInt16, _ y: UInt16, _ delta: Int16) -> Data {
        let d = Int16(max(-1200, min(1200, Int(delta))))
        return Data([77, 87, UInt8(x & 255), UInt8(x >> 8), UInt8(y & 255), UInt8(y >> 8),
                     UInt8(truncatingIfNeeded: d), UInt8(truncatingIfNeeded: d >> 8)])
    }
    static func key(_ vk: UInt8, _ mods: UInt8 = 0) -> Data {
        Data([77, 75, vk, mods & 7])
    }
    static func text(_ raw: String) -> Data? {
        let clean = raw.replacingOccurrences(of: "\r\n", with: "\n").replacingOccurrences(of: "\r", with: "\n")
        var utf = Data()
        for ch in clean {
            let scalars = ch.unicodeScalars
            if scalars.contains(where: { $0.value < 32 && $0.value != 10 }) { continue }
            let piece = Data(String(ch).utf8)
            if utf.count + piece.count > 400 { break }
            utf.append(piece)
        }
        guard !utf.isEmpty else { return nil }
        return Data([77, 84]) + utf
    }
}

private enum RemoteDeckKey: String, CaseIterable, Identifiable {
    case previous = "上一页"
    case next = "下一页"
    case scrollUp = "向上滚动"
    case scrollDown = "向下滚动"
    case text = "输入文字"
    case space = "空格"
    case enter = "回车"
    case escape = "Esc"
    case refresh = "F5"

    var id: String { rawValue }

    func perform(send: (Data) -> Void, onText: () -> Void) {
        switch self {
        case .previous: send(RemotePacket.key(37))
        case .next: send(RemotePacket.key(39))
        case .scrollUp: send(RemotePacket.wheel(32768, 32768, 240))
        case .scrollDown: send(RemotePacket.wheel(32768, 32768, -240))
        case .text: onText()
        case .space: send(RemotePacket.key(32))
        case .enter: send(RemotePacket.key(13))
        case .escape: send(RemotePacket.key(27))
        case .refresh: send(RemotePacket.key(116))
        }
    }
}

@MainActor private struct RemoteDeckBar: View {
    @Binding var clickMode: UInt8
    let send: (Data) -> Void
    let onText: () -> Void
    var onKeyboard: (() -> Void)? = nil
    var keyboardExpanded = false

    var body: some View {
        HStack(spacing: 8) {
            Picker(boardString("鼠标模式"), selection: $clickMode) {
                Text(boardString("左键")).tag(UInt8(76))
                Text(boardString("双击")).tag(UInt8(68))
                Text(boardString("右键")).tag(UInt8(82))
                Text(boardString("拖拽")).tag(UInt8(71))
            }
            .pickerStyle(.segmented)
            .colorScheme(.dark)
            if let onKeyboard {
                Button(action: onKeyboard) { keyboardLabel }
                    .buttonStyle(BoardPressStyle(.bordered)).tint(.white)
                    .accessibilityValue(keyboardExpanded ? boardString("开") : boardString("关"))
            } else {
                Menu {
                    ForEach(RemoteDeckKey.allCases) { key in
                        Button(boardString(key.rawValue)) { key.perform(send: send, onText: onText) }
                    }
                } label: { keyboardLabel }
                    .buttonStyle(BoardPressStyle(.bordered)).tint(.white)
            }
        }
        .padding(.horizontal, 10).padding(.vertical, 6)
        .background(Color(white: 0.14), in: RoundedRectangle(cornerRadius: 12))
    }

    private var keyboardLabel: some View {
        Label(boardString("键盘和滚动"), systemImage: keyboardExpanded ? "keyboard.chevron.compact.down" : "keyboard")
            .labelStyle(.iconOnly).frame(minWidth: 40, minHeight: 36)
    }
}

@MainActor private struct HDCanvas: View {
    @ObservedObject var board: BoardControl
    let room: Connection
    var onPhotoDrag: ((CGSize) -> Void)? = nil
    var rotated = false
    var localViewport = false
    var showZoomControls = true
    var remoteControl = false
    var clickMode: UInt8 = 76
    var onRemoteSend: ((Data) -> Void)? = nil
    @State private var image: UIImage?
    @State private var note = boardString("正在连接教室…")
    @State private var recovering = false
    @Environment(\.scenePhase) private var phase
    @State private var lastPhotoTranslation = CGSize.zero
    @State private var zoom = CGFloat(1)
    @GestureState private var pinch = CGFloat(1)
    @State private var pan = CGSize.zero
    @GestureState private var translation = CGSize.zero
    @State private var ripplePos: CGPoint? = nil

    var body: some View {
        GeometryReader { geo in
            ZStack {
                Color.black
                if let image {
                    let frame = pictureRect(image, in: geo.size)
                    Image(uiImage: image).resizable()
                        .frame(width: frame.width, height: frame.height)
                        .position(x: frame.midX, y: frame.midY)
                }
                else {
                    VStack(spacing: 10) {
                        Image(systemName: "display").font(.title2)
                        Text(note).font(.footnote).multilineTextAlignment(.center)
                    }
                    .foregroundStyle(.white.opacity(0.82))
                    .padding(20)
                }
                if let ripplePos {
                    Circle()
                        .stroke(Color.blue, lineWidth: 2.5)
                        .background(Circle().fill(Color.blue.opacity(0.25)))
                        .frame(width: 28, height: 28)
                        .position(ripplePos)
                        .allowsHitTesting(false)
                }
            }
            .overlay(alignment: .topLeading) {
                if recovering && image != nil {
                    Label(boardString("正在重连"), systemImage: "arrow.clockwise")
                        .font(.caption)
                        .foregroundStyle(.white)
                        .padding(.horizontal, 10).padding(.vertical, 6)
                        .background(.black.opacity(0.75), in: Capsule())
                        .padding(10)
                        .allowsHitTesting(false)
                }
            }
            .clipped()
            .contentShape(Rectangle())
            .gesture(DragGesture(minimumDistance: remoteControl ? 0 : onPhotoDrag == nil ? 3 : 7)
                .updating($translation) { value, current, _ in
                    if localViewport && !remoteControl { current = value.translation }
                }
                .onChanged { value in
                    sendPhotoMovement(value.translation, size: geo.size)
                }
                .onEnded { value in
                    if remoteControl {
                        if !recovering { handleRemoteGesture(value, size: geo.size) }
                    } else if localViewport, let image {
                        pan = clampedPan(CGSize(width: pan.width + value.translation.width,
                                               height: pan.height + value.translation.height),
                                         image: image, size: geo.size, scale: zoom)
                    } else {
                        sendPhotoMovement(value.translation, size: geo.size)
                    }
                    lastPhotoTranslation = .zero
                }, including: localViewport || remoteControl || onPhotoDrag != nil ? .all : .none)
            .simultaneousGesture(MagnificationGesture()
                .updating($pinch) { value, current, _ in current = value }
                .onEnded {
                    zoom = min(4, max(1, zoom * $0))
                    if let image { pan = clampedPan(pan, image: image, size: geo.size, scale: zoom) }
                }, including: localViewport && !remoteControl ? .all : .none)
            .overlay(alignment: .topLeading) {
                if localViewport && showZoomControls && !recovering, let pixels = image?.cgImage {
                    Text("\(pixels.width) × \(pixels.height)")
                        .font(.caption.monospacedDigit()).foregroundStyle(.white)
                        .padding(.horizontal, 8).padding(.vertical, 4)
                        .background(.black.opacity(0.74), in: Capsule()).padding(8)
                        .allowsHitTesting(false)
                }
            }
            .overlay(alignment: .bottomLeading) {
                if localViewport && showZoomControls && !remoteControl && image != nil {
                    HStack(spacing: 2) {
                        Button { changeZoom(zoom / 1.25, size: geo.size) } label: {
                            Image(systemName: "minus").frame(minWidth: 40, minHeight: 40)
                        }.accessibilityLabel(boardString("缩小画面"))
                        Button { changeZoom(1, size: geo.size) } label: {
                            Text(boardString("适应")).font(.footnote).frame(minWidth: 44, minHeight: 40)
                        }.accessibilityLabel(boardString("适应屏幕"))
                        Button { changeZoom(zoom * 1.25, size: geo.size) } label: {
                            Image(systemName: "plus").frame(minWidth: 40, minHeight: 40)
                        }.accessibilityLabel(boardString("放大画面"))
                    }
                    .buttonStyle(BoardPressStyle(.plain)).foregroundStyle(.white)
                    .background(.black.opacity(0.74), in: Capsule()).padding(8)
                }
            }
        }
        .task(id: phase) {
            guard phase == .active else { image = nil; recovering = false; return }
            var hash: String? = room.base.scheme == "https" ? "00000000" : nil
            var original = false
            if localViewport && hash != nil {
                original = (try? await board.call(room, "previewquality", observing: true)) == "original1"
            }
            var failures = 0
            var unchangedFrames = 0
            while !Task.isCancelled {
                do {
                    let frame = try await board.previewFrame(for: room, hash: hash, original: original)
                    try Task.checkCancellation()
                    failures = 0
                    recovering = false
                    switch frame {
                    case let .image(next, nextHash):
                        image = next
                        hash = nextHash
                        unchangedFrames = 0
                    case .unchanged:
                        unchangedFrames = min(unchangedFrames + 1, 6)
                    case .idle:
                        image = nil
                        note = boardString("白板当前没有课堂展示")
                        try await Task.sleep(nanoseconds: 850_000_000)
                        continue
                    case .stopped:
                        image = nil
                        note = boardString("白板端已停止共享")
                        return
                    }
                    // 画面连续静止时逐步放宽轮询间隔（450ms -> 750ms -> 1200ms），画面变化或操控时立即恢复。
                    let viewingDelay: UInt64 = unchangedFrames >= 5 ? 1_200_000_000 : unchangedFrames >= 2 ? 750_000_000 : 450_000_000
                    let editingDelay: UInt64 = unchangedFrames >= 3 ? 480_000_000 : 220_000_000
                    try await Task.sleep(nanoseconds: onPhotoDrag != nil ? editingDelay : remoteControl ? 220_000_000 : viewingDelay)
                } catch PreviewFailure.unsupported {
                    hash = original ? "00000000" : nil
                    original = false
                } catch PreviewFailure.denied {
                    guard !Task.isCancelled else { return }
                    image = nil
                    recovering = false
                    note = boardString("请重新登录并核对这个教室的访问权限")
                    return
                } catch {
                    guard !Task.isCancelled else { return }
                    failures = min(failures + 1, 3)
                    recovering = true
                    note = error is PreviewFailure ? boardString("画面数据异常，正在重试") : error.localizedDescription
                    let retry = [600_000_000, 1_200_000_000, 2_400_000_000][failures - 1]
                    do { try await Task.sleep(nanoseconds: UInt64(retry)) } catch { return }
                }
            }
        }
        .onDisappear { image = nil; lastPhotoTranslation = .zero; ripplePos = nil; recovering = false }
    }
    private func fittedSize(_ image: UIImage, in size: CGSize, zoom: CGFloat) -> CGSize {
        let scale = min(size.width / image.size.width, size.height / image.size.height) * zoom
        return CGSize(width: image.size.width * scale, height: image.size.height * scale)
    }

    private func clampedPan(_ offset: CGSize, image: UIImage, size: CGSize, scale: CGFloat) -> CGSize {
        let fitted = fittedSize(image, in: size, zoom: scale)
        let x = max(0, (fitted.width - size.width) / 2)
        let y = max(0, (fitted.height - size.height) / 2)
        return CGSize(width: min(x, max(-x, offset.width)), height: min(y, max(-y, offset.height)))
    }

    private func pictureRect(_ image: UIImage, in size: CGSize) -> CGRect {
        let scale = min(4, max(1, zoom * pinch))
        let fitted = fittedSize(image, in: size, zoom: scale)
        let offset = clampedPan(CGSize(width: pan.width + translation.width, height: pan.height + translation.height),
                               image: image, size: size, scale: scale)
        return CGRect(x: (size.width - fitted.width) / 2 + offset.width,
                      y: (size.height - fitted.height) / 2 + offset.height,
                      width: fitted.width, height: fitted.height)
    }

    private func changeZoom(_ requested: CGFloat, size: CGSize) {
        guard let image else { return }
        zoom = min(4, max(1, requested))
        pan = clampedPan(pan, image: image, size: size, scale: zoom)
    }

    private func mapPoint(_ pt: CGPoint, size: CGSize, clamp: Bool = false) -> (UInt16, UInt16)? {
        guard let image, image.size.width > 0, image.size.height > 0 else { return nil }
        let rect = pictureRect(image, in: size)
        guard rect.width > 0, rect.height > 0 else { return nil }
        let nx = (pt.x - rect.minX) / rect.width, ny = (pt.y - rect.minY) / rect.height
        guard clamp || (nx >= 0 && nx <= 1 && ny >= 0 && ny <= 1) else { return nil }
        return (UInt16((min(1, max(0, nx)) * 65535).rounded()),
                UInt16((min(1, max(0, ny)) * 65535).rounded()))
    }
    private func showRipple(_ pt: CGPoint) {
        ripplePos = pt
        Task {
            try? await Task.sleep(nanoseconds: 240_000_000)
            if ripplePos == pt { ripplePos = nil }
        }
    }
    private func handleRemoteGesture(_ v: DragGesture.Value, size: CGSize) {
        guard let start = mapPoint(v.startLocation, size: size) else { return }
        let end = mapPoint(v.location, size: size, clamp: true) ?? start
        showRipple(v.location)
        let dist = hypot(v.translation.width, v.translation.height)
        if clickMode == 71 || (clickMode == 76 && dist > 12) {
            onRemoteSend?(RemotePacket.drag(start.0, start.1, end.0, end.1))
            return
        }
        onRemoteSend?(RemotePacket.mouse(clickMode, end.0, end.1))
    }
    // 手势给出的是当前预览中的位移，先按画面尺寸换算，再交给白板调整已展示的图片。
    // 这里只调整白板已展示图片的位置，不重新编码或上传媒体。
    private func sendPhotoMovement(_ translation: CGSize, size: CGSize) {
        guard let onPhotoDrag, let image, !recovering else { return }
        let fitted = fittedSize(image, in: size, zoom: 1)
        guard fitted.width > 0, fitted.height > 0 else { return }
        let dx = (translation.width - lastPhotoTranslation.width) * 10_000 / fitted.width
        let dy = (translation.height - lastPhotoTranslation.height) * 10_000 / fitted.height
        lastPhotoTranslation = translation
        onPhotoDrag(CGSize(width: dx, height: dy))
    }
}
@MainActor private struct InlineBoard: View {
    @ObservedObject var board:BoardControl
    let room:Connection
    var active = true
    @State private var expanded=false
    var body:some View {
        DisclosureGroup(boardString("白板实时画面"),isExpanded:$expanded) {
            if expanded && active {
                HDCanvas(board: board, room: room)
                    .aspectRatio(16 / 9, contentMode: .fit)
                    .clipShape(RoundedRectangle(cornerRadius: 12))
            }
        }.onDisappear {expanded=false}
    }
}
private enum BoardPhotoAdjustment {
    case move(CGSize)
    case zoom(String)

    var payload: Data {
        switch self {
        case .zoom(let command): return Data(command.utf8)
        case .move(let offset):
            let x = Int16(min(10_000, max(-10_000, offset.width)).rounded())
            let y = Int16(min(10_000, max(-10_000, offset.height)).rounded())
            return Data([80, UInt8(truncatingIfNeeded: x), UInt8(truncatingIfNeeded: x >> 8),
                         UInt8(truncatingIfNeeded: y), UInt8(truncatingIfNeeded: y >> 8)])
        }
    }
}

@MainActor private struct BoardPhotoPanel: View {
    @ObservedObject var board: BoardControl
    let room: Connection
    @Environment(\.dismiss) private var dismiss
    @Environment(\.verticalSizeClass) private var verticalSize
    @ObservedObject var live: SpeechSession
    @State private var pending: [BoardPhotoAdjustment] = []
    @State private var worker: Task<Void, Never>?
    @State private var note = ""
    @State private var photoSocket: URLSessionWebSocketTask?
    @State private var lastPhotoSocketUse = 0.0
    @State private var retryPhotoSocketAt = 0.0

    var body: some View {
        NavigationStack {
            VStack(spacing: 10) {
                HDCanvas(board: board, room: room, onPhotoDrag: { enqueue(.move($0)) })
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .clipShape(RoundedRectangle(cornerRadius: 14))
                    .accessibilityLabel(boardString("白板上的图片"))
                VStack(spacing: 8) {
                    HStack(spacing: 6) {
                        adjustmentButton(boardString("向左移动"), icon: "arrow.left", action: .move(CGSize(width: -500, height: 0)))
                        adjustmentButton(boardString("向上移动"), icon: "arrow.up", action: .move(CGSize(width: 0, height: -500)))
                        adjustmentButton(boardString("向下移动"), icon: "arrow.down", action: .move(CGSize(width: 0, height: 500)))
                        adjustmentButton(boardString("向右移动"), icon: "arrow.right", action: .move(CGSize(width: 500, height: 0)))
                    }
                    ViewThatFits(in: .horizontal) {
                        zoomControls(iconOnly: false).fixedSize(horizontal: true, vertical: false)
                        zoomControls(iconOnly: true)
                    }
                    if !note.isEmpty || verticalSize != .compact {
                        Text(note.isEmpty ? boardString("拖动预览或点方向键，移动白板上的图片。") : note)
                            .font(.footnote).foregroundStyle(.secondary).multilineTextAlignment(.center)
                    }
                }
                .frame(maxWidth: .infinity)
            }
            .padding(12)
            .background { BoardBackdrop() }
            .boardBar().navigationTitle(boardString("调整白板图片"))
            .toolbar {
                ToolbarItem(placement: .navigationBarLeading) {
                    if live.active {
                        Button(role: .destructive) { live.stop() } label: {
                            Label(boardString("结束讲话"), systemImage: "stop.circle.fill")
                        }.tint(.red)
                    }
                }
            }
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button(boardString("完成")) { dismiss() } } }
            .onDisappear {
                worker?.cancel()
                pending.removeAll()
                closePhotoSocket()
            }
        }
    }

    private func zoomControls(iconOnly: Bool) -> some View {
        HStack(spacing: 6) {
            adjustmentButton(boardString("左旋"), icon: "rotate.left", action: .zoom("L"), iconOnly: iconOnly)
            adjustmentButton(boardString("右旋"), icon: "rotate.right", action: .zoom("R"), iconOnly: iconOnly)
            adjustmentButton(boardString("缩小"), icon: "minus", action: .zoom("-"), iconOnly: iconOnly)
            adjustmentButton(boardString("适应并居中"), icon: "arrow.down.right.and.arrow.up.left", action: .zoom("="), iconOnly: iconOnly)
            adjustmentButton(boardString("放大"), icon: "plus", action: .zoom("+"), iconOnly: iconOnly)
        }
    }

    private func adjustmentButton(_ title: String, icon: String, action: BoardPhotoAdjustment, iconOnly: Bool = true) -> some View {
        Button { enqueue(action) } label: {
            Group {
                if iconOnly { Image(systemName: icon) }
                else { Label(title, systemImage: icon) }
            }.frame(minWidth: 24)
        }
        .buttonStyle(BoardPressStyle(.bordered))
        .accessibilityLabel(title)
    }

    private func closePhotoSocket() {
        photoSocket?.cancel(with: .goingAway, reason: nil)
        photoSocket = nil
    }

    private func move(_ payload: Data, revision: Int) async throws -> String {
        if revision >= LocalBoardRoute.revisionBase {
            closePhotoSocket()
            return try await board.call(room, "scene", revision: revision, payload: payload, observing: true)
        }
        let tick = ProcessInfo.processInfo.systemUptime
        if tick - lastPhotoSocketUse > 20 { closePhotoSocket() }
        if photoSocket == nil, tick >= retryPhotoSocketAt, let candidate = board.openPhotoSocket(room) {
            photoSocket = candidate
            do {
                guard case .string("photo1") = try await candidate.receive() else {
                    throw BoardError(boardString("无法连接白板。"))
                }
            } catch {
                closePhotoSocket()
                retryPhotoSocketAt = tick + 30
                try Task.checkCancellation()
            }
        }
        guard let socket = photoSocket else {
            return try await board.call(room, "scene", revision: revision, payload: payload, observing: true)
        }
        var value = UInt32(revision).bigEndian
        let frame = withUnsafeBytes(of: &value) { Data($0) } + payload
        do {
            try await socket.send(.data(frame))
            guard case .string(let packet) = try await socket.receive(),
                  packet.hasPrefix("200|") else {
                throw BoardError(boardString("白板的图片展示已经改变。"))
            }
            lastPhotoSocketUse = ProcessInfo.processInfo.systemUptime
            return String(packet.dropFirst(4))
        } catch {
            closePhotoSocket()
            throw error
        }
    }

    private func enqueue(_ adjustment: BoardPhotoAdjustment) {
        if case let .move(delta) = adjustment, case let .move(previous)? = pending.last {
            pending[pending.count-1] = .move(CGSize(width: previous.width+delta.width, height: previous.height+delta.height))
        } else if pending.count < 8 {
            pending.append(adjustment)
        }
        guard worker == nil, !pending.isEmpty else { return }
        worker = Task {
            defer { worker = nil }
            do {
                let status = try await board.call(room, "status", observing: true).components(separatedBy: "|")
                guard status.count == 2, status[0] == "photo", var revision = Int(status[1]) else {
                    throw BoardError(boardString("请先确认白板正在展示图片。"))
                }
                note = ""
                while !pending.isEmpty {
                    try Task.checkCancellation()
                    let command = pending.removeFirst()
                    let raw: String
                    if case .move = command {
                        raw = try await move(command.payload, revision: revision)
                    } else {
                        raw = try await board.call(room, "scene", revision: revision,
                                                   payload: command.payload, observing: true)
                    }
                    let reply = raw.components(separatedBy: "|")
                    guard reply.count == 2, reply[0] == "photo", let next = Int(reply[1]) else {
                        throw BoardError(boardString("白板的图片展示已经改变。"))
                    }
                    revision = next
                }
            } catch {
                pending.removeAll()
                if !Task.isCancelled { note = error.localizedDescription }
            }
        }
    }
}

// Ask the scene that owns the preview to rotate. BoardViewport keeps its
// rotated layout for windows that cannot enter landscape.
@MainActor private struct BoardLandscapeRequest: UIViewRepresentable {
    final class Anchor: UIView {
        private weak var scene: UIWindowScene?
        private var restorePortrait = false

        override func didMoveToWindow() {
            super.didMoveToWindow()
            guard let window, let scene = window.windowScene, self.scene !== scene else { return }
            self.scene = scene
            DispatchQueue.main.async { [weak self, weak scene] in
                guard let self, let scene, self.window?.windowScene === scene,
                      scene.interfaceOrientation.isPortrait else { return }
                self.restorePortrait = true
                self.window?.rootViewController?.setNeedsUpdateOfSupportedInterfaceOrientations()
                scene.requestGeometryUpdate(.iOS(interfaceOrientations: .landscape))
            }
        }

        func restore() {
            guard let scene, restorePortrait else { return }
            self.scene = nil
            restorePortrait = false
            DispatchQueue.main.async { [weak scene] in
                guard let scene, scene.interfaceOrientation.isLandscape else { return }
                scene.requestGeometryUpdate(.iOS(interfaceOrientations: .portrait))
            }
        }
    }

    func makeUIView(context: Context) -> Anchor {
        let anchor = Anchor()
        anchor.isUserInteractionEnabled = false
        return anchor
    }

    func updateUIView(_ uiView: Anchor, context: Context) {}

    static func dismantleUIView(_ uiView: Anchor, coordinator: ()) {
        uiView.restore()
    }
}

@MainActor private struct BoardViewport: View {
    @Environment(\.boardFamily) private var boardFamily
    @ObservedObject var board:BoardControl
    @ObservedObject var listening: BoardListening
    let room: Connection
    @Binding var remoteControl: Bool
    @Binding var clickMode: UInt8
    @Binding var remoteStatus: String
    let sendRemote: (Data) -> Void
    @AppStorage("teacher.preview.showBar") private var showBar = true
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var showTextAlert = false
    @State private var textDraft = ""
    @State private var keyboardExpanded = false
    @Environment(\.dismiss) private var dismiss
    private var canRemote: Bool { room.base.scheme == "https" }
    var body:some View {
        GeometryReader { g in
            let portrait=g.size.height>g.size.width
            VStack(spacing: 0) {
                HDCanvas(board:board,room:room,localViewport:true,showZoomControls:showBar,remoteControl:remoteControl,clickMode:clickMode,onRemoteSend:sendRemote)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .overlay(alignment: .bottom) {
                        if showBar && remoteControl && keyboardExpanded { keyboardPanel }
                    }
                if showBar {
                    VStack(spacing: 6) {
                        if remoteControl {
                            RemoteDeckBar(clickMode: $clickMode, send: sendRemote, onText: { showTextAlert = true },
                                          onKeyboard: { keyboardExpanded.toggle() }, keyboardExpanded: keyboardExpanded)
                        }
                        if !listening.status.isEmpty || !remoteStatus.isEmpty {
                            Text(listening.status.isEmpty ? remoteStatus : listening.status)
                                .font(.caption).foregroundStyle(.white).lineLimit(1)
                        }
                        HStack(spacing: 8) {
                            if canRemote { BoardListeningControls(listening: listening, board: board, room: room) }
                            Spacer(minLength: 0)
                            if canRemote {
                                Button(remoteControl ? boardString("切回浏览") : boardString("操控白板")) {
                                    remoteControl.toggle()
                                    keyboardExpanded = false
                                    remoteStatus = ""
                                }
                                .buttonStyle(BoardPressStyle(.prominent)).tint(remoteControl ? BoardPalette.active : boardFamily.action)
                            }
                            Button(boardString("隐藏工具栏")) {
                                keyboardExpanded = false
                                withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.2)) { showBar = false }
                            }
                            .buttonStyle(BoardPressStyle(.bordered)).tint(.white)
                            Button { dismiss() } label: { Image(systemName: "xmark") }
                                .buttonStyle(BoardPressStyle(.bordered)).tint(.white).accessibilityLabel(boardString("结束预览"))
                        }.controlSize(.small)
                    }
                    .padding(.horizontal, 12).padding(.vertical, 6)
                    .background(BoardPalette.mediaBar)
                }
            }
            .frame(width: portrait ? g.size.height : g.size.width,
                   height: portrait ? g.size.width : g.size.height)
            .overlay(alignment: .topTrailing) {
                if !showBar {
                    Button {
                        withAnimation(reduceMotion ? nil : .easeInOut(duration: 0.2)) { showBar = true }
                    } label: {
                        Label(boardString("显示工具栏"), systemImage: "slider.horizontal.3")
                            .font(.subheadline.weight(.semibold))
                            .padding(.horizontal, 14)
                            .frame(minHeight: 44)
                            .foregroundStyle(.white)
                            .background(BoardPalette.mediaBar.opacity(0.95), in: Capsule())
                    }
                    .buttonStyle(BoardPressStyle(.plain))
                    .padding(12)
                }
            }
            .rotationEffect(.degrees(portrait ? 90 : 0))
            .position(x: g.size.width / 2, y: g.size.height / 2)
            .animation(nil, value: portrait)
        }
        .background(Color.black.ignoresSafeArea())
        .background { BoardLandscapeRequest() }
        .alert(boardString("发送到白板输入框"), isPresented: $showTextAlert) {
            TextField(boardString("输入文字"), text: $textDraft)
            Button(boardString("发送")) {
                if let pkt = RemotePacket.text(textDraft) { sendRemote(pkt) }
                textDraft = ""
            }
            Button(boardString("取消"), role: .cancel) { textDraft = "" }
        }
    }

    // Keep the expanded buttons in the viewport so they share its landscape transform
    // even when the system keeps the window in portrait.
    private var keyboardPanel: some View {
        ScrollView(.horizontal) {
            HStack(spacing: 6) {
                ForEach(RemoteDeckKey.allCases) { key in
                    Button {
                        keyboardExpanded = false
                        key.perform(send: sendRemote, onText: { showTextAlert = true })
                    } label: {
                        Text(boardString(key.rawValue)).font(.subheadline)
                            .fixedSize()
                            .frame(minHeight: 36)
                    }
                }
            }
            .padding(6)
        }
        .fixedSize(horizontal: false, vertical: true)
        .buttonStyle(BoardPressStyle(.bordered)).tint(.white)
        .background(BoardPalette.mediaBar.opacity(0.96), in: RoundedRectangle(cornerRadius: 12))
        .padding([.horizontal, .bottom], 8)
    }
}

@MainActor private struct RoomPresence: View {
    let room: Connection
    let board: BoardControl
    @Environment(\.scenePhase) private var phase
    @Binding var feedback: String
    @State private var label = boardString("正在查询白板状态…")
    var body: some View {
        HStack(spacing: 6) {
            Circle()
                .fill(label.hasPrefix(boardString("白板在线")) ? Color.green : Color.secondary)
                .frame(width: 6, height: 6)
                .accessibilityHidden(true)
            Text(label).font(.footnote)
        }
            .task(id: phase) {
                guard phase == .active else { return }
                label = boardString("正在查询白板状态…")
                let states = ["offline":boardString("白板离线"), "idle":boardString("白板在线 · 待机"), "text":boardString("白板在线 · 展示文字"),
                              "read":boardString("白板在线 · 正在朗读"), "photo":boardString("白板在线 · 展示图片"), "audio":boardString("白板在线 · 播放音频")]
                while !Task.isCancelled {
                    do {
                        let reply = try await board.call(room, "status", observing: true)
                        try Task.checkCancellation()
                        let fields = reply.components(separatedBy:"|")
                        label = fields.count == 2 && Int(fields[1]) != nil ? states[fields[0]] ?? boardString("白板状态未知") : boardString("白板状态未知")
                        if fields.first == "offline" { feedback = boardString("白板离线") }
                        else if let f = try? await board.call(room,"plan","feedback",observing:true), f.hasPrefix("B1|") {
                            try Task.checkCancellation()
                            feedback = String(f.dropFirst(3))
                        } else if !Task.isCancelled { feedback = boardString("暂时无法读取回应") }
                    } catch {
                        guard !Task.isCancelled else { return }
                        feedback = boardString("暂时无法读取回应")
                        label = boardString("状态未知 · 请检查连接或班级授权")
                    }
                    do { try await Task.sleep(nanoseconds: 5_000_000_000) } catch { return }
                }
            }
    }
}

private struct DraftClipboard: View {
    let text: String
    var body: some View {
        HStack(spacing: 4) {
            Button { UIPasteboard.general.string = text } label: {
                Image(systemName: "doc.on.doc").frame(width: 36, height: 36)
            }.disabled(text.isEmpty).accessibilityLabel(boardString("复制全文"))
            Button {
                UIApplication.shared.sendAction(#selector(UIResponderStandardEditActions.paste(_:)), to: nil, from: nil, for: nil)
            } label: {
                Image(systemName: "doc.on.clipboard").frame(width: 36, height: 36)
            }.accessibilityLabel(boardString("粘贴"))
        }.font(.body).buttonStyle(BoardPressStyle(.plain))
    }
}

private struct MessageBodyText: View {
    let text: String
    private static let detector = try? NSDataDetector(types: NSTextCheckingResult.CheckingType.link.rawValue)

    private var linked: AttributedString {
        var result = AttributedString(text)
        let range = NSRange(text.startIndex..., in: text)
        for match in Self.detector?.matches(in: text, range: range) ?? [] {
            guard let url = match.url, let scheme = url.scheme?.lowercased(),
                  ["http", "https"].contains(scheme), url.host != nil,
                  let stringRange = Range(match.range, in: text),
                  let start = AttributedString.Index(stringRange.lowerBound, within: result),
                  let end = AttributedString.Index(stringRange.upperBound, within: result) else { continue }
            let range = start..<end
            result[range].link = url
            result[range].underlineStyle = .single
        }
        return result
    }

    var body: some View {
        Text(linked).textSelection(.enabled)
            .contextMenu {
                Button { UIPasteboard.general.string = text } label: {
                    Label(boardString("复制消息"), systemImage: "doc.on.doc")
                }
            }
    }
}

private struct InboxEntry: Identifiable {
    let id: Int64
    let source: Connection
    let date: Date
    let text: String
    let hasImage: Bool
    var roomLabel: String { source.label }
}

@MainActor private struct ZoomableInboxImage: UIViewRepresentable {
    let image: UIImage

    func makeUIView(context: Context) -> ImageViewport { ImageViewport(frame: .zero) }
    func updateUIView(_ viewport: ImageViewport, context: Context) { viewport.show(image) }

    final class ImageViewport: UIScrollView, UIScrollViewDelegate {
        private let picture = UIImageView()
        private var viewportSize = CGSize.zero

        override init(frame: CGRect) {
            super.init(frame: frame)
            delegate = self
            minimumZoomScale = 1
            maximumZoomScale = 8
            contentInsetAdjustmentBehavior = .never
            picture.isAccessibilityElement = true
            picture.accessibilityTraits = .image
            picture.accessibilityLabel = boardString("白板来图")
            picture.accessibilityHint = boardString("双指捏合缩放，也可双击切换放大。")
            picture.accessibilityCustomActions = [
                UIAccessibilityCustomAction(name: boardString("放大"), target: self, selector: #selector(accessibilityZoomIn(_:))),
                UIAccessibilityCustomAction(name: boardString("缩小"), target: self, selector: #selector(accessibilityZoomOut(_:)))
            ]
            addSubview(picture)

            let doubleTap = UITapGestureRecognizer(target: self, action: #selector(toggleZoom(_:)))
            doubleTap.numberOfTapsRequired = 2
            addGestureRecognizer(doubleTap)
        }

        required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

        func show(_ image: UIImage) {
            guard picture.image !== image else { return }
            picture.image = image
            viewportSize = .zero
            setNeedsLayout()
        }

        override func layoutSubviews() {
            super.layoutSubviews()
            guard let image = picture.image, bounds.width > 0, bounds.height > 0,
                  viewportSize != bounds.size else { return }
            viewportSize = bounds.size
            setZoomScale(1, animated: false)
            let scale = min(1, min(bounds.width / image.size.width, bounds.height / image.size.height))
            picture.frame = CGRect(origin: .zero, size: CGSize(width: image.size.width * scale, height: image.size.height * scale))
            contentSize = picture.frame.size
            centerPicture()
            contentOffset = CGPoint(x: -contentInset.left, y: -contentInset.top)
        }

        func viewForZooming(in scrollView: UIScrollView) -> UIView? { picture }
        func scrollViewDidZoom(_ scrollView: UIScrollView) { centerPicture() }

        private func centerPicture() {
            let x = max(0, (bounds.width - picture.frame.width) / 2)
            let y = max(0, (bounds.height - picture.frame.height) / 2)
            contentInset = UIEdgeInsets(top: y, left: x, bottom: y, right: x)
        }

        @objc private func toggleZoom(_ tap: UITapGestureRecognizer) {
            if zoomScale > 1.01 {
                setZoomScale(1, animated: true)
                return
            }
            let point = tap.location(in: picture)
            let width = bounds.width / 2, height = bounds.height / 2
            zoom(to: CGRect(x: point.x - width / 2, y: point.y - height / 2, width: width, height: height), animated: true)
        }

        @objc private func accessibilityZoomIn(_ action: UIAccessibilityCustomAction) -> Bool {
            setZoomScale(min(maximumZoomScale, zoomScale * 1.5), animated: true)
            return true
        }

        @objc private func accessibilityZoomOut(_ action: UIAccessibilityCustomAction) -> Bool {
            setZoomScale(max(minimumZoomScale, zoomScale / 1.5), animated: true)
            return true
        }
    }
}

@MainActor private struct InboxImagePreview: View {
    @Environment(\.boardFamily) private var boardFamily
    @ObservedObject var board: BoardControl
    let entry: InboxEntry
    @Environment(\.dismiss) private var dismiss
    @State private var data: Data?
    @State private var image: UIImage?
    @State private var status = ""
    @State private var saving = false

    private func saveImage() async {
        guard let data, !saving else { return }
        saving = true
        defer { saving = false }
        let access = await PHPhotoLibrary.requestAuthorization(for: .addOnly)
        guard access == .authorized || access == .limited else {
            status = boardString("请在 iPhone 设置中允许课堂白板添加照片。")
            return
        }
        do {
            try await PHPhotoLibrary.shared().performChanges {
                PHAssetCreationRequest.forAsset().addResource(with: .photo, data: data, options: nil)
            }
            status = boardString("原图已保存到相册。")
        } catch { status = boardString("保存原图失败，请重试。") }
    }

    var body: some View {
        NavigationStack {
            Group {
                if let image {
                    ZoomableInboxImage(image: image).padding(12)
                } else if status.isEmpty { ProgressView(boardString("正在读取原图…")) }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .background { BoardBackdrop() }
            .safeAreaInset(edge: .bottom) {
                VStack(spacing: 8) {
                    if !status.isEmpty { Text(status).font(.footnote) }
                    if image != nil {
                        Button { Task { await saveImage() } } label: {
                            Label(saving ? boardString("正在保存…") : boardString("保存到相册"), systemImage: "arrow.down.to.line")
                        }
                        .buttonStyle(BoardPressStyle(.prominent)).tint(boardFamily.action)
                        .disabled(saving)
                    }
                }.frame(maxWidth: .infinity).padding(12).background { BoardActionBar() }
            }
            .navigationTitle(boardString("白板图片"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button(boardString("关闭")) { dismiss() } } }
            .task {
                do {
                    let bytes = try await board.inboxImage(entry)
                    guard let preview = UIImage(data: bytes) else { throw BoardError(boardString("图片格式无效。")) }
                    data = bytes
                    image = preview
                } catch {
                    if !Task.isCancelled { status = boardString("无法加载图片，请重新打开消息再试。") }
                }
            }
        }
    }
}

private struct InboxReplyRecord: Identifiable {
    let id: Int64
    let sourceID: String
    let date: Date
    let fullScreen: Bool
    let readAt: Int64?
    let text: String

    var deliveryStatus: String {
        if fullScreen { return boardString("已展示") }
        guard let readAt else { return boardString("已读状态未知") }
        return boardString(readAt > 0 ? "已读" : "未读")
    }
}

private struct InboxReplySourceExpired: LocalizedError {
    var errorDescription: String? { boardString("原消息已过期，无法回复。") }
}

private struct InboxReplyAttempt {
    let sourceID: Int64
    let text: String
    let fullScreen: Bool
    let nonce = UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased()

    static func body(_ draft: String) -> String {
        draft.components(separatedBy: .controlCharacters).joined(separator: " ")
            .trimmingCharacters(in: .whitespacesAndNewlines)
    }
}

private extension BoardControl {
    func inboxReplyWindow(for room: Connection) async -> String {
        switch try? await call(room, "replywindow", observing: true) {
        case "open": return boardString("白板发消息窗口已打开")
        case "closed": return boardString("白板发消息窗口已关闭")
        case "offline": return boardString("白板离线")
        default: return boardString("白板发消息窗口状态未知")
        }
    }

    // 回复关联到原来信及其教室。全屏展示和普通窗口回复通过不同路径确认成功。
    func sendInboxReply(_ reply: InboxReplyAttempt, to room: Connection) async throws {
        guard rooms.contains(where: {
            $0.base.host == room.base.host && $0.base.port == room.base.port && $0.token == room.token
        }) else { throw BoardError(boardString("此教室连接已更改，请刷新白板消息。")) }
        let request = "\(reply.sourceID)\n\(reply.nonce)\n\(reply.text)"
        if reply.fullScreen {
            try await deliver(room, "replydisplay", Data(request.utf8))
        } else {
            let ack = try await call(room, "reply", request, observing: true)
            guard ack == "reply-saved" else { throw BoardError(boardString("未获回复确认")) }
        }
    }

    // 服务端按序号倒序返回。重复首页表示旧服务器忽略了游标，继续请求会造成死循环。
    private func historyPages(_ room: Connection, _ action: String, _ body: String, after: Int64 = 0) async throws -> String {
        var before: Int?
        var result = ""
        while true {
            try Task.checkCancellation()
            let page = try await call(room, action, body, revision: before, observing: true, allowLocal: false)
            let rows = page.split(separator: "\n")
            guard let first = rows.first, let last = rows.last,
                  let newest = Int(first.prefix { $0 != "\t" }),
                  let oldest = Int(last.prefix { $0 != "\t" }),
                  newest < (before ?? Int.max) else { break }
            result += page
            if rows.count < (action == "inbox" ? 30 : 50) || Int64(oldest) <= after + 1 { break }
            before = oldest
        }
        return result
    }

    func replyHistory(for room: Connection) async throws -> [InboxReplyRecord] {
        let raw: String
        let reportsRead: Bool
        do {
            raw = try await historyPages(room, "replyhistory", "read")
            reportsRead = true
        } catch {
            try Task.checkCancellation()
            raw = try await call(room, "replyhistory", observing: true)
            reportsRead = false
        }
        return raw.split(separator: "\n").compactMap { row in
            let bodyIndex = reportsRead ? 5 : 4
            let fields = row.split(separator: "\t", maxSplits: bodyIndex, omittingEmptySubsequences: false)
            guard fields.count == bodyIndex + 1, let id = Int64(fields[0]), id > 0,
                  let time = Double(fields[2]), time.isFinite,
                  fields[3] == "window" || fields[3] == "display" else { return nil }
            return InboxReplyRecord(id: id, sourceID: String(fields[1]),
                                    date: Date(timeIntervalSince1970: time), fullScreen: fields[3] == "display",
                                    readAt: reportsRead ? Int64(fields[4]) : nil, text: String(fields[bodyIndex]))
        }
    }

    func inboxEntries(for room: Connection, after: Int64 = 0) async throws -> [InboxEntry] {
        let raw = try await historyPages(room, "inbox", "images", after: after)
        return raw.split(separator: "\n").compactMap { row in
            let fields = row.split(separator: "\t", maxSplits: 3, omittingEmptySubsequences: false)
            guard fields.count >= 3, let id = Int64(fields[0]), id > 0,
                  let time = Double(fields[1]), time.isFinite else { return nil }
            return InboxEntry(id: id, source: room, date: Date(timeIntervalSince1970: time),
                              text: String(fields[2]), hasImage: fields.count == 4 && fields[3] == "image")
        }
    }

    func inboxImage(_ entry: InboxEntry) async throws -> Data {
        try await exchange(entry.source, "inboximage", String(entry.id), observing: true)
    }
}

@MainActor private struct NativeInbox: View {
    @ObservedObject var board: BoardControl
    let room: Connection
    @Environment(\.dismiss) private var dismiss
    private struct ClassroomInbox: Identifiable {
        let source: Connection
        var entries: [InboxEntry]?
        var replies: [InboxReplyRecord]?
        var id: URL { source.base }

        // 最近一条白板来信的时间与序号，用于将最新收到消息的班级排到列表最上方。
        var latestReceived: (date: Date, id: Int64)? {
            entries?.max { a, b in a.date != b.date ? a.date < b.date : a.id < b.id }
                .map { ($0.date, $0.id) }
        }

        var conversation: [ConversationMessage] {
            let incoming = (entries ?? []).map(ConversationMessage.received)
            let outgoing = (replies ?? []).map(ConversationMessage.sent)
            return (incoming + outgoing).sorted { a, b in
                if a.date != b.date { return a.date < b.date }
                if a.outgoing != b.outgoing { return !a.outgoing }
                return a.sequence < b.sequence
            }
        }
    }

    private enum ConversationMessage: Identifiable {
        case received(InboxEntry)
        case sent(InboxReplyRecord)

        var id: String { "\(outgoing ? "sent" : "received")-\(sequence)" }
        var outgoing: Bool { if case .sent = self { return true }; return false }
        var sequence: Int64 {
            switch self { case .received(let entry): return entry.id; case .sent(let reply): return reply.id }
        }
        var date: Date {
            switch self { case .received(let entry): return entry.date; case .sent(let reply): return reply.date }
        }
        var text: String {
            switch self { case .received(let entry): return entry.text; case .sent(let reply): return reply.text }
        }
    }

    @State private var classrooms: [ClassroomInbox] = []
    @State private var refreshing = false
    @State private var error = ""
    @State private var loading = true
    @State private var messagePolicy: Bool?
    @State private var policyBusy = false
    @State private var policyError = ""

    private func loadMessagePolicy(_ allow: Bool? = nil) async {
        guard !policyBusy else { return }
        policyBusy = true
        policyError = ""
        defer { policyBusy = false }
        do {
            let command = allow.map { $0 ? "allow" : "block" } ?? ""
            let result = try await board.call(room, "messagepolicy", command, observing: true)
            guard result == "allowed" || result == "blocked" else { throw BoardError(boardString("发件状态无效")) }
            messagePolicy = result == "allowed"
        } catch {
            if !Task.isCancelled { policyError = boardString("无法更新白板发件设置，请检查服务器版本或连接。") }
        }
    }

    @State private var imageEntry: InboxEntry?
    @State private var deletingEntry: InboxEntry?
    @State private var hiddenEntries = Set<Int64>()
    @State private var historyVersion = 0
    @AppStorage("teacher.inbox.barkExpanded") private var barkExpanded = false

    private func delete(_ entry: InboxEntry) async {
        do {
            let ack = try await board.call(entry.source, "inboxdelete", String(entry.id), observing: true)
            guard ack == "deleted" else { throw BoardError(boardString("无法删除消息。")) }
            hiddenEntries.insert(entry.id)
            if let index = classrooms.firstIndex(where: { $0.id == entry.source.base }) {
                classrooms[index].entries?.removeAll { $0.id == entry.id }
            }
        } catch { self.error = boardString("无法删除消息，请检查连接或更新学校服务器。") }
    }

    var body: some View {
        NavigationStack {
            List {
                Section(boardString("当前控制教室 · 白板发件")) {
                    Text(room.label).font(.subheadline).foregroundStyle(.secondary)
                    if let messagePolicy {
                        Toggle(boardString("允许白板发件"), isOn: Binding(
                            get: { messagePolicy },
                            set: { value in Task { await loadMessagePolicy(value) } }
                        )).disabled(policyBusy)
                    } else if policyBusy { ProgressView(boardString("正在读取发件设置")) }
                    else { BoardRowButton(boardString("读取发件设置")) { Task { await loadMessagePolicy() } } }
                    if !policyError.isEmpty { Text(policyError).font(.footnote).foregroundStyle(.secondary) }
                }
                Section(boardString("班级对话")) {
                    if loading { ProgressView(boardString("正在读取")) }
                    if !error.isEmpty { Label(error, systemImage: "exclamationmark.circle") }
                    else if !loading && classrooms.isEmpty {
                        Text(boardString("暂无授权班级")).foregroundStyle(.secondary)
                    }
                    ForEach(classrooms) { group in
                        NavigationLink(value: group.id) { classroomRow(group) }
                    }
                }
                Section {
                    DisclosureGroup(boardString("Bark 通知设置"), isExpanded: $barkExpanded) {
                        BarkSettingsFields(board: board, room: room)
                    }
                }
            }
            .boardForm()
            .boardBar()
            .navigationTitle(boardString("白板消息"))
            .navigationDestination(for: URL.self) { id in
                ConversationView(board: board, id: id, classrooms: $classrooms, historyVersion: $historyVersion, refresh: refresh,
                                 openImage: { imageEntry = $0 },
                                 remove: { deletingEntry = $0 })
            }
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button(boardString("完成")) { dismiss() } } }
            .refreshable { await refresh() }
        }
        .task { await loadMessagePolicy() }
        .task { await refresh() }
        .sheet(item: $imageEntry) { entry in InboxImagePreview(board: board, entry: entry) }
        .alert(boardString("删除这条消息？"), isPresented: Binding(
            get: { deletingEntry != nil },
            set: { if !$0 { deletingEntry = nil } }
        ), presenting: deletingEntry) { entry in
            Button(boardString("删除"), role: .destructive) { Task { await delete(entry) } }
            Button(boardString("取消"), role: .cancel) {}
        } message: { _ in Text(boardString("消息将从当前学校账号的收件箱移除。")) }
    }

    private func classroomRow(_ group: ClassroomInbox) -> some View {
        VStack(alignment: .leading, spacing: 5) {
            Text(group.source.label).font(.headline)
            if let latest = group.conversation.last {
                Text(latest.text).lineLimit(1).font(.subheadline).foregroundStyle(.secondary)
                Text(latest.date.formatted()).font(.caption).foregroundStyle(.secondary)
            } else {
                Text(boardString("打开历史对话")).font(.subheadline).foregroundStyle(.secondary)
            }
        }.padding(.vertical, 5)
    }

    @MainActor private struct ConversationView: View {
        @ObservedObject var board: BoardControl
        let id: URL
        @Binding var classrooms: [ClassroomInbox]
        @Binding var historyVersion: Int
        @State private var confirmClear = false
        @State private var clearIncoming: Int64 = 0
        @State private var clearOutgoing: Int64 = 0
        let refresh: () async -> Void
        let openImage: (InboxEntry) -> Void
        let remove: (InboxEntry) -> Void

        @Environment(\.boardFamily) private var family
        @Environment(\.colorScheme) private var scheme
        @Environment(\.scenePhase) private var phase
        @FocusState private var editing: Bool
        @StateObject private var dictation = TeacherDictation()
        @State private var draft = ""
        @State private var quoted: InboxEntry?
        @State private var attempt: InboxReplyAttempt?
        @State private var fullScreen = false
        @State private var sending = false
        @State private var windowStatus = boardString("正在读取白板窗口状态…")
        @State private var status = ""
        @State private var statusTone = BoardNoticeTone.progress
        private var classroom: ClassroomInbox? { classrooms.first { $0.id == id } }
        private var target: InboxEntry? { quoted ?? classroom?.entries?.max(by: { $0.id < $1.id }) }

        private func send() async {
            let body = InboxReplyAttempt.body(draft)
            guard let source = classroom?.source, let target, !sending, !dictation.listening,
                  !body.isEmpty, draft.utf16.count <= 300 else { return }
            let reply = attempt.flatMap { $0.text == body && $0.fullScreen == fullScreen ? $0 : nil }
                ?? InboxReplyAttempt(sourceID: target.id, text: body, fullScreen: fullScreen)
            attempt = reply
            sending = true
            let originalDraft = draft
            withAnimation(.easeOut(duration: 0.12)) { draft = "" }
            status = ""
            defer { sending = false }
            do {
                try await board.sendInboxReply(reply, to: source)
                quoted = nil
                attempt = nil
                fullScreen = false
                statusTone = .success
                status = reply.fullScreen ? boardString("白板已确认全屏展示。") :
                    boardString("回复已保存，白板联网后可在发件窗口查看。")
                if let history = try? await board.replyHistory(for: source),
                   let index = classrooms.firstIndex(where: { $0.id == id && $0.source.token == source.token }) {
                    classrooms[index].replies = history
                }
            } catch is InboxReplySourceExpired {
                draft = originalDraft
                quoted = nil
                attempt = nil
                statusTone = .error
                status = boardString("原消息已过期，请刷新对话后重试。")
            } catch {
                draft = originalDraft
                statusTone = .error
                status = (error as? BoardError)?.localizedDescription ??
                    boardString("回复未获确认，请检查连接、教室权限或服务端版本后重试。")
            }
        }

        private func clearConversation() async {
            guard !sending, let source = classroom?.source else { return }
            sending = true
            defer { sending = false }
            do {
                let cursor = String(clearIncoming) + ":" + String(clearOutgoing)
                let ack = try await board.call(source, "chatclear", cursor, observing: true, allowLocal: false)
                guard ack == "cleared" else { throw BoardError(ack) }
                historyVersion += 1
                if let index = classrooms.firstIndex(where: { $0.id == id && $0.source.token == source.token }) {
                    classrooms[index].entries?.removeAll { $0.id <= clearIncoming }
                    classrooms[index].replies?.removeAll { $0.id <= clearOutgoing }
                }
                quoted = nil
                attempt = nil
                status = ""
                await refresh()
            } catch {
                statusTone = .error
                status = boardString("清空失败，请检查连接或更新学校服务器。")
            }
        }

        // 发件窗口状态和回复回执独立变化。只有回复摘要变化后才需要重新读取多页历史。
        private func pollWindow() async {
            guard let source = classroom?.source, phase == .active else { return }
            windowStatus = boardString("正在读取白板窗口状态…")
            var lastStamp: String?
            while !Task.isCancelled {
                let value = await board.inboxReplyWindow(for: source)
                guard !Task.isCancelled else { return }
                windowStatus = value
                let version = historyVersion
                let stamp = try? await board.call(source, "replyhistory", "stamp", observing: true)
                if !sending, stamp == nil || stamp != lastStamp,
                   let history = try? await board.replyHistory(for: source), version == historyVersion,
                   !Task.isCancelled, !sending,
                   let index = classrooms.firstIndex(where: { $0.id == id && $0.source.token == source.token }) {
                    classrooms[index].replies = history
                    lastStamp = stamp
                }
                do { try await Task.sleep(nanoseconds: 2_500_000_000) } catch { return }
            }
        }

        var body: some View {
            let items = classroom?.conversation ?? []
            ScrollViewReader { proxy in
                ScrollView {
                    LazyVStack(spacing: 12) {
                        if let classroom {
                            if classroom.entries == nil { unavailable("未能读取该班消息") }
                            if classroom.replies == nil { unavailable("未能读取该班回复记录") }
                            if items.isEmpty && classroom.entries != nil && classroom.replies != nil {
                                unavailable("暂无对话")
                            }
                            ForEach(items) { message in bubble(message) }
                        } else {
                            unavailable("暂无授权班级")
                        }
                        Color.clear.frame(height: 1).id("conversation-end").accessibilityHidden(true)
                    }.padding(16)
                }
                .scrollDismissesKeyboard(.interactively)
                .task(id: items.last?.id) {
                    await Task.yield()
                    if !Task.isCancelled { proxy.scrollTo("conversation-end", anchor: .bottom) }
                }
                .refreshable { await refresh() }
                .safeAreaInset(edge: .bottom, spacing: 0) {
                    if classroom != nil { composer }
                }
            }
            .background { BoardBackdrop() }
            .boardBar()
            .navigationTitle(classroom?.source.label ?? boardString("班级对话"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button(role: .destructive) {
                        clearIncoming = classroom?.entries?.map { $0.id }.max() ?? 0
                        clearOutgoing = classroom?.replies?.map { $0.id }.max() ?? 0
                        confirmClear = true
                    } label: {
                        Label(boardString("清空对话"), systemImage: "trash")
                    }.disabled(items.isEmpty || sending || classroom?.entries == nil || classroom?.replies == nil)
                }
            }
            .alert(boardString("清空对话"), isPresented: $confirmClear) {
                Button(boardString("取消"), role: .cancel) {}
                Button(boardString("清空对话"), role: .destructive) { Task { await clearConversation() } }
            } message: {
                Text(boardString("当前班级的对话会从此账号的所有设备移除，白板和其他账号保留记录。"))
            }
            .task(id: phase) { await pollWindow() }
            .onDisappear { dictation.cancel() }
            .onChange(of: phase) { if $0 == .background { dictation.cancel() } }
        }

        private var composer: some View {
            VStack(alignment: .leading, spacing: 6) {
                if let quoted {
                    HStack {
                        Text(boardString("引用 #%@ · %@", String(quoted.id), quoted.text))
                            .font(.caption).foregroundStyle(.secondary).lineLimit(1)
                        Spacer(minLength: 0)
                        Button {
                            self.quoted = nil
                            attempt = nil
                        } label: {
                            Image(systemName: "xmark.circle.fill")
                                .frame(minWidth: 44, minHeight: 30)
                        }
                        .accessibilityLabel(boardString("取消引用"))
                        .disabled(sending)
                    }
                }
                Text(windowStatus).font(.caption).foregroundStyle(.secondary)
                Toggle(boardString("在白板全屏展示回复（全班可见）"), isOn: $fullScreen)
                    .font(.footnote).disabled(sending || target == nil)
                HStack(alignment: .bottom, spacing: 8) {
                    Button {
                        editing = false
                        dictation.toggle { draft = TeacherDictation.appended($0, to: draft, limit: 300) }
                    } label: {
                        Image(systemName: dictation.listening ? "mic.fill" : "mic")
                            .frame(minWidth: 29, minHeight: 32)
                    }
                    .buttonStyle(BoardPressStyle(.bordered))
                    .accessibilityLabel(dictation.listening ? boardString("结束听写") : boardString("语音转文字"))
                    .disabled(sending || target == nil)
                    TextField(target == nil ? boardString("收到白板消息后可回复") : boardString("输入回复"),
                              text: $draft, axis: .vertical)
                        .lineLimit(1...4).padding(10)
                        .background(BoardPalette.surface, in: RoundedRectangle(cornerRadius: 12))
                        .focused($editing).disabled(sending || target == nil)
                    Button {
                        editing = false
                        UIApplication.shared.sendAction(#selector(UIResponder.resignFirstResponder), to: nil, from: nil, for: nil)
                        Task { await send() }
                    } label: {
                        Image(systemName: "paperplane.fill").frame(minWidth: 29, minHeight: 32)
                    }
                    .buttonStyle(BoardPressStyle(.prominent)).tint(family.action)
                    .accessibilityLabel(fullScreen ? boardString("发送全屏回复") : boardString("发送回复"))
                    .disabled(sending || dictation.listening || target == nil || InboxReplyAttempt.body(draft).isEmpty || draft.utf16.count > 300)
                }
                HStack {
                    if sending { ProgressView(boardString("正在发送…")).controlSize(.small) }
                    else if !dictation.status.isEmpty { Text(dictation.status) }
                    Spacer(minLength: 0)
                    Text("\(draft.utf16.count) / 300").monospacedDigit().foregroundStyle(.secondary)
                    if editing {
                        DraftClipboard(text: draft)
                        Button {
                            editing = false
                        } label: {
                            Image(systemName: "keyboard.chevron.compact.down")
                                .frame(minWidth: 34, minHeight: 28)
                        }
                        .buttonStyle(BoardPressStyle(.plain))
                        .accessibilityLabel(boardString("收起键盘"))
                    }
                }.font(.caption)
                if !status.isEmpty { Text(status).font(.footnote).foregroundStyle(statusTone.color(scheme)) }
            }
            .padding(.horizontal, 16).padding(.vertical, 8)
            .background { BoardActionBar() }
        }

        private func unavailable(_ title: String) -> some View {
            Text(boardString(title)).font(.footnote).foregroundStyle(.secondary)
                .frame(maxWidth: .infinity)
        }

        private func bubble(_ message: ConversationMessage) -> some View {
            HStack(alignment: .top, spacing: 0) {
                if message.outgoing { Color.clear.frame(width: 38).accessibilityHidden(true) }
                VStack(alignment: message.outgoing ? .trailing : .leading, spacing: 5) {
                    Text(boardString(message.outgoing ? "已发送" : "收到"))
                        .font(.caption.weight(.semibold)).foregroundStyle(.secondary)
                    VStack(alignment: .leading, spacing: 8) {
                        HStack(alignment: .top, spacing: 4) {
                            MessageBodyText(text: message.text)
                                .fixedSize(horizontal: false, vertical: true)
                                .padding(.top, message.outgoing ? 0 : 10)
                            if case .received(let entry) = message {
                                Menu {
                                    Button(boardString("引用这条消息")) {
                                        quoted = entry
                                        attempt = nil
                                        editing = true
                                    }.disabled(sending)
                                    Button(boardString("删除消息"), role: .destructive) { remove(entry) }
                                } label: {
                                    Label(boardString("消息操作"), systemImage: "ellipsis.circle").labelStyle(.iconOnly)
                                        .frame(minWidth: 44, minHeight: 44)
                                }
                            }
                        }
                        switch message {
                        case .received(let entry):
                            if entry.hasImage {
                                Button { openImage(entry) } label: {
                                    Label(boardString("查看图片"), systemImage: "photo")
                                }.buttonStyle(BoardPressStyle(.bordered))
                            }
                        case .sent(let reply):
                            Text(boardString("%@ · 原消息 #%@", reply.deliveryStatus, reply.sourceID))
                                .font(.caption).foregroundStyle(.secondary)
                        }
                    }
                    .padding(12)
                    .background(message.outgoing ? family.tint(scheme).opacity(0.18) : BoardPalette.surface,
                                in: RoundedRectangle(cornerRadius: 15))
                    Text(message.date.formatted()).font(.caption).foregroundStyle(.secondary)
                }.frame(maxWidth: .infinity, alignment: message.outgoing ? .trailing : .leading)
                if !message.outgoing { Color.clear.frame(width: 38).accessibilityHidden(true) }
            }.id(message.id)
        }
    }

    private func refresh() async {
        guard !refreshing else { return }
        refreshing = true
        defer { loading = false; refreshing = false }
        do {
            let version = historyVersion
            var groups: [ClassroomInbox] = []
            for source in try await board.inboxRooms(for: room) {
                let entries = try? await board.inboxEntries(for: source)
                try Task.checkCancellation()
                let replies = try? await board.replyHistory(for: source)
                try Task.checkCancellation()
                groups.append(ClassroomInbox(source: source, entries: entries, replies: replies))
            }
            for index in groups.indices {
                groups[index].entries?.removeAll { hiddenEntries.contains($0.id) }
            }
            guard version == historyVersion else { return }
            classrooms = Self.sortClassrooms(groups)
            error = ""
        } catch {
            if !Task.isCancelled {
                classrooms = []
                self.error = boardString("无法读取消息，请检查学校服务器和教室权限。")
            }
        }
    }

    // 按最新收到白板来信时间降序置顶班级，无来信班级保持原有顺序。
    private static func sortClassrooms(_ groups: [ClassroomInbox]) -> [ClassroomInbox] {
        groups.enumerated().sorted { a, b in
            switch (a.element.latestReceived, b.element.latestReceived) {
            case let (la?, lb?):
                if la.date != lb.date { return la.date > lb.date }
                if la.id != lb.id { return la.id > lb.id }
                return a.offset < b.offset
            case (_?, nil): return true
            case (nil, _?): return false
            case (nil, nil): return a.offset < b.offset
            }
        }.map(\.element)
    }
}

private struct StopDisplayButton: View {
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            Label(boardString("退出展示"), systemImage: "stop.fill").font(.subheadline.weight(.semibold))
                .lineLimit(1).minimumScaleFactor(0.75)
                .frame(minWidth: 82, minHeight: 44)
        }
        .buttonStyle(StopDisplayPressStyle())
        .accessibilityHint(boardString("关闭白板当前的全屏展示"))
    }
}

private struct StopDisplayPressStyle: ButtonStyle {
    @Environment(\.isEnabled) private var enabled
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    func makeBody(configuration: Configuration) -> some View {
        let shape = RoundedRectangle(cornerRadius: 12)
        let pressed = enabled && configuration.isPressed
        configuration.label
            .foregroundStyle(Color.white)
            .padding(.horizontal, 8)
            .background(pressed ? Color(red: 0.45, green: 0.08, blue: 0.13) :
                            Color(red: 0.67, green: 0.12, blue: 0.21), in: shape)
            .overlay { shape.strokeBorder(Color.white.opacity(pressed ? 0.34 : 0.20)) }
            .shadow(color: Color(red: 0.36, green: 0.06, blue: 0.11).opacity(pressed ? 0.1 : 0.25),
                    radius: pressed ? 1 : 3, y: pressed ? 0 : 2)
            .scaleEffect(pressed && !reduceMotion ? 0.95 : 1)
            .offset(y: pressed && !reduceMotion ? 1 : 0)
            .opacity(enabled ? 1 : 0.55)
            .contentShape(shape)
            .animation(reduceMotion ? nil : .easeOut(duration: 0.13), value: pressed)
            .onChange(of: pressed) { down in
                if down { Task { @MainActor in UIImpactFeedbackGenerator(style: .soft).impactOccurred() } }
            }
    }
}

private struct BoardPressStyle: ButtonStyle {
    enum Kind: Equatable { case standard, plain, bordered, prominent, row }
    private let kind: Kind
    @Environment(\.isEnabled) private var enabled
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    init(_ kind: Kind = .standard) { self.kind = kind }

    func makeBody(configuration: Configuration) -> some View {
        let padded = kind == .bordered || kind == .prominent
        let pressed = enabled && configuration.isPressed
        configuration.label
            .foregroundStyle(labelStyle(role: configuration.role))
            .padding(.horizontal, padded ? 12 : kind == .row ? 16 : 0)
            .padding(.vertical, padded || kind == .row ? 4 : 0)
            .frame(maxWidth: kind == .row ? .infinity : nil,
                   minHeight: padded || kind == .row ? 44 : nil,
                   alignment: kind == .row ? .leading : .center)
            .background {
                if padded {
                    let shape = RoundedRectangle(cornerRadius: 14, style: .continuous)
                    shape.fill(.tint).opacity(kind == .prominent ? 1 : pressed ? 0.24 : 0.12)
                    shape.strokeBorder(Color.white.opacity(kind == .prominent ? 0.34 : 0.38))
                    if kind == .prominent && pressed { shape.fill(.black.opacity(0.14)) }
                } else if pressed {
                    Rectangle().fill(.tint).opacity(0.13)
                }
            }
            .contentShape(Rectangle())
            .scaleEffect(pressed && !reduceMotion && kind != .row ? 0.95 : 1)
            .offset(y: pressed && !reduceMotion ? 1 : 0)
            .opacity(enabled ? (pressed && !padded ? 0.82 : 1) : 0.48)
            .animation(reduceMotion ? nil : .easeOut(duration: 0.12), value: pressed)
            .onChange(of: pressed) { down in
                if down { Task { @MainActor in UIImpactFeedbackGenerator(style: .soft).impactOccurred() } }
            }
    }

    private func labelStyle(role: ButtonRole?) -> AnyShapeStyle {
        if kind == .prominent { return AnyShapeStyle(Color.white) }
        if role == .destructive { return AnyShapeStyle(Color.red) }
        if kind == .plain { return AnyShapeStyle(.primary as HierarchicalShapeStyle) }
        return AnyShapeStyle(.tint as TintShapeStyle)
    }
}

private struct BoardRowButton<Title: View>: View {
    let role: ButtonRole?
    let action: () -> Void
    let title: Title

    init(role: ButtonRole? = nil, action: @escaping () -> Void, @ViewBuilder label: () -> Title) {
        self.role = role
        self.action = action
        title = label()
    }

    var body: some View {
        Button(role: role, action: action) { title }
            .buttonStyle(BoardPressStyle(.row))
            .listRowInsets(EdgeInsets())
    }
}

private extension BoardRowButton where Title == Text {
    init(_ title: String, role: ButtonRole? = nil, action: @escaping () -> Void) {
        self.init(role: role, action: action) { Text(title) }
    }
}

private enum BoardColorFamily: String, CaseIterable, Identifiable {
    case ocean, pine, iris, clay
    var id: String { rawValue }
    var title: String {
        switch self {
        case .ocean: return boardString("海蓝")
        case .pine: return boardString("松绿")
        case .iris: return boardString("鸢尾紫")
        case .clay: return boardString("陶棕")
        }
    }
    var action: Color {
        switch self {
        case .ocean: return Color(red: 0.09, green: 0.35, blue: 0.55)
        case .pine: return Color(red: 0.08, green: 0.38, blue: 0.31)
        case .iris: return Color(red: 0.37, green: 0.26, blue: 0.58)
        case .clay: return Color(red: 0.52, green: 0.29, blue: 0.17)
        }
    }
    var highlight: Color {
        switch self {
        case .ocean: return Color(red: 0.42, green: 0.73, blue: 0.97)
        case .pine: return Color(red: 0.39, green: 0.80, blue: 0.66)
        case .iris: return Color(red: 0.74, green: 0.65, blue: 0.96)
        case .clay: return Color(red: 0.94, green: 0.67, blue: 0.48)
        }
    }
    func tint(_ scheme: ColorScheme) -> Color { scheme == .dark ? highlight : action }
}

private enum BoardTextTone: String, CaseIterable, Identifiable {
    case system, graphite, navy, sepia
    var id: String { rawValue }
    var title: String {
        switch self {
        case .system: return boardString("系统")
        case .graphite: return boardString("石墨灰")
        case .navy: return boardString("墨蓝")
        case .sepia: return boardString("暖棕")
        }
    }
    func color(_ scheme: ColorScheme) -> Color {
        switch (self, scheme == .dark) {
        case (.system, _): return .primary
        case (.graphite, false): return Color(red: 0.18, green: 0.21, blue: 0.24)
        case (.graphite, true): return Color(red: 0.85, green: 0.88, blue: 0.91)
        case (.navy, false): return Color(red: 0.12, green: 0.23, blue: 0.37)
        case (.navy, true): return Color(red: 0.80, green: 0.87, blue: 0.99)
        case (.sepia, false): return Color(red: 0.32, green: 0.22, blue: 0.16)
        case (.sepia, true): return Color(red: 0.96, green: 0.86, blue: 0.74)
        }
    }
}

private struct BoardFamilyKey: EnvironmentKey {
    static let defaultValue = BoardColorFamily.ocean
}
private extension EnvironmentValues {
    var boardFamily: BoardColorFamily {
        get { self[BoardFamilyKey.self] }
        set { self[BoardFamilyKey.self] = newValue }
    }
}

private enum BoardTypography {
    static let body = Font.custom("ClassBoardSans-Regular", size: 17, relativeTo: .body)
    static let headline = Font.custom("ClassBoardSans-Bold", size: 17, relativeTo: .headline)
    static let title = Font.custom("ClassBoardSans-Bold", size: 24, relativeTo: .title2)
}

private struct BoardAppearance: ViewModifier {
    @Environment(\.dynamicTypeSize) private var systemSize
    @Environment(\.colorScheme) private var inheritedScheme
    @AppStorage("appearance.family") private var family = BoardColorFamily.ocean
    @AppStorage("appearance.textTone") private var textTone = BoardTextTone.system
    @AppStorage(BoardLanguage.storageKey) private var language = BoardLanguage.system
    @AppStorage("appearance.theme") private var appearance = "system"
    @AppStorage("appearance.font") private var fontSize = "system"

    var scheme: ColorScheme? {
        appearance == "dark" ? .dark : appearance == "light" ? .light : nil
    }

    func body(content: Content) -> some View {
        content
            .environment(\.boardFamily, family)
            .environment(\.locale, Locale(identifier: language.resourceCode))
            .tint(family.tint(scheme ?? inheritedScheme))
            .font(BoardTypography.body)
            .foregroundStyle(textTone.color(scheme ?? inheritedScheme))
            .buttonStyle(BoardPressStyle())
            .preferredColorScheme(scheme)
            .dynamicTypeSize(fontSize == "large" ? max(systemSize, .xxLarge) :
                             fontSize == "larger" ? max(systemSize, .xxxLarge) : systemSize)
    }
}

private enum BoardPalette {
    static let mediaBar = Color(red: 0.10, green: 0.15, blue: 0.19)
    static let recording = Color(red: 0.68, green: 0.13, blue: 0.20)
    static let active = Color(red: 0.08, green: 0.43, blue: 0.31)
    static let surface = Color(uiColor: .secondarySystemGroupedBackground)
}

private struct BoardBackdrop: View {
    @Environment(\.boardFamily) private var boardFamily
    @Environment(\.colorScheme) private var scheme
    @Environment(\.accessibilityReduceTransparency) private var reduceTransparency

    var body: some View {
        ZStack {
            Color(uiColor: .systemGroupedBackground)
            if !reduceTransparency {
                let strength = scheme == .dark ? 0.22 : 0.30
                RadialGradient(colors: [boardFamily.highlight.opacity(strength), .clear],
                               center: .topLeading, startRadius: 0, endRadius: 370)
                RadialGradient(colors: [Color(red: 0.94, green: 0.72, blue: 0.52).opacity(strength * 0.65), .clear],
                               center: .topTrailing, startRadius: 0, endRadius: 330)
                RadialGradient(colors: [Color(red: 0.48, green: 0.76, blue: 0.66).opacity(strength * 0.64), .clear],
                               center: .bottomLeading, startRadius: 0, endRadius: 390)
                RadialGradient(colors: [Color(red: 0.62, green: 0.73, blue: 0.89).opacity(strength * 0.58), .clear],
                               center: .bottomTrailing, startRadius: 0, endRadius: 340)
            }
        }
        .ignoresSafeArea()
        .accessibilityHidden(true)
    }
}

private struct BoardGlassSurface: View {
    var radius: CGFloat = 18
    var accented = false
    @Environment(\.boardFamily) private var boardFamily
    @Environment(\.colorScheme) private var scheme
    @Environment(\.accessibilityReduceTransparency) private var reduceTransparency

    var body: some View {
        let shape = RoundedRectangle(cornerRadius: radius, style: .continuous)
        shape.fill(reduceTransparency ? AnyShapeStyle(BoardPalette.surface) : AnyShapeStyle(Material.thin))
            .overlay {
                if !reduceTransparency {
                    shape.fill(LinearGradient(colors: [.clear, boardFamily.highlight.opacity(accented ? 0.16 : 0.06)],
                                             startPoint: .topLeading, endPoint: .bottomTrailing))
                }
            }
            .overlay {
                shape.strokeBorder(LinearGradient(colors: [Color.white.opacity(scheme == .dark ? 0.25 : 0.90),
                                                           boardFamily.tint(scheme).opacity(0.16)],
                                                  startPoint: .topLeading, endPoint: .bottomTrailing), lineWidth: 1)
            }
            .shadow(color: boardFamily.action.opacity(reduceTransparency ? 0 : accented ? 0.15 : 0.065),
                    radius: accented ? 16 : 8, y: accented ? 7 : 4)
            .accessibilityHidden(true)
    }
}

private struct BoardActionBar: View {
    var body: some View {
        BoardGlassSurface(radius: 17)
            .padding(.horizontal, 8)
            .padding(.vertical, 2)
    }
}

private struct BoardBar: ViewModifier {
    @Environment(\.accessibilityReduceTransparency) private var reduceTransparency

    func body(content: Content) -> some View {
        let surface = reduceTransparency ? AnyShapeStyle(BoardPalette.surface) : AnyShapeStyle(Material.regular)
        content.toolbarBackground(surface, for: .navigationBar)
            .toolbarBackground(.visible, for: .navigationBar)
    }
}

private struct ClassroomTabEntrance: ViewModifier {
    let isSelected: Bool
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var revealed = false

    func body(content: Content) -> some View {
        content
            .scaleEffect(reduceMotion || revealed ? 1 : 0.986, anchor: .top)
            .opacity(reduceMotion || revealed ? 1 : 0.88)
            .onAppear { updateEntrance() }
            .onChange(of: isSelected) { _ in updateEntrance() }
            .onDisappear { revealed = false }
    }

    private func updateEntrance() {
        withAnimation(isSelected && !reduceMotion ? .timingCurve(0.22, 1, 0.36, 1, duration: 0.20) : nil) {
            revealed = isSelected
        }
    }
}

private extension View {
    func boardForm() -> some View {
        scrollContentBackground(.hidden).background { BoardBackdrop() }
    }

    func boardBar() -> some View {
        modifier(BoardBar())
    }
}

@MainActor private final class TeacherDictation: ObservableObject {
    @Published private(set) var listening = false
    @Published private(set) var status = ""
    private static weak var active: TeacherDictation?
    private static var audioOwners = Set<UUID>()
    // 听写和播放可能先后占用同一个系统音频会话。释放时只移除调用方自己的持有标记。
    static func claimAudio(_ owner: UUID) {
        active?.cancel(boardString("已结束听写，麦克风或通话正在使用。"))
        audioOwners.insert(owner)
    }
    static func releaseAudio(_ owner: UUID) -> Bool { audioOwners.remove(owner) != nil }
    private var recognizer: SFSpeechRecognizer?
    private var engine: AVAudioEngine?
    private var request: SFSpeechAudioBufferRecognitionRequest?
    private var recognition: SFSpeechRecognitionTask?
    private var starting: Task<Void, Never>?
    private var timeout: Task<Void, Never>?
    private var previousAudio: (AVAudioSession.Category, AVAudioSession.Mode, AVAudioSession.CategoryOptions)?
    private var finish: ((String) -> Void)?
    private var transcript = ""
    private var attempt = UUID()

    func toggle(_ accept: @escaping (String) -> Void) {
        if listening { stopRecording(); return }
        guard Self.active == nil else { status = boardString("另一个输入框正在听写。"); return }
        Self.active = self
        attempt = UUID()
        let id = attempt
        listening = true
        status = boardString("正在准备听写…")
        finish = accept
        starting = Task {
            let speechAllowed: Bool = await withCheckedContinuation { continuation in
                SFSpeechRecognizer.requestAuthorization { continuation.resume(returning: $0 == .authorized) }
            }
            guard !Task.isCancelled, id == attempt else { return }
            guard speechAllowed else { cancel(boardString("请在系统设置中允许 ClassBoard 使用语音识别。")); return }
            let microphoneAllowed: Bool = await withCheckedContinuation { continuation in
                AVAudioSession.sharedInstance().requestRecordPermission { continuation.resume(returning: $0) }
            }
            guard !Task.isCancelled, id == attempt else { return }
            guard microphoneAllowed else { cancel(boardString("请在系统设置中允许使用麦克风。")); return }
            prepare(id)
        }
    }

    private func prepare(_ id: UUID) {
        guard let recognizer = SFSpeechRecognizer(locale: Locale(identifier: "zh-CN")), recognizer.isAvailable else {
            cancel(boardString("中文语音识别暂时不可用，可继续手动输入。"))
            return
        }
        let audio = AVAudioSession.sharedInstance()
        if !Self.audioOwners.isEmpty {
            cancel(boardString("麦克风正在使用，请结束录音或通话后再听写。"))
            return
        }
        self.recognizer = recognizer
        do {
            previousAudio = (audio.category, audio.mode, audio.categoryOptions)
            try audio.setCategory(.playAndRecord, mode: .default, options: [.mixWithOthers, .defaultToSpeaker])
            try audio.setActive(true)
            let capture = AVAudioEngine()
            let input = capture.inputNode
            let format = input.outputFormat(forBus: 0)
            guard format.sampleRate > 0, format.channelCount > 0 else { throw BoardError(boardString("麦克风不可用")) }
            let buffer = SFSpeechAudioBufferRecognitionRequest()
            buffer.shouldReportPartialResults = true
            buffer.requiresOnDeviceRecognition = recognizer.supportsOnDeviceRecognition
            input.installTap(onBus: 0, bufferSize: 1024, format: format) { samples, _ in buffer.append(samples) }
            engine = capture
            request = buffer
            recognition = recognizer.recognitionTask(with: buffer) { [weak self] result, error in
                let value = result?.bestTranscription.formattedString
                let final = result?.isFinal ?? false
                let failed = error != nil
                Task { @MainActor in
                    guard let self, self.attempt == id else { return }
                    if let value { self.transcript = value }
                    if final { self.complete() }
                    else if failed {
                        if self.transcript.isEmpty { self.cancel(boardString("听写中断，请检查网络或麦克风。")) }
                        else { self.complete() }
                    }
                }
            }
            capture.prepare()
            try capture.start()
            status = boardString("正在听写…")
            timeout = Task {
                do { try await Task.sleep(nanoseconds: 30_000_000_000) } catch { return }
                if id == attempt { stopRecording() }
            }
        } catch { cancel(boardString("无法启动听写，请检查麦克风。")) }
    }

    private func stopRecording() {
        guard let engine else { complete(); return }
        engine.stop()
        engine.inputNode.removeTap(onBus: 0)
        self.engine = nil
        request?.endAudio()
        status = boardString("正在整理识别结果…")
        timeout?.cancel()
        let id = attempt
        timeout = Task {
            do { try await Task.sleep(nanoseconds: 1_200_000_000) } catch { return }
            if id == attempt { complete() }
        }
    }

    private func complete() {
        let text = transcript
        let accept = finish
        cancel(text.isEmpty ? boardString("没有识别到文字，可重试。") : "")
        if !text.isEmpty { accept?(text) }
    }

    func cancel(_ reason: String = "") {
        guard listening else { return }
        attempt = UUID()
        starting?.cancel()
        starting = nil
        timeout?.cancel()
        timeout = nil
        if let engine {
            engine.stop()
            engine.inputNode.removeTap(onBus: 0)
        }
        engine = nil
        request?.endAudio()
        request = nil
        recognition?.cancel()
        recognition = nil
        recognizer = nil
        if let (category, mode, options) = previousAudio {
            try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
            try? AVAudioSession.sharedInstance().setCategory(category, mode: mode, options: options)
        }
        previousAudio = nil
        Self.active = nil
        finish = nil
        transcript = ""
        listening = false
        status = reason
    }

    static func appended(_ speech: String, to draft: String, limit: Int) -> String {
        let text = draft.trimmingCharacters(in: .whitespacesAndNewlines)
        let combined = text.isEmpty ? speech : text + " " + speech
        var remaining = limit
        return String(combined.prefix { character in
            remaining -= String(character).utf16.count
            return remaining >= 0
        })
    }
}

@MainActor private struct InboxNotice: View {
    @AppStorage("appearance.family") private var boardFamily = BoardColorFamily.ocean
    @ObservedObject var board: BoardControl
    let title: String
    let messages: [InboxEntry]
    let close: () -> Void
    @Environment(\.scenePhase) private var phase
    @FocusState private var editing: Bool
    @StateObject private var dictation = TeacherDictation()
    @State private var selected: InboxEntry?
    @State private var previewEntry: InboxEntry?
    @State private var draft = ""
    @State private var attempt: InboxReplyAttempt?
    @State private var sending = false
    @State private var status = ""
    @State private var fullScreenReply = false
    @State private var replyWindowStatus = boardString("正在读取白板窗口状态…")

    private func refreshReplyWindow() async {
        guard let entry = selected else { return }
        replyWindowStatus = boardString("正在读取白板窗口状态…")
        while !Task.isCancelled {
            let state = await board.inboxReplyWindow(for: entry.source)
            guard !Task.isCancelled, selected?.id == entry.id else { return }
            replyWindowStatus = state
            do { try await Task.sleep(nanoseconds: 2_500_000_000) } catch { return }
        }
    }

    private func send(_ entry: InboxEntry) {
        let body = InboxReplyAttempt.body(draft)
        guard !body.isEmpty, body.utf16.count <= 300, !sending, !dictation.listening else { return }
        let display = fullScreenReply
        let reply = attempt.flatMap { $0.sourceID == entry.id && $0.text == body && $0.fullScreen == display ? $0 : nil }
            ?? InboxReplyAttempt(sourceID: entry.id, text: body, fullScreen: display)
        attempt = reply
        sending = true
        editing = false
        Task {
            defer { sending = false }
            do {
                try await board.sendInboxReply(reply, to: entry.source)
                selected = nil
                draft = ""
                attempt = nil
                fullScreenReply = false
                status = display ? boardString("白板已确认全屏展示。") : boardString("回复已保存，白板联网后可在发件窗口查看。")
            } catch {
                status = (display || error is BoardError || error is InboxReplySourceExpired) ? error.localizedDescription :
                    boardString("回复未获确认，请检查连接、教室权限或服务端版本后重试。")
            }
        }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Text(title).font(.title2.bold())
                Spacer()
                Button(boardString("关闭"), action: close).disabled(sending)
            }
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    if let entry = selected {
                        Text(boardString("回复 %@", entry.roomLabel)).font(.headline)
                        MessageBodyText(text: entry.text).foregroundStyle(.secondary)
                        if entry.hasImage { Button(boardString("查看图片")) { previewEntry = entry } }
                        Text(replyWindowStatus).font(.footnote).foregroundStyle(.secondary)
                        Toggle(boardString("在白板全屏展示回复（全班可见）"), isOn: $fullScreenReply)
                            .font(.subheadline).disabled(sending)
                        TextField(boardString("输入回复"), text: $draft, axis: .vertical)
                            .lineLimit(3...6).textFieldStyle(.roundedBorder).focused($editing).disabled(sending)
                        Button {
                            editing = false
                            dictation.toggle { draft = TeacherDictation.appended($0, to: draft, limit: 300) }
                        } label: {
                            Label(dictation.listening ? boardString("结束听写") : boardString("语音转文字"), systemImage: "mic")
                        }.disabled(sending)
                        if !dictation.status.isEmpty { Text(dictation.status).font(.footnote) }
                        HStack {
                            Button(boardString("取消回复")) {
                                dictation.cancel(); selected = nil; draft = ""; attempt = nil; status = ""; fullScreenReply = false
                            }.disabled(sending)
                            Spacer()
                            Button(fullScreenReply ? boardString("发送全屏回复") : boardString("发送回复")) { send(entry) }
                                .buttonStyle(BoardPressStyle(.prominent)).tint(boardFamily.action)
                                .disabled(sending || dictation.listening || draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || draft.utf16.count > 300)
                        }
                        Text("\(draft.utf16.count) / 300").font(.caption).foregroundStyle(.secondary)
                    } else {
                        ForEach(messages) { entry in
                            VStack(alignment: .leading, spacing: 6) {
                                Text(entry.roomLabel).font(.headline)
                                MessageBodyText(text: entry.text)
                                if entry.hasImage { Button(boardString("查看图片")) { previewEntry = entry } }
                                Button(boardString("回复")) { selected = entry; status = "" }.buttonStyle(BoardPressStyle(.bordered))
                            }.frame(maxWidth: .infinity, alignment: .leading)
                            Divider()
                        }
                    }
                }.frame(maxWidth: .infinity, alignment: .leading)
            }.scrollDismissesKeyboard(.interactively)
            if sending { ProgressView(boardString("正在发送…")) }
            if !status.isEmpty { Text(status).font(.footnote) }
        }
        .padding(24)
        .background { BoardBackdrop() }
        .modifier(BoardAppearance())
        .sheet(item: $previewEntry) { entry in InboxImagePreview(board: board, entry: entry) }
        .task(id: selected?.id) { await refreshReplyWindow() }
        .onDisappear { dictation.cancel() }
        .onChange(of: phase) { if $0 == .background { dictation.cancel() } }
    }
}

// 接收系统「分享 / 打开方式」传入的图片、音频或文件，复制到临时目录并按 UTType 分流到对应媒体页。
@MainActor private final class SharedIncomingItem: ObservableObject {
    static let shared = SharedIncomingItem()
    enum Kind { case image, audio, file }
    @Published var stagedFileURL: URL?

    // 共享入口持有临时副本。替换草稿时只能清理应用创建的文件，不能删除来源文件。
    func replaceStagedFile(with url: URL?) {
        if let old = stagedFileURL, old != url {
            try? FileManager.default.removeItem(at: old.deletingLastPathComponent())
        }
        stagedFileURL = url
    }

    static func stageIncomingURL(_ url: URL) -> (url: URL, kind: Kind)? {
        guard url.isFileURL else { return nil }
        let scoped = url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        let name = url.lastPathComponent.isEmpty ? "shared-file" : url.lastPathComponent
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("cb-share-\(UUID().uuidString)", isDirectory: true)
        do {
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            // 先保留应用自己的副本，后续切换页面或等待选班不再依赖系统分享入口的临时访问权限。
            let dst = dir.appendingPathComponent(name)
            try FileManager.default.copyItem(at: url, to: dst)
            let type = (try? url.resourceValues(forKeys: [.contentTypeKey]).contentType)
                ?? UTType(filenameExtension: url.pathExtension)
            let kind: Kind
            if let type, type.conforms(to: .image) { kind = .image }
            else if let type, type.conforms(to: .audio) { kind = .audio }
            else { kind = .file }
            return (dst, kind)
        } catch {
            try? FileManager.default.removeItem(at: dir)
            return nil
        }
    }
}

@MainActor private final class ShortcutNavigation: ObservableObject {
    static let shared = ShortcutNavigation()
    enum Destination: Equatable {
        case inbox, boardPreview
        case switchClass(String)
        case sendText(String)
        case sharedImage(URL)
        case sharedAudio(URL)
        case sharedFile(URL)
    }
    @Published var destination: Destination?
}

struct OpenBoardInboxIntent: AppIntent {
    static var title: LocalizedStringResource = "打开白板消息"
    static var openAppWhenRun: Bool { true }

    @MainActor func perform() async throws -> some IntentResult {
        ShortcutNavigation.shared.destination = .inbox
        return .result()
    }
}

struct OpenBoardPreviewIntent: AppIntent {
    static var title: LocalizedStringResource = "查看白板画面"
    static var openAppWhenRun: Bool { true }

    @MainActor func perform() async throws -> some IntentResult {
        ShortcutNavigation.shared.destination = .boardPreview
        return .result()
    }
}

struct SwitchBoardClassIntent: AppIntent {
    static var title: LocalizedStringResource = "切换班级"
    static var openAppWhenRun: Bool { true }

    @Parameter(title: "班级", requestValueDialog: "要切换到哪个班级？请说出班级名称或编号。")
    var className: String

    @MainActor func perform() async throws -> some IntentResult {
        ShortcutNavigation.shared.destination = .switchClass(className)
        return .result()
    }
}

struct SendBoardTextIntent: AppIntent {
    static var title: LocalizedStringResource = "发送文字消息"
    static var openAppWhenRun: Bool { true }

    @Parameter(title: "消息正文", requestValueDialog: "要向当前班级发送什么文字？")
    var text: String

    @MainActor func perform() async throws -> some IntentResult {
        ShortcutNavigation.shared.destination = .sendText(text)
        return .result()
    }
}

struct ClassBoardShortcuts: AppShortcutsProvider {
    static var appShortcuts: [AppShortcut] {
        AppShortcut(intent: OpenBoardInboxIntent(), phrases: [
            "用\(.applicationName)打开白板消息",
            "查看\(.applicationName)的白板消息"
        ], shortTitle: "白板消息", systemImageName: "tray")
        AppShortcut(intent: OpenBoardPreviewIntent(), phrases: [
            "用\(.applicationName)查看白板画面",
            "打开\(.applicationName)的白板画面"
        ], shortTitle: "白板画面", systemImageName: "display")
        AppShortcut(intent: SwitchBoardClassIntent(), phrases: [
            "用\(.applicationName)切换班级"
        ], shortTitle: "切换班级", systemImageName: "arrow.left.arrow.right")
        AppShortcut(intent: SendBoardTextIntent(), phrases: [
            "用\(.applicationName)发送文字消息"
        ], shortTitle: "发送文字消息", systemImageName: "paperplane")

    }
}

@MainActor private struct BarkSettingsFields: View {
    @ObservedObject var board: BoardControl
    let room: Connection
    @State private var barkAddress = ""
    @State private var barkEnabled: Bool?
    @State private var barkBusy = false
    @State private var barkStatus = ""

    var body: some View {
        Group {
            if let barkEnabled {
                Label(barkEnabled ? boardString("Bark 已配置") : boardString("Bark 未配置"), systemImage: barkEnabled ? "bell.badge" : "bell.slash")
            }
            SecureField(boardString("粘贴 Bark 推送地址"), text: $barkAddress)
                .keyboardType(.URL).textInputAutocapitalization(.never).autocorrectionDisabled()
            BoardRowButton(barkEnabled == true ? boardString("更新推送地址") : boardString("启用 Bark")) {
                Task { await saveBark() }
            }.disabled(barkBusy || barkAddress.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            if barkEnabled == true {
                BoardRowButton(boardString("关闭 Bark"), role: .destructive) { Task { await updateBark("disable") } }
                    .disabled(barkBusy)
            }
            if barkBusy { ProgressView() }
            if !barkStatus.isEmpty { Text(barkStatus).font(.footnote).foregroundStyle(.secondary) }
            Text(boardString("在 Bark App 复制 api.day.app 的推送地址。启用后，各授权教室的班级名称和消息正文会发送到 Bark。"))
                .font(.footnote).foregroundStyle(.secondary)
        }
        .task { await updateBark("status") }
    }

    private func saveBark() async {
        let input = barkAddress.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let url = URLComponents(string: input), url.scheme?.lowercased() == "https",
              url.host?.lowercased() == "api.day.app", url.port == nil || url.port == 443,
              url.user == nil, url.password == nil,
              let key = url.percentEncodedPath.split(separator: "/").first,
              key.range(of: "^[A-Za-z0-9_-]{8,128}$", options: .regularExpression) != nil else {
            barkStatus = boardString("请粘贴 Bark 提供的 https://api.day.app/ 推送地址。")
            return
        }
        await updateBark("set\n" + String(key))
    }

    private func updateBark(_ command: String) async {
        guard !barkBusy else { return }
        barkBusy = true
        barkStatus = ""
        defer { barkBusy = false }
        do {
            barkEnabled = try await board.barkSettings(room, command: command)
            if command != "status" { barkAddress = "" }
        } catch {
            if !Task.isCancelled { barkStatus = error.localizedDescription }
        }
    }

}

@MainActor private struct BoardSettings: View {
    @State private var signOutError = ""
    @ObservedObject var board: BoardControl
    @Environment(\.dismiss) private var dismiss
    @Environment(\.colorScheme) private var colorScheme
    @AppStorage(BoardLanguage.storageKey) private var language = BoardLanguage.system
    @AppStorage("appearance.theme") private var appearance = "system"
    @AppStorage("appearance.font") private var fontSize = "system"
    @AppStorage("appearance.family") private var family = BoardColorFamily.ocean
    @AppStorage("appearance.textTone") private var textTone = BoardTextTone.system

    var body: some View {
        NavigationStack {
            Form {
                Section(boardString("语言")) {
                    Picker(boardString("界面语言"), selection: $language) {
                        Text(boardString("跟随系统")).tag(BoardLanguage.system)
                        Text(verbatim: "简体中文").tag(BoardLanguage.chinese)
                        Text(verbatim: "English").tag(BoardLanguage.english)
                    }
                }
                Section(boardString("外观")) {
                    Picker(boardString("显示模式"), selection: $appearance) {
                        Text(boardString("跟随系统")).tag("system")
                        Text(boardString("浅色")).tag("light")
                        Text(boardString("夜间")).tag("dark")
                    }
                    Picker(boardString("界面字号"), selection: $fontSize) {
                        Text(boardString("系统字号")).tag("system")
                        Text(boardString("大")).tag("large")
                        Text(boardString("更大")).tag("larger")
                    }
                    Picker(boardString("界面色系"), selection: $family) {
                        ForEach(BoardColorFamily.allCases) { option in
                            Label { Text(option.title) } icon: {
                                Image(systemName: "circle.fill").foregroundStyle(option.tint(colorScheme))
                            }.tag(option)
                        }
                    }
                    Picker(boardString("正文颜色"), selection: $textTone) {
                        ForEach(BoardTextTone.allCases) { option in
                            Label { Text(option.title) } icon: {
                                Image(systemName: "textformat").foregroundStyle(option.color(colorScheme))
                            }.tag(option)
                        }
                    }
                    DisclosureGroup {
                        Text(board.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                             ? boardString("请同学们翻开课本，准备上课。") : board.text)
                            .font(.body)
                            .foregroundStyle(textTone.color(colorScheme))
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .padding(12)
                            .background(BoardPalette.surface, in: RoundedRectangle(cornerRadius: 12))
                    } label: {
                        Label(boardString("课堂通知预览"), systemImage: "text.bubble")
                    }
                    BoardRowButton(boardString("恢复默认外观")) {
                        appearance = "system"
                        fontSize = "system"
                        family = .ocean
                        textTone = .system
                    }
                }
                Section(boardString("通知")) {
                    BackgroundRefreshSettingsRow(hasSchoolRooms: board.rooms.contains { $0.roomId != nil && !$0.token.isEmpty })
                    if let room = board.connection, room.roomId != nil {
                        NavigationLink {
                            Form { Section { BarkSettingsFields(board: board, room: room) } }
                                .boardForm().boardBar().navigationTitle(boardString("Bark 通知"))
                        } label: { Label(boardString("Bark 通知"), systemImage: "bell.badge") }
                    } else {
                        Label(boardString("Bark 通知需先连接学校班级"), systemImage: "bell")
                            .foregroundStyle(.secondary)
                    }
                }
                Section(boardString("支持")) {
                    NavigationLink { BoardHelp() } label: { Label(boardString("使用帮助"), systemImage: "questionmark.circle") }
                    NavigationLink { BoardAbout() } label: { Label(boardString("关于课堂白板"), systemImage: "info.circle") }
                }
                if let room = board.connection, room.roomId != nil {
                    Section {
                        BoardRowButton(boardString("退出登录"), role: .destructive) {
                            do {
                                try board.signOut()
                                dismiss()
                            } catch { signOutError = error.localizedDescription }
                        }.disabled(board.busy)
                        if !signOutError.isEmpty { Text(signOutError).foregroundStyle(.red) }
                    } header: { Text(room.serverOrigin?.absoluteString ?? room.label) }
                }
            }
            .pickerStyle(.navigationLink)
            .boardForm().boardBar().navigationTitle(boardString("设置"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button(boardString("完成")) { dismiss() } } }
        }
    }
}

private struct BoardHelp: View {
    var body: some View {
        Form {
            Section(boardString("连接与切换班级")) {
                Text(boardString("用学校 HTTPS 地址和教师账号登录，或扫描白板二维码。局域网直连时输入白板显示的地址和配对码。"))
                Text(boardString("点左上角切换班级。可在管理班级中修改本机名称。"))
            }
            Section(boardString("看白板与收件")) {
                Text(boardString("在首页点「看白板」，可全屏查看白板。按需开启声音监听或桌面操控。"))
                Text(boardString("从「白板消息」按班级查看消息、图片和回复。点图片后可双指缩放。"))
            }
            Section(boardString("发送和调整图片")) {
                Text(boardString("在「图片与语音」发送图片后，点底部的「调整白板图片」。在独立预览内拖动，或用方向、缩放和居中按钮调整白板上的图片。"))
            }
            Section(boardString("通知与排查")) {
                Text(boardString("可在「设置 → 通知」开启后台刷新与本地通知，由 iOS 定期在后台拉取白板消息并弹出提醒（频率由系统调度，上滑强退 App 会暂停）。如需锁屏秒级到达，请同时配置「Bark 通知」。白板离线时，先检查接收端是否运行及学校连接是否正常。"))
            }
        }
        .boardForm().boardBar().navigationTitle(boardString("使用帮助"))
    }
}

private struct BoardAbout: View {
    private var version: String { Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "—" }
    private var build: String { Bundle.main.object(forInfoDictionaryKey: "CFBundleVersion") as? String ?? "—" }

    var body: some View {
        Form {
            Section {
                Label(boardString("课堂白板"), systemImage: "display").font(.title2.weight(.semibold))
                Text(boardString("查看白板、发送课堂素材、安排定时任务和回复班级消息。"))
                    .foregroundStyle(.secondary)
                LabeledContent(boardString("版本"), value: version)
                LabeledContent(boardString("构建号"), value: build)
            }
            Section {
                if let project = URL(string: "https://github.com/morpheusyeh/ClassBoard") {
                    Link(destination: project) { Label(boardString("项目主页"), systemImage: "arrow.up.right.square") }
                        .buttonStyle(BoardPressStyle(.row)).listRowInsets(EdgeInsets())
                }
            }
        }
        .boardForm().boardBar().navigationTitle(boardString("关于课堂白板"))
    }
}

@MainActor private struct ControlView: View {
    @StateObject private var board = BoardControl()
    @StateObject private var shortcuts = ShortcutNavigation.shared
    @Environment(\.scenePhase) private var phase
    @Environment(\.dynamicTypeSize) private var textSize
    @AppStorage(BoardLanguage.storageKey) private var language = BoardLanguage.system
    @AppStorage("appearance.theme") private var appearance = "system"
    @State private var showSettings = false
    @State private var managing = false
    @State private var scanner = false

    private struct ShortcutMessage {
        let room: Connection
        let text: String
    }
    @State private var shortcutMessage: ShortcutMessage?
    @State private var confirmShortcutSend = false

    private func handleShortcut(_ destination: ShortcutNavigation.Destination?) {
        switch destination {
        case .switchClass(let name):
            shortcuts.destination = nil
            let query = name.trimmingCharacters(in: .whitespacesAndNewlines)
            let matches = board.rooms.filter { room in
                [room.roomId, room.alias, room.name, room.label].compactMap { $0 }.contains {
                    $0.compare(query, options: [.caseInsensitive, .widthInsensitive]) == .orderedSame
                }
            }
            guard !query.isEmpty, matches.count == 1, let room = matches.first else {
                board.status = matches.count > 1 ? boardString("有多个班级匹配，请使用完整的班级名称或编号。") :
                    boardString("找不到这个班级，请先连接教室，并核对班级名称或编号。")
                return
            }
            guard !board.busy else { board.status = boardString("请等当前操作完成后再切换班级。"); return }
            if board.connection?.base != room.base { board.choose(room) }
            board.status = boardString("当前班级：%@", room.label)
        case .sendText(let text):
            shortcuts.destination = nil
            guard !confirmShortcutSend else { return }
            guard let room = board.connection else { board.status = boardString("请先连接要接收文字的教室。"); return }
            let value = text.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !value.isEmpty, value.utf16.count <= 600,
                  value.components(separatedBy: "\n").count <= 16 else {
                board.status = boardString("请输入 1 至 600 个字符，最多 16 行。")
                return
            }
            shortcutMessage = ShortcutMessage(room: room, text: value)
            confirmShortcutSend = true
        default: break
        }
    }

    var body: some View {
        NavigationStack {
            Group {
                if let room = board.connection {
                    ClassroomDesk(board: board, shortcuts: shortcuts, room: room).id(room.base)
                } else {
                    Form {
                    Section {
                        VStack(alignment: .leading, spacing: 9) {
                            Image(systemName: "display")
                                .font(.system(size: 31)).foregroundStyle(.tint)
                            Text(boardString("连接教室")).font(.title.bold())
                            Text(boardString("使用学校账号登录，或在局域网内配对白板。")).font(.subheadline).foregroundStyle(.secondary)
                        }.padding(.vertical, 8)
                    }
                    Section(boardString("连接方式")) {
                        TextField(boardString("HTTPS 服务器地址或局域网白板地址"), text: $board.address)
                            .keyboardType(.URL).textInputAutocapitalization(.never).autocorrectionDisabled()
                        if board.address.trimmingCharacters(in: .whitespacesAndNewlines).lowercased().hasPrefix("https://") {
                            TextField(boardString("手机账号"), text: $board.username).textInputAutocapitalization(.never).autocorrectionDisabled()
                            SecureField(boardString("账号密码"), text: $board.password)
                        } else {
                            TextField(boardString("教室名称（可选）"), text: $board.nickname)
                            SecureField(boardString("8 位配对码"), text: $board.pin).keyboardType(.numberPad)
                        }
                        BoardRowButton(boardString("连接")) { board.pair() }.disabled(board.busy)
                        if let origin = (try? Connection.parse(board.address, pin: ""))?.serverOrigin {
                            serverPages(origin)
                        }
                    }
                        if board.busy { ProgressView(boardString("正在连接")) }
                        if !board.status.isEmpty { Text(board.status) }
                        if shortcuts.destination != nil {
                            Text(boardString("连接教室后继续执行 Siri 指令。")).foregroundStyle(.secondary)
                        }
                    }
                    .boardForm()
                }
            }
            .id(language)
            .boardBar()
            .navigationTitle(board.connection == nil ? boardString("连接教室") : boardString("课堂白板"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .navigationBarLeading) { roomMenu }
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button { scanner = true } label: { Label(boardString("扫码连接"),systemImage:"qrcode.viewfinder") }
                        .labelStyle(.iconOnly).frame(minWidth: 44, minHeight: 44)
                        .disabled(board.busy)
                }
            }
            .sheet(isPresented: $showSettings) { BoardSettings(board: board) }
            .sheet(isPresented: $managing) {
                NavigationStack {
                    List {
                        if board.rooms.isEmpty { Text(boardString("本机没有已连接的班级。")) }
                        ForEach(board.rooms, id: \.base) { room in
                            NavigationLink { RoomEditor(board: board, room: room) } label: {
                                VStack(alignment: .leading) {
                                    Text(room.label)
                                    Text(room.base.absoluteString).font(.caption).foregroundStyle(.secondary)
                                }
                            }
                        }
                    }
                    .boardForm()
                    .boardBar()
                    .navigationTitle(boardString("管理班级"))
                    .toolbar { ToolbarItem(placement: .confirmationAction) { Button(boardString("完成")) { managing = false } } }
                }
            }
            .sheet(isPresented: $scanner) {
                NavigationStack {
                    CameraScanner { result in scanner = false; board.scanned(result) }
                        .boardBar()
                        .navigationTitle(boardString("对准白板二维码")).navigationBarTitleDisplayMode(.inline)
                        .toolbar { ToolbarItem(placement: .cancellationAction) { Button(boardString("取消")) { scanner = false } } }
                }
            }

        }
        .task(id: shortcuts.destination) { handleShortcut(shortcuts.destination) }
        .alert(boardString("确认发送文字消息"), isPresented: $confirmShortcutSend, presenting: shortcutMessage) { notice in
            Button(boardString("发送并朗读")) {
                shortcutMessage = nil
                board.sendShortcutText(notice.text, to: notice.room, read: true)
            }
            .keyboardShortcut(.defaultAction)
            Button(boardString("仅发送文字")) {
                shortcutMessage = nil
                board.sendShortcutText(notice.text, to: notice.room, read: false)
            }
            Button(boardString("取消"), role: .cancel) { shortcutMessage = nil }
        } message: { notice in
            Text("\(notice.room.label)\n\n\(notice.text)")
        }
        .task(id: inboxPollingID) { await watchInbox() }
        .task(id: inboxRooms.count) {
            if phase == .active && !inboxRooms.isEmpty {
                await BoardBackgroundRefresh.shared.requestAuthorizationIfNeeded(hasSchoolRooms: true)
            }
        }
        .onChange(of: phase) { newPhase in
            if newPhase == .background {
                BoardBackgroundRefresh.shared.scheduleIfNeeded(hasSchoolRooms: !inboxRooms.isEmpty)
            } else if newPhase == .active {
                Task {
                    await board.syncAllAuthorizedRooms()
                    await BoardBackgroundRefresh.shared.requestAuthorizationIfNeeded(hasSchoolRooms: !inboxRooms.isEmpty)
                }
            }
        }
    }

    private var inboxRooms: [Connection] {
        board.rooms.filter { $0.roomId != nil && !$0.token.isEmpty }
    }

    private var inboxPollingID: [String] {
        phase == .active ? inboxRooms.flatMap { [$0.base.absoluteString, $0.token, $0.label] } : []
    }

    // 前台按学校会话汇总最新序号，再按班级补取。弹窗未显示时保留旧进度，下一轮仍可提示。
    private func watchInbox() async {
        let rooms = inboxRooms
        guard phase == .active, !rooms.isEmpty else { return }
        let defaults = UserDefaults.standard
        let groups = Dictionary(grouping: rooms) { [$0.serverOrigin?.absoluteString ?? "", $0.token] }
        while !Task.isCancelled {
            var messages: [InboxEntry] = []
            var cursors: [String: Int64] = [:]
            for group in groups.values {
                guard !Task.isCancelled, let source = group.first else { return }
                let heads: [String: Int64]?
                do { heads = try await board.inboxHeads(for: source) }
                catch { continue }
                // 汇总结果中出现新授权教室时立即增量拉取，无需退出重登。
                if let heads, board.hasNewAuthorizedRooms(in: heads, for: source) {
                    await board.syncNewAuthorizedRooms(for: source)
                }
                for room in group {
                    guard !Task.isCancelled else { return }
                    let key = "classboard.inbox.latest." + room.base.absoluteString
                    let previous = defaults.string(forKey: key).flatMap { Int64($0) }
                    if let heads {
                        guard let id = room.roomId, let head = heads[id], head != previous else { continue }
                        guard let previous, head > previous else {
                            defaults.set(String(head), forKey: key)
                            continue
                        }
                    }
                    guard let entries = try? await board.inboxEntries(for: room, after: previous ?? 0), !Task.isCancelled else { continue }
                    let latest = entries.map(\.id).max() ?? 0
                    guard let previous, latest > previous else {
                        if latest != previous { defaults.set(String(latest), forKey: key) }
                        continue
                    }
                    cursors[key] = latest
                    messages += entries.reversed().filter { $0.id > previous }
                }
            }
            guard !Task.isCancelled else { return }
            if !messages.isEmpty, presentInboxPopup(messages) {
                for (key, cursor) in cursors { defaults.set(String(cursor), forKey: key) }
            }
            do { try await Task.sleep(nanoseconds: 5_000_000_000) } catch { return }
        }
    }

    // 多个班级可以共用一次弹窗。具体回复目标来自消息本身，不能使用当前首页教室。
    private func presentInboxPopup(_ messages: [InboxEntry]) -> Bool {
        let scene = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
            .first { $0.activationState == .foregroundActive }
        guard let root = scene?.windows.first(where: \.isKeyWindow)?.rootViewController else { return false }
        var presenter = root
        while let presented = presenter.presentedViewController { presenter = presented }
        guard !(presenter is UIAlertController), !presenter.isBeingPresented, !presenter.isBeingDismissed,
              presenter.viewIfLoaded?.window != nil else { return false }
        guard let first = messages.first else { return false }
        let sameRoom = messages.allSatisfy { $0.source.base == first.source.base }
        let title = sameRoom ? boardString("%@ · 新白板消息", first.roomLabel) : boardString("多个班级有新白板消息")
        guard !(presenter is UIHostingController<InboxNotice>) else { return false }
        let popup = UIHostingController(rootView: InboxNotice(board: board, title: title, messages: messages) { [weak presenter] in
            presenter?.dismiss(animated: !UIAccessibility.isReduceMotionEnabled)
        })
        popup.overrideUserInterfaceStyle = appearance == "dark" ? .dark : appearance == "light" ? .light : .unspecified
        popup.modalPresentationStyle = .pageSheet
        popup.sheetPresentationController?.detents = [.medium(), .large()]
        popup.sheetPresentationController?.prefersGrabberVisible = true
        presenter.present(popup, animated: !UIAccessibility.isReduceMotionEnabled)
        return true
    }

    private func serverPages(_ origin: URL) -> some View {
        Menu {
            Link(destination: origin.appendingPathComponent("teacher")) {
                Label(boardString("教师工作台"), systemImage: "person.crop.rectangle")
            }
            Link(destination: origin.appendingPathComponent("admin")) {
                Label(boardString("管理后台"), systemImage: "gearshape")
            }
        } label: {
            Label(boardString("服务端网页"), systemImage: "globe")
        }
    }

    private var roomMenu: some View {
        Menu {
            ForEach(board.rooms,id:\.base) { room in
                Button {
                    if board.connection?.base != room.base { board.choose(room) }
                } label: {
                    if board.connection?.base == room.base { Label(room.label,systemImage:"checkmark") }
                    else { Text(room.label) }
                }
            }
            Divider()
            if let origin = board.connection?.serverOrigin {
                serverPages(origin)
            }
            Button(boardString("添加教室")) { board.choose(nil) }
            Button(boardString("管理班级")) { managing = true }
            Button { showSettings = true } label: { Label(boardString("设置"), systemImage: "gearshape") }
        } label: {
            if textSize >= .xxLarge {
                Image(systemName: "arrow.left.arrow.right").frame(minWidth: 44, minHeight: 44)
                    .accessibilityLabel(boardString("切换班级"))
            } else {
                Label(boardString("切换班级"), systemImage: "arrow.left.arrow.right")
                    .labelStyle(.titleAndIcon).frame(minHeight: 44)
            }
        }
        .disabled(board.busy)
    }
}

@MainActor private struct ClassroomDesk: View {
    @Environment(\.boardFamily) private var boardFamily
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.dynamicTypeSize) private var textSize
    @Environment(\.verticalSizeClass) private var verticalSize
    @ObservedObject var board: BoardControl
    @ObservedObject var shortcuts: ShortcutNavigation
    @StateObject private var listening = BoardListening()
    @Environment(\.scenePhase) private var phase
    @Environment(\.accessibilityReduceTransparency) private var reduceTransparency
    let room: Connection
    @AppStorage("teacher.desk.tab") private var tab = 0
    @State private var taskDraft = ""
    @AppStorage("teacher.desk.pane") private var pane = 0
    @AppStorage("teacher.desk.hold") private var hold = 0
    @AppStorage("teacher.desk.ask") private var ask = false
    @AppStorage("teacher.desk.speak") private var speak = true
    @AppStorage("teacher.desk.firstChoice") private var firstChoice = "已收到"
    @AppStorage("teacher.desk.secondChoice") private var secondChoice = "需要讲解"
    @AppStorage("teacher.desk.count") private var count = 0
    @State private var feedback = boardString("正在读取回应…")
    @State private var dismissedFeedback: String?
    @State private var viewport = false
    @State private var group = false
    @State private var photo: Data?
    @State private var sound: Data?
    @State private var recordings: [VoiceClip] = []
    @State private var selectedRecording: UUID?
    @State private var remoteControl = false
    @State private var clickMode: UInt8 = 76
    @State private var remoteStatus = ""
    @State private var showRemoteText = false
    @State private var remoteTextDraft = ""
    @State private var showCallSheet = false
    @State private var showInbox = false
    @StateObject private var noticeDictation = TeacherDictation()
    @AppStorage("teacher.desk.inlineTools") private var inlineTools = true
    private enum NoticeField: Hashable { case message, firstChoice, secondChoice }
    @FocusState private var noticeFocus: NoticeField?

    @State private var remoteQueue: [(data: Data, queuedAt: TimeInterval)] = []
    @State private var remoteGeneration = 0
    @State private var remoteWorker: Task<Void, Never>?

    private func sendBoardRemote(_ data: Data) {
        guard remoteControl else { return }
        guard remoteQueue.count < 4 else {
            remoteStatus = boardString("操作较多，请稍候。")
            return
        }
        remoteQueue.append((data, ProcessInfo.processInfo.systemUptime))
        guard remoteWorker == nil else { return }
        remoteWorker = Task {
            defer { remoteWorker = nil }
            while remoteControl && !remoteQueue.isEmpty {
                let next = remoteQueue.removeFirst()
                let generation = remoteGeneration
                if ProcessInfo.processInfo.systemUptime - next.queuedAt > 3 { continue }
                do {
                    _ = try await board.call(room, "scene", payload: next.data, observing: true)
                    if generation == remoteGeneration { remoteStatus = "" }
                } catch {
                    guard generation == remoteGeneration, remoteControl else { continue }
                    remoteQueue.removeAll()
                    remoteStatus = error.localizedDescription
                    if remoteStatus == boardString("白板端已停止远程桌面操控。")
                        || remoteStatus == boardString("登录失效或教室授权已撤销，请重新登录。") {
                        remoteControl = false
                    }
                }
            }
        }
    }

    private var roomHeading: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text(room.label).font(BoardTypography.title)
                .fixedSize(horizontal: false, vertical: true)
                .accessibilityAddTraits(.isHeader)
            RoomPresence(room: room, board: board, feedback: $feedback)
                .foregroundStyle(.secondary)
        }
    }

    private func quickAction(_ title: String, icon: String, primary: Bool = false,
                             fullWidth: Bool = false, disabled: Bool = false, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Label(title, systemImage: icon)
                .font(.subheadline.weight(.semibold))
                .frame(maxWidth: fullWidth ? .infinity : nil, alignment: fullWidth ? .leading : .center)
        }
        .buttonStyle(BoardPressStyle(primary ? .prominent : .bordered))
        .tint(primary ? boardFamily.action : boardFamily.tint(colorScheme))
        .disabled(disabled)
    }

    private func openInbox() {
        noticeFocus = nil
        showInbox = true
    }

    private func openCall() {
        noticeFocus = nil
        listening.stop()
        showCallSheet = true
    }

    private func previewButton(fullWidth: Bool = false) -> some View {
        quickAction(boardString("看白板"), icon: "display", primary: true, fullWidth: fullWidth,
                    disabled: board.busy, action: preview)
    }

    @ViewBuilder private func roomTools(fullWidth: Bool = false) -> some View {
        if room.roomId != nil {
            quickAction(boardString("白板消息"), icon: "tray", fullWidth: fullWidth, action: openInbox)
            quickAction(boardString("实时通话"), icon: "video", fullWidth: fullWidth, disabled: board.busy, action: openCall)
        }
    }

    private var stackedRoomActions: some View {
        VStack(spacing: 8) {
            previewButton(fullWidth: true)
            if room.roomId != nil {
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: 8) { roomTools() }.fixedSize(horizontal: true, vertical: false)
                    VStack(spacing: 8) { roomTools(fullWidth: true) }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }
        }
    }

    private var roomActions: some View {
        ViewThatFits(in: .horizontal) {
            HStack(spacing: 8) { previewButton(); roomTools() }.fixedSize(horizontal: true, vertical: false)
            stackedRoomActions
        }
    }

    private func deskSurface(radius: CGFloat, emphasized: Bool = false) -> some View {
        BoardGlassSurface(radius: radius, accented: emphasized)
    }

    private var classroomHeader: some View {
        Group {
            if verticalSize == .compact {
                HStack(spacing: 10) {
                    Text(room.label).font(BoardTypography.headline).lineLimit(2).accessibilityAddTraits(.isHeader)
                    Spacer(minLength: 0)
                    Button(action: preview) {
                        Label(boardString("看白板"), systemImage: "display").labelStyle(.iconOnly)
                    }.buttonStyle(BoardPressStyle(.prominent)).tint(boardFamily.action).disabled(board.busy)
                    if room.roomId != nil {
                        Button(action: openInbox) {
                            Label(boardString("白板消息"), systemImage: "tray").labelStyle(.iconOnly)
                        }.buttonStyle(BoardPressStyle(.bordered))
                        Button(action: openCall) {
                            Label(boardString("实时通话"), systemImage: "video").labelStyle(.iconOnly)
                        }.buttonStyle(BoardPressStyle(.bordered)).disabled(board.busy)
                    }
                }
            } else {
                VStack(alignment: .leading, spacing: 10) {
                    roomHeading
                    if textSize.isAccessibilitySize { stackedRoomActions } else { roomActions }
                }
            }
        }
        .padding(verticalSize == .compact ? 8 : 12)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background { deskSurface(radius: 20, emphasized: true) }
        .shadow(color: boardFamily.highlight.opacity(reduceTransparency ? 0 : 0.08), radius: 8, x: 0, y: 3)
        .padding(.horizontal, 12).padding(.vertical, 6)
    }

    var body: some View {
        VStack(spacing: 0) {
            classroomHeader
            if board.busy || !board.status.isEmpty {
                HStack(spacing:8) {
                    if board.busy { ProgressView().controlSize(.small) }
                    Text(board.busy ? boardString("正在联系白板…") : board.status)
                        .font(.footnote).foregroundStyle((board.busy ? BoardNoticeTone.progress : board.statusTone).color(colorScheme))
                        .fixedSize(horizontal:false,vertical:true)
                }.padding(.horizontal,16).padding(.vertical,6).frame(maxWidth:.infinity,alignment:.leading)
                    .background(Color(uiColor:.systemGroupedBackground))
            }
            TabView(selection:$tab) {
                notice.modifier(ClassroomTabEntrance(isSelected: tab == 0))
                    .tabItem { Label(boardString("文字"),systemImage:"text.bubble.fill") }.tag(0)
                boardScreen.modifier(ClassroomTabEntrance(isSelected: tab == 1))
                    .tabItem { Label(boardString("白板画面"),systemImage:"display") }.tag(1)
                MediaPanel(board:board,room:room,photo:$photo,sound:$sound,recordings:$recordings,
                           selectedRecording:$selectedRecording)
                    .modifier(ClassroomTabEntrance(isSelected: tab == 2))
                    .tabItem { Label(boardString("媒体"),systemImage:"photo.on.rectangle") }.tag(2)
                Form { NativePlanner(board:board,room:room,photo:photo,sound:sound,pane:$pane,message:$taskDraft) }
                    .boardForm()
                    .modifier(ClassroomTabEntrance(isSelected: tab == 3))
                    .tabItem { Label(boardString("课堂"),systemImage:"slider.horizontal.3") }.tag(3)
            }
        }
        .background { BoardBackdrop() }
        .task(id: shortcuts.destination) {
            guard let destination = shortcuts.destination else { return }
            switch destination {
            case .inbox:
                shortcuts.destination = nil
                noticeFocus = nil
                guard room.roomId != nil else {
                    board.status = boardString("打开白板消息需要连接学校教室。")
                    return
                }
                if !viewport && !showCallSheet && !group { showInbox = true }
                else { board.status = boardString("请先关闭当前窗口，再打开白板消息。") }
            case .boardPreview:
                shortcuts.destination = nil
                noticeFocus = nil
                tab = 1
            case .sharedImage(let url):
                shortcuts.destination = nil
                noticeFocus = nil
                UserDefaults.standard.set(0, forKey: "teacher.media.page")
                tab = 2
                defer { try? FileManager.default.removeItem(at: url.deletingLastPathComponent()) }
                do {
                    guard let src = CGImageSourceCreateWithURL(url as CFURL, nil) else {
                        throw BoardError(boardString("无法读取图片。"))
                    }
                    photo = try MediaFile.jpeg(src)
                    board.status = boardString("已导入分享的图片，可旋转后发送。")
                } catch {
                    board.status = error.localizedDescription
                }
            case .sharedAudio(let url):
                shortcuts.destination = nil
                noticeFocus = nil
                UserDefaults.standard.set(1, forKey: "teacher.media.page")
                tab = 2
                defer { try? FileManager.default.removeItem(at: url.deletingLastPathComponent()) }
                do {
                    sound = try MediaFile.wave(url)
                    board.status = boardString("已导入分享的音频，可试听或发送。")
                } catch {
                    board.status = error.localizedDescription
                }
            case .sharedFile(let url):
                shortcuts.destination = nil
                noticeFocus = nil
                UserDefaults.standard.set(2, forKey: "teacher.media.page")
                tab = 2
                SharedIncomingItem.shared.replaceStagedFile(with: url)
                board.status = boardString("已接收分享文件，请确认教室后发送。")
            default: break
            }
        }
        .onChange(of: tab) { activeTab in
            noticeFocus = nil
            if activeTab != 1 { resetPreview() }
        }
        .onChange(of: remoteControl) { enabled in
            if !enabled { remoteGeneration += 1; remoteQueue.removeAll() }
        }
        .onChange(of: phase) { if $0 == .background { remoteControl = false; listening.stop() } }
        .onDisappear {
            if !viewport { remoteControl = false; listening.stop() }
        }
        .onReceive(NotificationCenter.default.publisher(for: AVAudioSession.interruptionNotification)) { notification in
            if notification.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt == AVAudioSession.InterruptionType.began.rawValue {
                listening.stop()
            }
        }
        .fullScreenCover(isPresented: $viewport, onDismiss: {
            if tab != 1 { resetPreview() }
        }) {
            BoardViewport(board: board, listening: listening, room: room, remoteControl: $remoteControl,
                          clickMode: $clickMode, remoteStatus: $remoteStatus, sendRemote: sendBoardRemote)
        }
        .fullScreenCover(isPresented:$showCallSheet) { NativeCallSheet(room:room) }
        .sheet(isPresented:$group) { GroupPanel(board:board) }
        .sheet(isPresented:$showInbox) { NativeInbox(board: board, room: room) }
        .alert(boardString("发送到白板输入框"), isPresented: $showRemoteText) {
            TextField(boardString("输入文字"), text: $remoteTextDraft)
            Button(boardString("发送")) {
                if let pkt = RemotePacket.text(remoteTextDraft) { sendBoardRemote(pkt) }
                remoteTextDraft = ""
            }
            Button(boardString("取消"), role: .cancel) { remoteTextDraft = "" }
        }
    }

    private var boardScreen: some View {
        VStack(spacing: 10) {
            ZStack {
                Color.black
                if tab == 1 && !viewport && !showCallSheet {
                    HDCanvas(board: board, room: room, localViewport: true, remoteControl: remoteControl,
                             clickMode: clickMode, onRemoteSend: sendBoardRemote)
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .clipShape(RoundedRectangle(cornerRadius: 20))
            .padding(.horizontal, 12).padding(.top, 8)
            if remoteControl && inlineTools {
                RemoteDeckBar(clickMode: $clickMode, send: sendBoardRemote, onText: { showRemoteText = true })
                    .padding(.horizontal, 12)
            }
            VStack(alignment: .leading, spacing: 10) {
                if room.base.scheme == "https" {
                    BoardListeningControls(listening: listening, board: board, room: room)
                }
                let status = listening.status.isEmpty ? remoteStatus : listening.status
                if !status.isEmpty {
                    Text(status).font(.footnote).foregroundStyle(.secondary)
                }
                HStack(spacing: 6) {
                    if room.base.scheme == "https" {
                        Button {
                            remoteControl.toggle()
                            remoteStatus = ""
                            if remoteControl { inlineTools = true }
                        } label: {
                            Label(remoteControl ? boardString("切回浏览") : boardString("操控白板"), systemImage: "cursorarrow")
                        }
                        .buttonStyle(BoardPressStyle(.bordered))
                        .tint(remoteControl ? boardFamily.tint(colorScheme) : .secondary)
                        .accessibilityValue(remoteControl ? boardString("开") : boardString("关"))
                    }
                    if remoteControl {
                        Button { inlineTools.toggle() } label: {
                            Label(inlineTools ? boardString("隐藏工具栏") : boardString("显示工具栏"), systemImage: "slider.horizontal.3")
                                .labelStyle(.iconOnly)
                        }
                        .buttonStyle(BoardPressStyle(.bordered))
                    }
                    Spacer(minLength: 0)
                    Button(action: preview) {
                        Label(boardString("全屏"), systemImage: "arrow.up.left.and.arrow.down.right")
                    }
                    .buttonStyle(BoardPressStyle(.prominent)).tint(boardFamily.action)
                    Menu {
                        Button(boardString("退出展示"), role: .destructive) { board.stop() }
                    } label: {
                        Label(boardString("更多"), systemImage: "ellipsis.circle").labelStyle(.iconOnly)
                            .frame(minWidth: 32, minHeight: 32)
                    }
                }
                .controlSize(.small)
                .disabled(board.busy)
            }
            .padding(12)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background { deskSurface(radius: 18) }
            .padding(.horizontal, 12).padding(.bottom, 10)
        }
        .background { BoardBackdrop() }
    }

    private var plain: Bool { hold == 0 && !ask }
    private var valid: Bool {
        let value = board.text.trimmingCharacters(in:.whitespacesAndNewlines)
        return !value.isEmpty && value.utf16.count <= 600 && value.components(separatedBy:"\n").count <= 16
    }
    private func sendNotice() {
        noticeFocus = nil
        if plain { board.send(read:speak,count:speak ? count : 0) }
        else { board.quickNotice(hold,ask,speak,firstChoice,secondChoice) }
    }

    private var noticeActions: some View {
        HStack(spacing: 10) {
            Button {
                noticeFocus = nil
                noticeDictation.toggle { board.text = TeacherDictation.appended($0, to: board.text, limit: 600) }
            } label: {
                Label(noticeDictation.listening ? boardString("结束听写") : boardString("语音转文字"), systemImage: "mic")
                    .fixedSize(horizontal: false, vertical: true)
                    .frame(minHeight: 44)
            }.buttonStyle(BoardPressStyle(.plain)).foregroundStyle(.tint)
            Spacer(minLength: 0)
            Toggle(isOn: $ask) {
                Text(boardString("请学生回应")).fixedSize(horizontal: false, vertical: true)
            }.fixedSize(horizontal: false, vertical: true).frame(maxWidth: 165)
        }.font(.subheadline).disabled(board.busy)
    }

    private var feedbackSection: some View {
        Section {
            HStack {
                Label(boardString("课堂反馈"), systemImage: "bubble.left.and.bubble.right")
                    .font(.subheadline.weight(.semibold)).foregroundStyle(.tint)
                Spacer()
                Button(role: .destructive) { dismissedFeedback = feedback } label: {
                    Label(boardString("清除反馈"), systemImage: "trash").font(.caption)
                        .frame(minHeight: 44)
                }.buttonStyle(BoardPressStyle(.plain))
                    .disabled(feedback.isEmpty || dismissedFeedback == feedback || feedback == "暂无课堂反馈")
            }
            if !feedback.isEmpty && dismissedFeedback != feedback {
                Text(feedback).font(.callout).fixedSize(horizontal: false, vertical: true)
            }
        }
    }

    private var notice: some View {
        Form {
            Section {
                InlineBoard(board: board, room: room,
                            active: tab == 0 && !viewport && !showCallSheet && !showInbox && !group)
                TextField(boardString("输入课堂通知，可换行"),text:$board.text,axis:.vertical)
                    .lineLimit(3...8).focused($noticeFocus, equals: .message).accessibilityLabel(boardString("通知正文"))
                if noticeFocus == .message { DraftClipboard(text: board.text).disabled(board.busy) }
                noticeActions
                if ask {
                    TextField(boardString("选项一"),text:$firstChoice)
                        .focused($noticeFocus, equals: .firstChoice)
                    TextField(boardString("选项二"),text:$secondChoice)
                        .focused($noticeFocus, equals: .secondChoice)
                }
                if !noticeDictation.status.isEmpty { Text(noticeDictation.status).font(.footnote) }
                HStack {
                    Text(board.text.components(separatedBy:"\n").count > 16 ? boardString("最多 16 行") : boardString("通知内容"))
                    Spacer()
                    Text("\(board.text.utf16.count) / 600").monospacedDigit()
                    Button(role: .destructive) { board.text = "" } label: {
                        Label(boardString("清空文字"), systemImage: "trash")
                    }
                    .buttonStyle(BoardPressStyle(.plain))
                    .disabled(board.text.isEmpty || board.busy)
                }.font(.caption).foregroundStyle(.secondary)
            }
            feedbackSection
            Section(boardString("展示与朗读")) {
                Picker(boardString("展示时长"),selection:$hold) {
                    ForEach(0..<5,id:\.self) { index in
                        Text([boardString("手动结束"),boardString("10 秒"),boardString("30 秒"),boardString("1 分钟"),boardString("3 分钟")][index]).tag(index)
                    }
                }
                Toggle(boardString("同时朗读"),isOn:$speak)
                if speak && plain { ReadCountPicker(count:$count) }
                if plain && room.base.scheme == "https" { ExpiryPicker(value:$board.expiry) }
            }
            textTools
        }
        .boardForm()
        .scrollDismissesKeyboard(.interactively)
        .onDisappear { noticeDictation.cancel() }
        .onChange(of: feedback) { value in
            if value != dismissedFeedback && value != boardString("白板离线") && value != boardString("暂时无法读取回应") {
                dismissedFeedback = nil
            }
        }
        .onChange(of: phase) { if $0 == .background { noticeDictation.cancel() } }
        .onChange(of: ask) { enabled in
            if !enabled && (noticeFocus == .firstChoice || noticeFocus == .secondChoice) {
                noticeFocus = nil
            }
        }
        .safeAreaInset(edge: .bottom, spacing: 0) {
            HStack(spacing: 10) {
                if noticeFocus != nil {
                    Button { noticeFocus = nil } label: {
                        Image(systemName: "keyboard.chevron.compact.down")
                            .font(.title3)
                            .frame(minWidth: 44, minHeight: 36)
                    }
                    .buttonStyle(BoardPressStyle(.bordered))
                    .accessibilityLabel(boardString("收起键盘"))
                }
                Button(action: sendNotice) {
                    Label(plain && room.base.scheme == "https" && board.expiry > 0 ? boardString("加入投递队列") : boardString("发送到当前班级"), systemImage: "paperplane.fill")
                        .font(BoardTypography.headline)
                        .frame(maxWidth: .infinity, minHeight: 36)
                }
                .buttonStyle(BoardPressStyle(.prominent)).tint(boardFamily.action)
                .disabled(!valid || board.busy || noticeDictation.listening)
                StopDisplayButton {
                    noticeFocus = nil
                    board.stop()
                }.disabled(board.busy)
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 6)
            .background { BoardActionBar() }
        }
    }
    private func preview() {
        noticeFocus = nil
        viewport = true
    }

    private func resetPreview() {
        remoteControl = false
        clickMode = 76
        remoteStatus = ""
        listening.stop()
    }
    private var textTools: some View {
        Section(boardString("文字工具")) {
            LocalShelf(kind:boardString("文字"),current:{ Data(board.text.utf8) },choose:{ board.text=String(decoding:$0,as:UTF8.self) })
            BoardRowButton(boardString("字体、音量与音色")) { pane = 0;tab = 3 }
            BoardRowButton(boardString("用这段文字安排任务")) { taskDraft = board.text;pane = 1;tab = 3 }
            if board.rooms.count > 1 { BoardRowButton(boardString("多班级发送")) { noticeFocus=nil;group=true } }
            DisclosureGroup(boardString("更多播报方式")) {
                BoardRowButton(boardString("保留当前画面并朗读")) { noticeFocus=nil;board.send(read:true,scene:"T0") }
                BoardRowButton(boardString("插播朗读，结束后恢复")) { noticeFocus=nil;board.send(read:true,scene:"I") }
            }
        }.disabled(board.busy)
    }
}

@MainActor private struct RoomEditor: View {
    @ObservedObject var board: BoardControl
    let room: Connection
    @State private var name: String
    @State private var confirming = false
    @State private var error = ""
    @Environment(\.dismiss) private var dismiss

    init(board: BoardControl, room: Connection) {
        self.board = board
        self.room = room
        _name = State(initialValue: room.label)
    }

    var body: some View {
        Form {
            Section(boardString("本机班级名称")) {
                TextField(boardString("班级名称"), text: $name)
                Text(room.base.absoluteString).font(.caption).foregroundStyle(.secondary)
                BoardRowButton(boardString("保存名称")) {
                    do { try board.rename(room.base, to: name); dismiss() }
                    catch { self.error = error.localizedDescription }
                }
            }
            BoardRowButton(boardString("从本机移除"), role: .destructive) { confirming = true }
            if !error.isEmpty { Text(error).foregroundStyle(.red) }
        }
        .boardForm()
        .boardBar()
        .navigationTitle(boardString("编辑班级"))
        .alert(boardString("从本机移除“%@”？", room.label), isPresented: $confirming) {
            Button(boardString("取消"), role: .cancel) {}
            Button(boardString("移除"), role: .destructive) {
                do { try board.forget(room.base); dismiss() }
                catch { self.error = error.localizedDescription }
            }
        } message: { Text(boardString("移除后，可扫描该班级二维码或输入完整班级地址重新添加。")) }
    }
}

// 可选的 iOS 后台刷新与本地通知（默认关闭，可在「设置 → 通知」开启，与 Bark 实时推送并存）。
@MainActor private final class BoardBackgroundRefresh: NSObject, ObservableObject, UNUserNotificationCenterDelegate {
    static let shared = BoardBackgroundRefresh()
    static let taskIdentifier = "org.classboard.localremote.inbox-refresh"
    static let enabledKey = "teacher.inbox.backgroundRefresh"

    @Published var isEnabled: Bool {
        didSet { UserDefaults.standard.set(isEnabled, forKey: Self.enabledKey) }
    }
    @Published private(set) var authorizationStatus: UNAuthorizationStatus = .notDetermined
    private var registered = false

    private override init() {
        let saved = UserDefaults.standard.object(forKey: Self.enabledKey) as? Bool
        self.isEnabled = saved ?? false
        super.init()
    }

    func register() {
        guard !registered else { return }
        registered = true
        UNUserNotificationCenter.current().delegate = self
        BGTaskScheduler.shared.register(forTaskWithIdentifier: Self.taskIdentifier, using: nil) { task in
            guard let refreshTask = task as? BGAppRefreshTask else {
                task.setTaskCompleted(success: false)
                return
            }
            Task { await BoardBackgroundRefresh.shared.handleAppRefresh(refreshTask) }
        }
        Task { await refreshAuthorizationStatus() }
    }

    func refreshAuthorizationStatus() async {
        let settings = await UNUserNotificationCenter.current().notificationSettings()
        authorizationStatus = settings.authorizationStatus
    }

    @discardableResult
    func requestAuthorization() async -> Bool {
        let center = UNUserNotificationCenter.current()
        let granted = (try? await center.requestAuthorization(options: [.alert, .sound, .badge])) ?? false
        await refreshAuthorizationStatus()
        return granted
    }

    func requestAuthorizationIfNeeded(hasSchoolRooms: Bool) async {
        await refreshAuthorizationStatus()
        guard isEnabled, hasSchoolRooms, authorizationStatus == .notDetermined else { return }
        _ = await requestAuthorization()
    }

    // 系统只接受最早执行时间，实际唤醒由 iOS 决定。关闭开关或移除学校账号后取消待执行请求。
    func scheduleIfNeeded(hasSchoolRooms: Bool) {
        guard isEnabled, hasSchoolRooms else {
            BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: Self.taskIdentifier)
            return
        }
        let request = BGAppRefreshTaskRequest(identifier: Self.taskIdentifier)
        request.earliestBeginDate = Date(timeIntervalSinceNow: 15 * 60)
        try? BGTaskScheduler.shared.submit(request)
    }

    // 每次唤醒先安排下一轮，再把系统到期信号转交给本轮任务，最终只报告一次完成状态。
    private func handleAppRefresh(_ task: BGAppRefreshTask) async {
        let hasRooms = StoredBoard.load().rooms.contains { $0.roomId != nil && !$0.token.isEmpty }
        scheduleIfNeeded(hasSchoolRooms: hasRooms)
        let fetchTask = Task.detached(priority: .utility) {
            await Self.pollAndNotify()
        }
        task.expirationHandler = { fetchTask.cancel() }
        let ok = await fetchTask.value
        task.setTaskCompleted(success: ok)
    }

    // 后台任务与前台弹窗共用按教室地址保存的提示位置。它不代表白板已读回执，也不影响 Bark 投递。
    private nonisolated static func pollAndNotify() async -> Bool {
        let defaults = UserDefaults.standard
        guard (defaults.object(forKey: enabledKey) as? Bool) ?? false else { return true }
        let rooms = StoredBoard.load().rooms.filter { $0.roomId != nil && !$0.token.isEmpty }
        guard !rooms.isEmpty else { return true }

        let center = UNUserNotificationCenter.current()
        let settings = await center.notificationSettings()
        guard settings.authorizationStatus == .authorized || settings.authorizationStatus == .provisional else {
            return true
        }

        let session = URLSession(configuration: .ephemeral, delegate: NoRedirect(), delegateQueue: nil)
        defer { session.finishTasksAndInvalidate() }

        let groups = Dictionary(grouping: rooms) { [$0.serverOrigin?.absoluteString ?? "", $0.token] }
        var hadError = false

        for group in groups.values {
            guard !Task.isCancelled, let source = group.first, let origin = source.serverOrigin else { return false }
            let heads: [String: Int64]?
            do {
                heads = try await fetchInboxHeads(session: session, origin: origin, token: source.token)
            } catch {
                hadError = true
                continue
            }

            for room in group {
                guard !Task.isCancelled else { return false }
                let key = "classboard.inbox.latest." + room.base.absoluteString
                let previous = defaults.string(forKey: key).flatMap { Int64($0) }
                if let heads {
                    guard let id = room.roomId, let head = heads[id], head != previous else { continue }
                    guard let previous, head > previous else {
                        defaults.set(String(head), forKey: key)
                        continue
                    }
                }
                guard let entries = try? await fetchInboxEntries(session: session, room: room), !Task.isCancelled else {
                    hadError = true
                    continue
                }
                let latest = entries.map(\.id).max() ?? 0
                guard let previous, latest > previous else {
                    if latest != previous { defaults.set(String(latest), forKey: key) }
                    continue
                }
                // 后台按班级合并本次读到的新来信，用最新一条生成摘要。这里的数量只覆盖本次返回的明细。
                let fresh = entries.reversed().filter { $0.id > previous }
                guard let newest = fresh.last else { continue }

                let content = UNMutableNotificationContent()
                content.title = room.label
                let trimmed = newest.text.trimmingCharacters(in: .whitespacesAndNewlines)
                let summary: String
                if newest.hasImage && trimmed.isEmpty {
                    summary = boardString("[图片]")
                } else if newest.hasImage {
                    summary = boardString("[图片] %@", trimmed)
                } else {
                    summary = trimmed.isEmpty ? boardString("收到一条新白板消息") : trimmed
                }
                content.body = fresh.count == 1 ? summary : boardString("收到 %d 条新消息：%@", fresh.count, summary)
                content.sound = .default
                content.userInfo = ["roomBase": room.base.absoluteString]

                let identifier = "classboard.inbox.\(room.roomId ?? room.base.absoluteString).\(latest)"
                let notification = UNNotificationRequest(identifier: identifier, content: content, trigger: nil)
                do {
                    try await center.add(notification)
                    defaults.set(String(latest), forKey: key)
                } catch {
                    hadError = true
                }
            }
        }
        return !hadError && !Task.isCancelled
    }

    private nonisolated static func fetchInboxHeads(session: URLSession, origin: URL, token: String) async throws -> [String: Int64]? {
        var request = URLRequest(url: origin.appendingPathComponent("account/inbox-heads"), timeoutInterval: 8)
        request.httpMethod = "POST"
        request.setValue("1", forHTTPHeaderField: "X-Board-Client")
        request.setValue(token, forHTTPHeaderField: "X-Board-Key")
        let (data, response) = try await session.data(for: request)
        try Task.checkCancellation()
        let code = (response as? HTTPURLResponse)?.statusCode
        if code == 404 { return nil }
        guard code == 200 else { throw BoardError(boardString("无法读取授权教室。")) }
        var heads: [String: Int64] = [:]
        for row in String(decoding: data, as: UTF8.self).split(separator: "\n") {
            let fields = row.split(separator: "\t")
            guard fields.count == 2, let seq = Int64(fields[1]), seq >= 0 else { return nil }
            heads[String(fields[0])] = seq
        }
        return heads
    }

    private nonisolated static func fetchInboxEntries(session: URLSession, room: Connection) async throws -> [InboxEntry] {
        var request = URLRequest(url: room.base.appendingPathComponent("api/inbox"), timeoutInterval: 10)
        request.httpMethod = "POST"
        request.setValue("1", forHTTPHeaderField: "X-Board-Client")
        request.setValue(room.token, forHTTPHeaderField: "X-Board-Key")
        request.setValue("text/plain; charset=utf-8", forHTTPHeaderField: "Content-Type")
        request.httpBody = Data("images".utf8)
        let (data, response) = try await session.data(for: request)
        try Task.checkCancellation()
        guard (response as? HTTPURLResponse)?.statusCode == 200 else {
            throw BoardError(boardString("无法读取白板消息。"))
        }
        let raw = String(decoding: data, as: UTF8.self)
        return raw.split(separator: "\n").compactMap { row in
            let fields = row.split(separator: "\t", maxSplits: 3, omittingEmptySubsequences: false)
            guard fields.count >= 3, let id = Int64(fields[0]), id > 0,
                  let time = Double(fields[1]), time.isFinite else { return nil }
            return InboxEntry(id: id, source: room, date: Date(timeIntervalSince1970: time),
                              text: String(fields[2]), hasImage: fields.count == 4 && fields[3] == "image")
        }
    }

    nonisolated func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        willPresent notification: UNNotification,
        withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void
    ) {
        completionHandler([])
    }

    nonisolated func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        didReceive response: UNNotificationResponse,
        withCompletionHandler completionHandler: @escaping () -> Void
    ) {
        Task { @MainActor in
            ShortcutNavigation.shared.destination = .inbox
        }
        completionHandler()
    }
}

@MainActor private struct BackgroundRefreshSettingsRow: View {
    let hasSchoolRooms: Bool
    @ObservedObject private var refresh = BoardBackgroundRefresh.shared

    var body: some View {
        Toggle(isOn: Binding(
            get: { refresh.isEnabled },
            set: { enabled in
                refresh.isEnabled = enabled
                if enabled {
                    Task {
                        if refresh.authorizationStatus == .notDetermined {
                            _ = await refresh.requestAuthorization()
                        } else {
                            await refresh.refreshAuthorizationStatus()
                        }
                        refresh.scheduleIfNeeded(hasSchoolRooms: hasSchoolRooms)
                    }
                } else {
                    refresh.scheduleIfNeeded(hasSchoolRooms: false)
                }
            }
        )) {
            Label(boardString("后台刷新与本地通知"), systemImage: "arrow.clockwise.circle")
        }
        if refresh.isEnabled && refresh.authorizationStatus == .denied {
            BoardRowButton(boardString("前往系统设置开启通知")) {
                if let url = URL(string: UIApplication.openSettingsURLString) {
                    UIApplication.shared.open(url)
                }
            }
            Text(boardString("系统通知权限已关闭，后台收到白板消息时无法弹窗提醒。"))
                .font(.footnote)
                .foregroundStyle(.secondary)
        } else {
            Text(boardString("开启后由 iOS 定期在后台拉取白板消息并弹出本地通知（约 15–30 分钟，划掉后台会暂停）。如需锁屏秒级到达，请同时配置下方 Bark 通知。"))
                .font(.footnote)
                .foregroundStyle(.secondary)
        }
    }
}

@main struct ClassBoardApp: App {
    init() {
        BoardBackgroundRefresh.shared.register()
        let appearance = UITabBarAppearance()
        appearance.configureWithOpaqueBackground()
        appearance.backgroundColor = .secondarySystemGroupedBackground
        for item in [appearance.stackedLayoutAppearance, appearance.inlineLayoutAppearance,
                     appearance.compactInlineLayoutAppearance] {
            item.normal.iconColor = .label
            item.normal.titleTextAttributes = [.foregroundColor: UIColor.label]
        }
        let tabBar = UITabBar.appearance()
        tabBar.standardAppearance = appearance
        tabBar.scrollEdgeAppearance = appearance
        tabBar.unselectedItemTintColor = .label
    }

    var body: some Scene {
        WindowGroup {
            ControlView()
                .modifier(BoardAppearance())
                .onOpenURL { url in
                    guard let staged = SharedIncomingItem.stageIncomingURL(url) else { return }
                    switch staged.kind {
                    case .image: ShortcutNavigation.shared.destination = .sharedImage(staged.url)
                    case .audio: ShortcutNavigation.shared.destination = .sharedAudio(staged.url)
                    case .file: ShortcutNavigation.shared.destination = .sharedFile(staged.url)
                    }
                }
        }
    }
}
