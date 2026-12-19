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

enum PreviewFailure: Error {
    case unsupported
    case denied
    case invalidFrame
}

enum PreviewFrame {
    case image(UIImage, hash: String?)
    case unchanged
    case idle
    case stopped
}

final class NoRedirect: NSObject, URLSessionTaskDelegate {
    func urlSession(_ session: URLSession, task: URLSessionTask,
                    willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest,
                    completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}

@MainActor final class LocalBoardRoute {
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

@MainActor final class BoardControl: ObservableObject {
    @Published var connection: Connection?
    @Published var rooms: [Connection] = []
    @Published var nickname = ""
    @Published var username = ""
    @Published var password = ""
    @Published var confirmPassword = ""
    @Published var registeringTeacher = false
    @Published var signedInUser = ""
    @Published var schoolOrigin: URL?
    @Published var schoolToken = ""
    @Published var ownedRoomIds: Set<String> = []
    var hasSchoolSession: Bool { schoolOrigin != nil && !schoolToken.isEmpty }
    private static let accountUserKey = "classboard.account.user"
    private static let accountOriginKey = "classboard.account.origin"
    private static let accountTokenKey = "classboard.account.token"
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
        let defaults = UserDefaults.standard
        let storedUser = defaults.string(forKey: Self.accountUserKey) ?? ""
        let storedOrigin = defaults.string(forKey: Self.accountOriginKey).flatMap { URL(string: $0) }
        // 旧令牌只迁移一次，钥匙串不可写时清除明文，必要时重新登录。
        var storedToken = storedOrigin.flatMap { StoredBoard.accountToken(origin: $0) } ?? ""
        if storedToken.isEmpty, let origin = storedOrigin,
           let legacy = defaults.string(forKey: Self.accountTokenKey), !legacy.isEmpty,
           StoredBoard.saveAccount(origin: origin, token: legacy) {
            storedToken = legacy
        }
        defaults.removeObject(forKey: Self.accountTokenKey)
        if let origin = storedOrigin, !storedToken.isEmpty {
            signedInUser = storedUser
            schoolOrigin = origin
            schoolToken = storedToken
        } else if let firstSchool = list.first(where: { $0.roomId != nil && !$0.token.isEmpty }), let origin = firstSchool.serverOrigin {
            signedInUser = storedUser
            schoolOrigin = origin
            schoolToken = firstSchool.token
        }
        connection = list.first(where: { $0.base.absoluteString == defaults.string(forKey: "classboard.active") }) ?? list.first
    }
    private func saveSchoolSession(user: String, origin: URL, token: String) throws {
        guard StoredBoard.saveAccount(origin: origin, token: token) else {
            throw BoardError(boardString("无法保存到本机，请重试。"))
        }
        ownedRoomIds = []
        signedInUser = user
        schoolOrigin = origin
        schoolToken = token
        let defaults = UserDefaults.standard
        defaults.set(user, forKey: Self.accountUserKey)
        defaults.set(origin.absoluteString, forKey: Self.accountOriginKey)
        defaults.removeObject(forKey: Self.accountTokenKey)
    }
    private func clearSchoolSession() {
        StoredBoard.deleteAccount()
        signedInUser = ""
        schoolOrigin = nil
        schoolToken = ""
        ownedRoomIds = []
        let defaults = UserDefaults.standard
        defaults.removeObject(forKey: Self.accountUserKey)
        defaults.removeObject(forKey: Self.accountOriginKey)
        defaults.removeObject(forKey: Self.accountTokenKey)
    }
    func choose(_ room: Connection?) {
        connection = room; password = ""; pin = ""; address = ""; nickname = ""; status = ""; text = ""
        UserDefaults.standard.set(room?.base.absoluteString, forKey: "classboard.active")
    }
    private func accountExchange(origin: URL, token: String, action: String, fields: [(String, String)] = []) async throws -> String {
        let safe = CharacterSet(charactersIn: "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-._~")
        let body = fields.compactMap { k, v -> String? in
            guard let ek = k.addingPercentEncoding(withAllowedCharacters: safe),
                  let ev = v.addingPercentEncoding(withAllowedCharacters: safe) else { return nil }
            return ek + "=" + ev
        }.joined(separator: "&")
        var req = URLRequest(url: origin.appendingPathComponent("account").appendingPathComponent(action))
        req.timeoutInterval = 20
        req.httpMethod = "POST"
        req.httpBody = Data(body.utf8)
        req.setValue("1", forHTTPHeaderField: "X-Board-Client")
        req.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
        if !token.isEmpty { req.setValue(token, forHTTPHeaderField: "X-Board-Key") }
        let (data, response) = try await network.data(for: req)
        let code = (response as? HTTPURLResponse)?.statusCode ?? 0
        let text = String(decoding: data, as: UTF8.self)
        guard code == 200 else {
            if code == 409 || text == "exists" { throw BoardError(boardString("该账号或教室编号已被占用，请更换后再试。")) }
            if code == 429 || text == "wait" { throw BoardError(boardString("操作过于频繁，请稍后再试。")) }
            if code == 403 || text == "denied" { throw BoardError(boardString("没有此教室的管理权限或登录已失效。")) }
            if code == 404 || text == "missing" { throw BoardError(boardString("未找到对应教室，请刷新后重试。")) }
            if code == 400 || text == "invalid" { throw BoardError(boardString("输入格式无效，请核对编号与密码要求。")) }
            throw BoardError(boardString("请求失败，请检查服务器连接或稍后重试。"))
        }
        return text
    }
    func refreshAccountInfo() async {
        guard let origin = schoolOrigin, !schoolToken.isEmpty else { return }
        // 两次请求使用同一会话快照，退出或切换学校后丢弃迟到响应。
        let token = schoolToken
        let who = try? await accountExchange(origin: origin, token: token, action: "who")
        guard schoolOrigin == origin, schoolToken == token else { return }
        if let who = who {
            let trimmed = who.trimmingCharacters(in: .whitespacesAndNewlines)
            if !trimmed.isEmpty {
                signedInUser = trimmed
                UserDefaults.standard.set(trimmed, forKey: Self.accountUserKey)
            }
        }
        if let ownedRaw = try? await accountExchange(origin: origin, token: token, action: "owned-rooms") {
            guard schoolOrigin == origin, schoolToken == token else { return }
            var ids = Set<String>()
            for line in ownedRaw.split(separator: "\n") {
                let cols = line.split(separator: "\t")
                if let first = cols.first, !first.isEmpty { ids.insert(String(first)) }
            }
            ownedRoomIds = ids
        }
    }
    func isOwnedSchoolRoom(_ room: Connection) -> Bool {
        guard let id = room.roomId, let origin = room.serverOrigin, origin == schoolOrigin else { return false }
        return ownedRoomIds.contains(id)
    }
    // 在账户管理中直接注册学校教室并同步列表，保持退出设置前的当前选中班级不变。
    func createSchoolRoom(id rawId: String, label rawLabel: String, password: String) async throws {
        guard let origin = schoolOrigin, !schoolToken.isEmpty else {
            throw BoardError(boardString("请先登录学校教师账号。"))
        }
        let id = rawId.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let label = rawLabel.trimmingCharacters(in: .whitespacesAndNewlines)
        guard id.range(of: "^[a-z0-9][a-z0-9-]{0,30}$", options: .regularExpression) != nil else {
            throw BoardError(boardString("教室编号需为 1–31 位小写字母、数字或连字符，且以字母或数字开头。"))
        }
        guard !label.isEmpty, label.count <= 96 else {
            throw BoardError(boardString("请输入 1 至 96 字的教室名称。"))
        }
        guard password.unicodeScalars.count >= 10, password.utf8.count <= 128 else {
            throw BoardError(boardString("白板登录密码至少 10 位且不超过 128 字节。"))
        }
        let token = schoolToken
        _ = try await accountExchange(origin: origin, token: token, action: "create-room", fields: [
            ("id", id), ("label", label), ("password", password)
        ])
        guard schoolOrigin == origin, schoolToken == token else { throw CancellationError() }
        let rows = try await accountExchange(origin: origin, token: token, action: "rooms")
        guard schoolOrigin == origin, schoolToken == token else { throw CancellationError() }
        let allowed = parseRooms(rows, origin: origin, token: token)
        let previousBase = connection?.base
        removed.remove(origin.appendingPathComponent("b").appendingPathComponent(id))
        let visible = allowed.filter { !removed.contains($0.base) }
        rooms.removeAll { $0.serverOrigin == origin }
        rooms.append(contentsOf: visible)
        ownedRoomIds.insert(id)
        _ = StoredBoard.save(rooms, removed: removed, aliases: aliases)
        if let prev = previousBase, let kept = rooms.first(where: { $0.base == prev }) {
            connection = kept
        } else if connection == nil {
            choose(rooms.first)
        }
    }
    // 在账户管理中添加局域网教室，保持退出设置前的当前选中班级不变。
    func addLocalRoom(address rawAddress: String, pin rawPin: String, nickname rawNick: String) async throws {
        var board = try Connection.parse(rawAddress, pin: rawPin)
        guard board.base.scheme == "http" else {
            throw BoardError(boardString("请输入局域网白板的 HTTP / IPv4 地址和 8 位配对码。"))
        }
        board.token = try await call(board, "pair", board.pin)
        guard board.token.utf8.count == 32,
              board.token.utf8.allSatisfy({ (48...57).contains($0) || (97...102).contains($0) }) else {
            throw BoardError(boardString("未收到有效配对确认。"))
        }
        let nick = rawNick.trimmingCharacters(in: .whitespacesAndNewlines)
        if !nick.isEmpty { board.name = nick }
        board.alias = aliases[board.base.absoluteString]
        let previousBase = connection?.base
        rooms.removeAll { $0.base == board.base }
        rooms.append(board)
        guard StoredBoard.save(rooms, removed: removed, aliases: aliases) else {
            throw BoardError(boardString("无法保存到本机，请重试。"))
        }
        if let prev = previousBase, let kept = rooms.first(where: { $0.base == prev }) {
            connection = kept
        } else if connection == nil {
            choose(board)
        }
    }
    // 本地管理班级改名：归属当前教师的学校教室直接同步到服务端，其余教室更新本机名称。
    func renameRoomSync(_ room: Connection, to input: String) async throws {
        let value = input.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !value.isEmpty && value.count <= 96 else { throw BoardError(boardString("请输入 1 至 96 个字的班级名称。")) }
        if let id = room.roomId, let origin = room.serverOrigin, origin == schoolOrigin, !schoolToken.isEmpty, ownedRoomIds.contains(id) {
            let token = schoolToken
            _ = try await accountExchange(origin: origin, token: token, action: "rename-room", fields: [
                ("id", id), ("label", value)
            ])
            guard schoolOrigin == origin, schoolToken == token else { throw CancellationError() }
            guard let i = rooms.firstIndex(where: { $0.base == room.base }) else { return }
            var next = rooms
            next[i].name = value
            next[i].alias = nil
            var names = aliases
            names.removeValue(forKey: room.base.absoluteString)
            guard StoredBoard.save(next, removed: removed, aliases: names) else {
                throw BoardError(boardString("服务端已更新，但无法保存到本机。"))
            }
            aliases = names
            rooms = next
            if connection?.base == room.base { connection = next[i] }
            return
        }
        try rename(room.base, to: value)
    }
    func resetBoardPassword(for room: Connection, password: String) async throws {
        guard let id = room.roomId, let origin = room.serverOrigin, origin == schoolOrigin, !schoolToken.isEmpty else {
            throw BoardError(boardString("仅支持为归属当前教师账号的学校教室重置白板密码。"))
        }
        guard password.unicodeScalars.count >= 10, password.utf8.count <= 128 else {
            throw BoardError(boardString("白板登录密码至少 10 位且不超过 128 字节。"))
        }
        _ = try await accountExchange(origin: origin, token: schoolToken, action: "board-password", fields: [
            ("id", id), ("password", password)
        ])
    }
    // 本地管理班级删除：归属当前教师的学校教室直接同步删除服务端教室，其余教室仅从本机移除。
    func deleteRoomSync(_ room: Connection) async throws {
        if let id = room.roomId, let origin = room.serverOrigin, origin == schoolOrigin, !schoolToken.isEmpty, ownedRoomIds.contains(id) {
            let token = schoolToken
            _ = try await accountExchange(origin: origin, token: token, action: "delete-room", fields: [("id", id)])
            guard schoolOrigin == origin, schoolToken == token else { throw CancellationError() }
            let next = rooms.filter { $0.base != room.base }
            var names = aliases
            names.removeValue(forKey: room.base.absoluteString)
            ownedRoomIds.remove(id)
            _ = StoredBoard.save(next, removed: removed, aliases: names)
            aliases = names
            rooms = next
            localRoutes[room.base] = nil
            localProbes.removeValue(forKey: room.base)?.cancel()
            UserDefaults.standard.removeObject(forKey: room.inboxKey)
            if connection?.base == room.base { choose(next.first) }
            return
        }
        try forget(room.base)
    }
    func signOut() throws {
        guard let origin = schoolOrigin ?? connection?.serverOrigin else { return }
        let token = !schoolToken.isEmpty ? schoolToken : (connection?.token ?? "")
        let signedOut = rooms.filter { $0.serverOrigin == origin && (token.isEmpty || $0.token == token) }
        let remaining = rooms.filter { $0.serverOrigin != origin || (!token.isEmpty && $0.token != token) }
        guard StoredBoard.save(remaining, removed: removed, aliases: aliases) else {
            throw BoardError(boardString("无法保存到本机，请重试。"))
        }
        for item in signedOut {
            localProbes.removeValue(forKey: item.base)?.cancel()
            localRoutes[item.base] = nil
            nextLocalProbe[item.base] = nil
            UserDefaults.standard.removeObject(forKey: item.inboxKey)
        }
        clearSchoolSession()
        rooms = remaining
        choose(remaining.first)
        username = ""
        address = origin.absoluteString
        if !token.isEmpty {
            var request = URLRequest(url: origin.appendingPathComponent("account/logout"), timeoutInterval: 8)
            request.httpMethod = "POST"
            request.setValue("1", forHTTPHeaderField: "X-Board-Client")
            request.setValue(token, forHTTPHeaderField: "X-Board-Key")
            Task { _ = try? await network.data(for: request) }
        }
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

    // 操控与长轮询、高清取帧分开建池。资源超时包含排队和响应正文，避免慢帧一直占住输入。
    private static func inputSession(local: Bool) -> URLSession {
        let config = URLSessionConfiguration.ephemeral
        config.allowsCellularAccess = !local
        config.timeoutIntervalForResource = local ? 2 : 4
        config.waitsForConnectivity = false
        return URLSession(configuration: config, delegate: NoRedirect(), delegateQueue: nil)
    }
    private let inputNetwork = BoardControl.inputSession(local: false)
    private let localInputNetwork = BoardControl.inputSession(local: true)

    private var localRoutes: [URL: LocalBoardRoute] = [:]
    private var nextLocalProbe: [URL: TimeInterval] = [:]
    private var localProbes: [URL: Task<LocalBoardRoute?, Never>] = [:]
    private lazy var localNetwork: URLSession = {
        let config = URLSessionConfiguration.ephemeral
        config.allowsCellularAccess = false
        config.timeoutIntervalForResource = 12
        return URLSession(configuration: config, delegate: NoRedirect(), delegateQueue: nil)
    }()

    // 仅查询当前会话有效的直连，调节帧率本身不触发授权或网络探测。
    func hasDirectPreview(_ room: Connection) -> Bool {
        if room.base.scheme == "http" { return true }
        guard let route = localRoutes[room.base] else { return false }
        return route.account == room.token && route.expires > ProcessInfo.processInfo.systemUptime
    }

    // 同网探测只提供候选地址。校验临时授权后才能复用连接，学校令牌不应直接交给候选地址。
    private func localRoute(for room: Connection, cachedOnly: Bool = false) async -> LocalBoardRoute? {
        guard room.base.scheme == "https", !room.token.isEmpty,
              rooms.contains(where: { $0.base == room.base && $0.token == room.token }) else { return nil }
        let tick = ProcessInfo.processInfo.systemUptime
        if let cached = localRoutes[room.base], cached.account == room.token, cached.expires > tick { return cached }
        // 输入不能等待四个候选地址依次探测，预览会继续刷新直连授权。
        if cachedOnly { return nil }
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

    /// 查询服务端与当前教室白板端的在线状态和版本号，供「关于课堂白板」页面展示。
    func fetchVersions(for room: Connection?) async -> (server: String, board: String) {
        guard let room else { return (boardString("未连接"), boardString("未选择教室")) }
        var serverText = boardString("局域网直连")
        if room.roomId != nil, let origin = room.serverOrigin, let url = URL(string: "/version", relativeTo: origin) {
            var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 8)
            request.httpMethod = "GET"
            if let (data, response) = try? await network.data(for: request),
               let http = response as? HTTPURLResponse, http.statusCode == 200,
               let text = String(data: data, encoding: .utf8)?.trimmingCharacters(in: .whitespacesAndNewlines), !text.isEmpty {
                serverText = boardString("在线") + " · v" + text
            } else {
                serverText = boardString("离线或无法连接")
            }
        }
        let boardText: String
        do {
            let raw = try await call(room, "boardversion").trimmingCharacters(in: .whitespacesAndNewlines)
            // boardversion 只在白板 8 秒内轮询过时返回版本，因此非 offline 即视为在线。
            if raw == "offline" { boardText = boardString("离线") }
            else if raw.isEmpty || raw == "unknown" { boardText = boardString("在线") + " · " + boardString("旧版白板（未上报）") }
            else { boardText = boardString("在线") + " · v" + raw }
        } catch {
            // 旧版服务端没有 boardversion：退回 status 只判断在线状态。
            if let raw = try? await call(room, "status") {
                let kind = raw.split(separator: "|").first.map(String.init) ?? ""
                boardText = kind == "offline" ? boardString("离线") : boardString("在线") + " · " + boardString("版本未知")
            } else {
                boardText = boardString("状态获取失败")
            }
        }
        return (serverText, boardText)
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

    func previewFrame(for room: Connection, hash: String?, original: Bool, previous: UIImage?) async throws -> PreviewFrame {
        let remote = room.base.scheme == "https"
        if remote, let hash {
            let data = try await exchange(room, "plan", (original ? "hdframe5|" : "hdframe4|") + hash, observing: true, preview: true)
            if data == Data("F3|same".utf8) { return .unchanged }
            if data == Data("F3|stopped".utf8) { return .stopped }
            guard data.starts(with: "F3|".utf8) else { throw PreviewFailure.unsupported }
            guard data.count > 12, data.count - 12 <= 1572864, data[11] == 124 else {
                throw PreviewFailure.invalidFrame
            }
            let bytes = data[3..<11]
            guard bytes.allSatisfy({ (48...57).contains($0) || (97...102).contains($0) }),
                  let image = composePreview(data, previous: previous, original: original) else {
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

    // 原点与尺寸均为白板像素。渲染器固定 1 倍，避免 Retina 缩放使下一次补丁错位。
    private func composePreview(_ data: Data, previous: UIImage?, original: Bool) -> UIImage? {
        guard data.count > 22, data[12] == 68, data[13] == 49 else {
            return decodePreviewJPEG(Data(data.dropFirst(12)), original: original)
        }
        func word(_ i: Int) -> Int { Int(data[i]) | (Int(data[i + 1]) << 8) }
        let x = word(14), y = word(16)
        guard let base = previous, let pixels = base.cgImage,
              pixels.width == word(18), pixels.height == word(20),
              let patch = decodePreviewJPEG(Data(data.dropFirst(22)), original: original),
              let crop = patch.cgImage, x + crop.width <= pixels.width, y + crop.height <= pixels.height else { return nil }
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = true
        return UIGraphicsImageRenderer(size: base.size, format: format).image { _ in
            base.draw(at: .zero)
            patch.draw(at: CGPoint(x: x, y: y))
        }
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
        let interactive = action == "scene" && payload?.first == 77
        if allowLocal, channel == "api", board.base.scheme == "https" {
            let localRevision = revision.map { $0 >= LocalBoardRoute.revisionBase } ?? false
            let body = payload ?? Data(text.utf8)
            let isUpload = action == "scene" && body.first == 85
            let eligible = localRevision || (revision == nil && [
                "status", "plan", "scene", "addtask", "hide", "receiptdetails"
            ].contains(action))
            if eligible {
                if let grant = await localRoute(for: board, cachedOnly: interactive), let address = grant.address {
                    let route = action == "receiptdetails" ? "plan" : action
                    let localBody = action == "receiptdetails" ? Data("receipts2".utf8) : body
                    let localRev = revision.map { $0 - LocalBoardRoute.revisionBase }
                    let result: (Data, Int)?
                    do {
                        result = try await grant.exchange(using: interactive ? localInputNetwork : localNetwork, address: address, action: route,
                                                          body: localBody, revision: localRev, timeout: interactive ? 2 : (observing ? 3 : 10))
                    } catch {
                        try Task.checkCancellation()
                        // 过期请求的失败不能清除后来建立的直连。
                        if localRoutes[board.base] === grant { invalidateLocalRoute(board) }
                        if action != "status" && !preview && !isUpload {
                            throw BoardError(boardString("局域网连接已失效。请重试。"))
                        }
                        result = nil
                    }
                    if let (data, code) = result {
                        if code == 200 { return action == "status" || action == "scene" ? advanceLocalRevision(data) : data }
                        if interactive {
                            // LAN 和学校通道必须保留相同的拒绝原因，不要把系统拒绝一律显示成网络异常。
                            if code == 503 && data == Data("input-blocked".utf8) {
                                throw BoardError(boardString("Windows 拒绝了这次操作。请检查白板是否处于锁屏或管理员窗口。"))
                            }
                            if data == Data("expired".utf8) {
                                throw BoardError(boardString("操作已过期，请核对画面后重试。"))
                            }
                        }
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
        var req = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: interactive ? 4 : action == "inboximage" ? 60 : action.hasPrefix("file") ? 30 : observing ? (action == "scene" ? 10 : 4) : 20)
        req.httpMethod = "POST"
        req.httpBody = payload ?? Data(text.utf8)
        req.setValue("1", forHTTPHeaderField: "X-Board-Client")
        req.setValue(payload == nil ? "text/plain; charset=utf-8" : "application/octet-stream", forHTTPHeaderField: "Content-Type")
        if !board.token.isEmpty { req.setValue(board.token, forHTTPHeaderField: "X-Board-Key") }
        if let revision { req.setValue(String(revision), forHTTPHeaderField: "X-Board-Revision") }
        try Task.checkCancellation()
        let (data, response) = try await (interactive ? inputNetwork : network).data(for: req)
        try Task.checkCancellation()
        let code = (response as? HTTPURLResponse)?.statusCode
        if code == 200 { return data }
        if preview && code == 403 { throw PreviewFailure.denied }
        if preview && text.hasPrefix("hdframe") && (code == 400 || code == 404) {
            throw PreviewFailure.unsupported
        }
        let reply = String(decoding: data, as: UTF8.self)
        if interactive && reply == "expired" {
            throw BoardError(boardString("操作已过期，请核对画面后重试。"))
        }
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
            // 迟到的拒绝响应不能注销已重新登录的同一教室。
            if !observing && action != "pair" {
                let retained = rooms.filter { $0.base != board.base || $0.token != board.token }
                if retained.count != rooms.count && StoredBoard.save(retained, removed: removed, aliases: aliases) {
                    rooms = retained
                    if connection?.base == board.base && connection?.token == board.token {
                        choose(nil)
                        address = board.base.absoluteString
                    }
                }
            }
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

    private func loginToServer(_ entered: Connection, register: Bool = false) async throws -> String {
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
            let statusCode = (response as? HTTPURLResponse)?.statusCode ?? 0
            let text = String(decoding: data, as: UTF8.self)
            guard statusCode == 200 else {
                if register {
                    if statusCode == 409 || text == "exists" { throw BoardError(boardString("该教师账号已被占用，请更换账号名。")) }
                    if statusCode == 429 || text == "wait" { throw BoardError(boardString("操作过于频繁，请稍后再试。")) }
                    if statusCode == 400 || text == "invalid" { throw BoardError(boardString("账号需为 1–31 位小写字母、数字或连字符（不能为 admin），密码至少 10 位。")) }
                    throw BoardError(boardString("注册失败，请检查服务器地址或稍后重试。"))
                }
                throw BoardError(boardString("登录失败，请核对账号、密码或稍后重试。"))
            }
            return text
        }
        let rawUser = username.trimmingCharacters(in: .whitespacesAndNewlines)
        let normalizedUser = register ? rawUser.lowercased() : rawUser
        if register {
            guard normalizedUser.range(of: "^[a-z0-9][a-z0-9-]{0,30}$", options: .regularExpression) != nil, normalizedUser != "admin" else {
                throw BoardError(boardString("账号需为 1–31 位小写字母、数字或连字符，不能使用 admin。"))
            }
            guard password.unicodeScalars.count >= 10, password.utf8.count <= 128 else {
                throw BoardError(boardString("密码至少 10 位且不超过 128 字节。"))
            }
            guard password == confirmPassword else {
                throw BoardError(boardString("两次输入的密码不一致。"))
            }
        }
        let safe = CharacterSet(charactersIn: "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-._~")
        guard let user = normalizedUser.addingPercentEncoding(withAllowedCharacters: safe),
              let secret = password.addingPercentEncoding(withAllowedCharacters: safe) else { throw BoardError(boardString("账号或密码无效。")) }
        let token = try await exchange(register ? "register" : "login", "user="+user+"&password="+secret)
        guard token.range(of: "^[0-9a-f]{32}$", options: .regularExpression) != nil else { throw BoardError(boardString("登录响应无效。")) }
        username = normalizedUser
        password = ""
        confirmPassword = ""
        try saveSchoolSession(user: normalizedUser, origin: origin, token: token)
        Task { await self.refreshAccountInfo() }
        if register {
            registeringTeacher = false
            return boardString("教师账号已注册，可在左上角「设置 → 账户管理」或「教师管理台」添加新教室。")
        }
        let rows = try await exchange("rooms", "", token)
        let allowed = parseRooms(rows, origin: origin, token: token)
        guard !allowed.isEmpty else { throw BoardError(boardString("已登录教师账号，当前尚无教室。可在左上角「设置 → 账户管理」直接添加新教室。")) }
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
        if selected == nil { return boardString("已移除本服务器的班级。可在「设置 → 账户管理」添加或恢复班级。") }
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
            if board.base.scheme == "https" { return try await self.loginToServer(board, register: self.registeringTeacher) }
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

@MainActor private struct RoomTools: View {
    @Environment(\.colorScheme) private var scheme
    @State private var tone: BoardNoticeTone = .progress
    @ObservedObject var board: BoardControl
    let room: Connection
    @AppStorage("teacher.timer.hours") private var hours = 0
    @AppStorage("teacher.timer.minutes") private var minutes = 3
    @AppStorage("teacher.timer.seconds") private var seconds = 0
    @AppStorage("teacher.timer.bell") private var bell = true
    @State private var timerExpanded = false
    @State private var start = Date()
    @State private var end = Date()
    @State private var note = ""
    @State private var busy = false
    /// 白板端倒计时协议 `K<0|1><秒数>` 接受 1~86400 秒（1 秒至 24 小时）；满 1 小时显示 HH:MM:SS。
    private var clampedHours: Int { min(24, max(0, hours)) }
    private var clampedMinutes: Int { clampedHours >= 24 ? 0 : min(59, max(0, minutes)) }
    private var clampedSeconds: Int { clampedHours >= 24 ? 0 : min(59, max(0, seconds)) }
    private var totalSeconds: Int { clampedHours * 3600 + clampedMinutes * 60 + clampedSeconds }
    private var durationLabel: String {
        clampedHours > 0
            ? String(format: "%02d:%02d:%02d", clampedHours, clampedMinutes, clampedSeconds)
            : String(format: "%02d:%02d", clampedMinutes, clampedSeconds)
    }
    var body: some View {
        Section(boardString("课堂工具")) {
            // 倒计时默认收起，避免三列滚轮占用课堂工具页首屏空间；点击标题行展开或收起。
            DisclosureGroup(isExpanded: $timerExpanded) {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach([60, 180, 300, 600, 900, 3600, 86400], id: \.self) { preset in
                            let active = totalSeconds == preset
                            let label = preset >= 3600
                                ? boardString("%d 小时", preset / 3600)
                                : boardString("%d 分钟", preset / 60)
                            Button(label) {
                                hours = preset / 3600
                                minutes = (preset % 3600) / 60
                                seconds = 0
                            }
                            .buttonStyle(.bordered)
                            .tint(active ? .accentColor : .secondary)
                            .controlSize(.small)
                        }
                    }
                }
                // 三列原生滚轮拨动时/分/秒；选满 24 小时时锁定分、秒为 0，确保总时长不超过 86400 秒。
                HStack(spacing: 0) {
                    Picker(boardString("时"), selection: Binding(
                        get: { clampedHours },
                        set: { v in
                            hours = min(24, max(0, v))
                            if hours >= 24 { minutes = 0; seconds = 0 }
                        }
                    )) {
                        ForEach(0...24, id: \.self) { h in
                            Text("\(h) \(boardString("时"))").monospacedDigit().tag(h)
                        }
                    }
                    .pickerStyle(.wheel)
                    .frame(maxWidth: .infinity)
                    .clipped()

                    Picker(boardString("分"), selection: Binding(
                        get: { clampedMinutes },
                        set: { v in minutes = clampedHours >= 24 ? 0 : min(59, max(0, v)) }
                    )) {
                        ForEach(0...59, id: \.self) { m in
                            Text("\(m) \(boardString("分"))").monospacedDigit().tag(m)
                        }
                    }
                    .pickerStyle(.wheel)
                    .frame(maxWidth: .infinity)
                    .clipped()
                    .disabled(clampedHours >= 24)
                    .opacity(clampedHours >= 24 ? 0.38 : 1)

                    Picker(boardString("秒"), selection: Binding(
                        get: { clampedSeconds },
                        set: { v in seconds = clampedHours >= 24 ? 0 : min(59, max(0, v)) }
                    )) {
                        ForEach(0...59, id: \.self) { s in
                            Text("\(s) \(boardString("秒"))").monospacedDigit().tag(s)
                        }
                    }
                    .pickerStyle(.wheel)
                    .frame(maxWidth: .infinity)
                    .clipped()
                    .disabled(clampedHours >= 24)
                    .opacity(clampedHours >= 24 ? 0.38 : 1)
                }
                .frame(height: 150)
                Toggle(boardString("结束时响铃"), isOn: $bell)
                BoardRowButton(boardString("开始倒计时")) {
                    let sec = totalSeconds
                    guard sec >= 1 && sec <= 86400 else {
                        tone = .error
                        note = boardString("倒计时时长需在 1 秒至 24 小时之间。")
                        return
                    }
                    scene("K" + (bell ? "1" : "0") + String(sec))
                }
                BoardRowButton(boardString("暂停 / 继续")) { scene("KP") }
                BoardRowButton(boardString("加一分钟")) { scene("KA") }
                BoardRowButton(boardString("取消倒计时")) { scene("KC") }
            } label: {
                HStack {
                    Text(boardString("倒计时"))
                    Spacer()
                    Text(durationLabel).font(.title3.weight(.semibold)).monospacedDigit()
                        .foregroundStyle(.secondary)
                }
            }
            BoardRowButton(boardString("测试白板中文语音")) { scene("I同学们好，这是课堂白板中文试音。") }
        }.disabled(busy)
        if room.base.scheme == "https" {
            Section(boardString("免打扰（手机当地时间）")) {
                BoardRowButton(boardString("立即开启免打扰")) { quiet("now") }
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
                    guard v.count >= 3 else { throw BoardError(boardString("无法读取免打扰设置。")) }
                    let manual = v.count >= 4 && v[3] != 0
                    let daily = v[0] != v[1] ? String(format:boardString("%02d:%02d 至 %02d:%02d（UTC 偏移 %d 分钟）"),v[0]/60,v[0]%60,v[1]/60,v[1]%60,v[2]) : ""
                    if manual {
                        note = daily.isEmpty ? boardString("免打扰已立即开启（直到手动关闭）。") : (boardString("免打扰已立即开启；每日 ") + daily)
                    } else {
                        note = daily.isEmpty ? boardString("免打扰已关闭。") : daily
                    }
                } else if cmd == "now" {
                    note = boardString("免打扰已立即开启，直到手动关闭。")
                } else if cmd == "0|0|0" {
                    note = boardString("免打扰已关闭。")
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
    private func historyPages(_ room: Connection, _ action: String, _ body: String, after: Int64 = 0, firstPage: Bool = false, cursor: Int64? = nil) async throws -> String {
        var before: Int? = cursor.map { Int($0) }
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
            if firstPage || rows.count < (action == "inbox" ? 30 : 50) || Int64(oldest) <= after + 1 { break }
            before = oldest
        }
        return result
    }

    func replyHistory(for room: Connection, firstPage: Bool = false, cursor: Int64? = nil) async throws -> [InboxReplyRecord] {
        let raw: String
        let reportsRead: Bool
        do {
            raw = try await historyPages(room, "replyhistory", "read", firstPage: firstPage, cursor: cursor)
            reportsRead = true
        } catch {
            try Task.checkCancellation()
            if firstPage { throw error }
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

    func inboxEntries(for room: Connection, after: Int64 = 0, firstPage: Bool = false, cursor: Int64? = nil) async throws -> [InboxEntry] {
        let raw = try await historyPages(room, "inbox", "images", after: after, firstPage: firstPage, cursor: cursor)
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
        var complete = false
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

    @State private var inboxPath: [URL] = []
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
            historyVersion += 1
            hiddenEntries.insert(entry.id)
            if let index = classrooms.firstIndex(where: { $0.id == entry.source.base }) {
                classrooms[index].entries?.removeAll { $0.id == entry.id }
            }
        } catch { self.error = boardString("无法删除消息，请检查连接或更新学校服务器。") }
    }

    var body: some View {
        NavigationStack(path: $inboxPath) {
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
            // 对话页保留系统返回手势，只在班级列表根页关闭收件箱。
            .boardSwipeBack { if inboxPath.isEmpty { dismiss() } }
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
        @State private var visibleCount = 30
        @State private var expanding = false
        // 新首页与已有回复无交集时可能缺页，重置旧游标，避免把两段不连续的历史直接拼接。
        private func mergeReplies(_ recent: [InboxReplyRecord], at index: Int) {
            let previous = classrooms[index].replies ?? []
            if recent.count == 50, let boundary = recent.last?.id, previous.contains(where: { $0.id == boundary }) {
                classrooms[index].replies = recent + previous.filter { $0.id < boundary }
            } else {
                classrooms[index].replies = recent
                if recent.count == 50 { classrooms[index].complete = false }
            }
        }

        // 双向游标独立，响应到达时核对原页边界，防止清空后恢复旧消息。
        private func expandHistory() async {
            guard !expanding, let current = classroom,
                  let entries = current.entries, let replies = current.replies else { return }
            expanding = true
            defer { expanding = false }
            let version = historyVersion
            let source = current.source
            do {
                var incoming: [InboxEntry] = []
                var outgoing: [InboxReplyRecord] = []
                if let cursor = entries.last?.id {
                    incoming = try await board.inboxEntries(for: source, firstPage: true, cursor: cursor)
                }
                if let cursor = replies.last?.id {
                    outgoing = try await board.replyHistory(for: source, firstPage: true, cursor: cursor)
                }
                guard !Task.isCancelled, version == historyVersion,
                      let i = classrooms.firstIndex(where: { $0.id == id && $0.source.token == source.token }),
                      classrooms[i].entries?.last?.id == entries.last?.id,
                      classrooms[i].replies?.last?.id == replies.last?.id else { return }
                classrooms[i].entries?.append(contentsOf: incoming)
                classrooms[i].replies?.append(contentsOf: outgoing)
                classrooms[i].complete = incoming.count < 30 && outgoing.count < 50
                visibleCount += 30
            } catch { status = boardString("无法读取历史记录") }
        }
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
                if let history = try? await board.replyHistory(for: source, firstPage: true),
                   let index = classrooms.firstIndex(where: { $0.id == id && $0.source.token == source.token }) {
                    mergeReplies(history, at: index)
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
                   let history = try? await board.replyHistory(for: source, firstPage: true), version == historyVersion,
                   !Task.isCancelled, !sending,
                   let index = classrooms.firstIndex(where: { $0.id == id && $0.source.token == source.token }) {
                    mergeReplies(history, at: index)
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
                            if !classroom.complete && classroom.entries != nil && classroom.replies != nil && ((classroom.entries?.count ?? 0) >= 30 || (classroom.replies?.count ?? 0) >= 50) {
                                Button { Task { await expandHistory() } } label: { Image(systemName: "ellipsis") }
                                    .disabled(expanding).accessibilityLabel("加载更早的消息")
                            } else if items.count > visibleCount {
                                Button { visibleCount += 30 } label: { Image(systemName: "ellipsis") }
                                    .accessibilityLabel("加载更早的消息")
                            }
                            ForEach(items.suffix(visibleCount)) { message in bubble(message) }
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
                let entries = try? await board.inboxEntries(for: source, firstPage: true)
                try Task.checkCancellation()
                let replies = try? await board.replyHistory(for: source, firstPage: true)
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

@MainActor final class TeacherDictation: ObservableObject {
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
@MainActor final class SharedIncomingItem: ObservableObject {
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
    @ObservedObject var board: BoardControl
    @Environment(\.dismiss) private var dismiss
    @Environment(\.colorScheme) private var colorScheme
    @AppStorage(BoardLanguage.storageKey) private var language = BoardLanguage.system
    @AppStorage("appearance.theme") private var appearance = "system"
    @AppStorage("appearance.font") private var fontSize = "system"
    @AppStorage("appearance.family") private var family = BoardColorFamily.ocean
    @AppStorage("appearance.textTone") private var textTone = BoardTextTone.system

    private var accountSummary: String {
        if board.hasSchoolSession {
            return board.signedInUser.isEmpty ? (board.schoolOrigin?.host ?? boardString("已登录")) : board.signedInUser
        }
        return boardString("未登录")
    }

    var body: some View {
        NavigationStack {
            Form {
                Section(boardString("账户与教室")) {
                    NavigationLink {
                        AccountManagementView(board: board, closeSettings: { dismiss() })
                    } label: {
                        HStack {
                            Label(boardString("账户管理"), systemImage: "person.crop.circle")
                            Spacer()
                            Text(accountSummary).foregroundStyle(.secondary).lineLimit(1)
                        }
                    }
                }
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
                    NavigationLink { BoardAbout(board: board) } label: { Label(boardString("关于课堂白板"), systemImage: "info.circle") }
                }
            }
            .pickerStyle(.navigationLink)
            .boardForm().boardBar().navigationTitle(boardString("设置"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button(boardString("完成")) { dismiss() } } }
            .task { await board.refreshAccountInfo() }
        }
    }
}

@MainActor private struct AccountManagementView: View {
    @ObservedObject var board: BoardControl
    let closeSettings: () -> Void
    @State private var newRoomId = ""
    @State private var newRoomLabel = ""
    @State private var newRoomPass = ""
    @State private var lanAddress = ""
    @State private var lanPin = ""
    @State private var lanNickname = ""
    @State private var working = false
    @State private var feedback = ""
    @State private var feedbackError = false
    @State private var confirmSignOut = false

    private func runTask(_ action: @escaping () async throws -> String) {
        guard !working else { return }
        working = true
        feedback = ""
        feedbackError = false
        Task {
            defer { working = false }
            do {
                feedback = try await action()
                feedbackError = false
            } catch {
                feedback = (error as? BoardError)?.message ?? error.localizedDescription
                feedbackError = true
            }
        }
    }

    var body: some View {
        Form {
            Section(boardString("已登录账号")) {
                if board.hasSchoolSession {
                    LabeledContent(boardString("教师账号"), value: board.signedInUser.isEmpty ? boardString("读取中…") : board.signedInUser)
                    if let origin = board.schoolOrigin {
                        LabeledContent(boardString("学校服务器"), value: origin.absoluteString)
                    }
                    BoardRowButton(boardString("退出登录"), role: .destructive) {
                        confirmSignOut = true
                    }.disabled(working || board.busy)
                } else {
                    Text(boardString("当前未登录学校教师账号。")).foregroundStyle(.secondary)
                }
            }
            Section(boardString("管理中的班级")) {
                if board.rooms.isEmpty {
                    Text(boardString("暂无已连接的班级。")).foregroundStyle(.secondary)
                } else {
                    ForEach(board.rooms, id: \.base) { room in
                        NavigationLink { RoomEditor(board: board, room: room) } label: {
                            VStack(alignment: .leading, spacing: 2) {
                                HStack(spacing: 6) {
                                    Text(room.label)
                                    if board.connection?.base == room.base {
                                        Text(boardString("当前")).font(.caption2).padding(.horizontal, 6).padding(.vertical, 2)
                                            .background(Color.accentColor.opacity(0.16), in: Capsule())
                                            .foregroundStyle(.tint)
                                    }
                                }
                                Text(room.roomId != nil
                                     ? (board.isOwnedSchoolRoom(room) ? boardString("编号：%@ · 可同步管理", room.roomId ?? "") : boardString("编号：%@ · 授权教室", room.roomId ?? ""))
                                     : room.base.absoluteString)
                                    .font(.caption).foregroundStyle(.secondary)
                            }
                        }
                    }
                }
            }
            if board.hasSchoolSession {
                Section(boardString("添加新教室（同步到服务端）")) {
                    TextField(boardString("教室编号（小写字母、数字或连字符）"), text: $newRoomId)
                        .textInputAutocapitalization(.never).autocorrectionDisabled()
                    TextField(boardString("教室名称"), text: $newRoomLabel)
                    SecureField(boardString("白板登录密码（至少 10 位）"), text: $newRoomPass)
                    BoardRowButton(boardString("注册并添加教室")) {
                        let id = newRoomId, label = newRoomLabel, pw = newRoomPass
                        runTask {
                            try await board.createSchoolRoom(id: id, label: label, password: pw)
                            newRoomId = ""; newRoomLabel = ""; newRoomPass = ""
                            return boardString("教室已注册并同步到列表，当前选中班级保持不变。")
                        }
                    }.disabled(working)
                }
            }
            Section(boardString("添加局域网教室")) {
                TextField(boardString("局域网白板 IPv4 地址"), text: $lanAddress)
                    .keyboardType(.URL).textInputAutocapitalization(.never).autocorrectionDisabled()
                SecureField(boardString("8 位配对码"), text: $lanPin).keyboardType(.numberPad)
                TextField(boardString("教室名称（可选）"), text: $lanNickname)
                BoardRowButton(boardString("配对并添加局域网教室")) {
                    let addr = lanAddress, pin = lanPin, nick = lanNickname
                    runTask {
                        try await board.addLocalRoom(address: addr, pin: pin, nickname: nick)
                        lanAddress = ""; lanPin = ""; lanNickname = ""
                        return boardString("局域网教室已添加，当前选中班级保持不变。")
                    }
                }.disabled(working)
            }
            if working { ProgressView(boardString("正在同步…")) }
            if !feedback.isEmpty {
                Text(feedback).foregroundStyle(feedbackError ? .red : .secondary)
            }
        }
        .boardForm()
        .boardBar()
        .navigationTitle(boardString("账户管理"))
        .task { await board.refreshAccountInfo() }
        .alert(boardString("确认退出登录？"), isPresented: $confirmSignOut) {
            Button(boardString("取消"), role: .cancel) {}
            Button(boardString("退出登录"), role: .destructive) {
                do {
                    try board.signOut()
                    if board.connection == nil { closeSettings() }
                } catch {
                    feedback = (error as? BoardError)?.message ?? error.localizedDescription
                    feedbackError = true
                }
            }
        } message: { Text(boardString("将清除本机的学校教师登录会话与该学校教室，保留局域网白板配对。")) }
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
                Text(boardString("操控时单指点击或拖拽白板，双指平移或缩放手机画面。"))
                Text(boardString("在底栏左右滑动切换页面。通话和白板消息页从左边缘右滑返回。"))
                Text(boardString("视频默认自动选择画面通道。也可在通话前或通话中指定 HTTPS 或 WebRTC。"))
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

@MainActor private struct BoardAbout: View {
    @ObservedObject var board: BoardControl
    @State private var serverVersion = "—"
    @State private var boardVersion = "—"
    @State private var loading = false
    private var version: String { Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "—" }
    private var build: String { Bundle.main.object(forInfoDictionaryKey: "CFBundleVersion") as? String ?? "—" }

    private func reloadVersions() async {
        loading = true
        let result = await board.fetchVersions(for: board.connection)
        serverVersion = result.server
        boardVersion = result.board
        loading = false
    }

    var body: some View {
        Form {
            Section {
                Label(boardString("课堂白板"), systemImage: "display").font(.title2.weight(.semibold))
                Text(boardString("查看白板、发送课堂素材、安排定时任务和回复班级消息。"))
                    .foregroundStyle(.secondary)
                LabeledContent(boardString("控制端版本"), value: "v" + version)
                LabeledContent(boardString("构建号"), value: build)
                LabeledContent(boardString("服务端"), value: serverVersion)
                LabeledContent(board.connection.map { boardString("白板端（\($0.label)）") } ?? boardString("白板端"), value: boardVersion)
            }
            Section {
                BoardRowButton(loading ? boardString("正在刷新版本…") : boardString("刷新版本信息")) {
                    Task { await reloadVersions() }
                }.disabled(loading)
                if let project = URL(string: "https://github.com/morpheusyeh/ClassBoard") {
                    Link(destination: project) { Label(boardString("项目主页"), systemImage: "arrow.up.right.square") }
                        .buttonStyle(BoardPressStyle(.row)).listRowInsets(EdgeInsets())
                }
            }
        }
        .boardForm().boardBar().navigationTitle(boardString("关于课堂白板"))
        .task { await reloadVersions() }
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
                            Picker(boardString("账号方式"), selection: $board.registeringTeacher) {
                                Text(boardString("教师登录")).tag(false)
                                Text(boardString("注册教师账号")).tag(true)
                            }.pickerStyle(.segmented)
                            TextField(boardString("教师账号"), text: $board.username).textInputAutocapitalization(.never).autocorrectionDisabled()
                            SecureField(board.registeringTeacher ? boardString("设置密码（至少 10 位）") : boardString("账号密码"), text: $board.password)
                            if board.registeringTeacher {
                                SecureField(boardString("确认密码"), text: $board.confirmPassword)
                                Text(boardString("账号限 1–31 位小写字母、数字或连字符，注册后可在「教师管理台」注册教室。")).font(.caption).foregroundStyle(.secondary)
                            }
                        } else {
                            TextField(boardString("教室名称（可选）"), text: $board.nickname)
                            SecureField(boardString("8 位配对码"), text: $board.pin).keyboardType(.numberPad)
                        }
                        BoardRowButton(board.registeringTeacher && board.address.trimmingCharacters(in: .whitespacesAndNewlines).lowercased().hasPrefix("https://") ? boardString("注册教师账号") : boardString("连接")) { board.pair() }.disabled(board.busy)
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
                    let key = room.inboxKey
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

    // 控制端只提供教师管理台（/teacher）入口，不暴露服务器管理后台（/admin）。
    private func serverPages(_ origin: URL) -> some View {
        Link(destination: origin.appendingPathComponent("teacher")) {
            Label(boardString("教师管理台"), systemImage: "person.crop.rectangle")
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
            if let origin = board.schoolOrigin ?? board.connection?.serverOrigin {
                serverPages(origin)
            }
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
    @StateObject private var inputChannel = BoardInputChannel()
    @State private var showRemoteText = false
    @State private var remoteTextDraft = ""
    @State private var showCallSheet = false
    @State private var showInbox = false
    @StateObject private var noticeDictation = TeacherDictation()
    @AppStorage("teacher.desk.inlineTools") private var inlineTools = true
    private enum NoticeField: Hashable { case message, firstChoice, secondChoice }
    @FocusState private var noticeFocus: NoticeField?

    private func sendBoardRemote(_ data: Data) {
        guard remoteControl else { return }
        inputChannel.send(data, board: board, room: room) { remoteControl = false }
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
                notice.modifier(ClassroomTabEntrance(selection: $tab, index: 0))
                    .tabItem { Label(boardString("文字"),systemImage:"text.bubble.fill") }.tag(0)
                boardScreen.modifier(ClassroomTabEntrance(selection: $tab, index: 1))
                    .tabItem { Label(boardString("白板画面"),systemImage:"display") }.tag(1)
                MediaPanel(board:board,room:room,photo:$photo,sound:$sound,recordings:$recordings,
                           selectedRecording:$selectedRecording)
                    .modifier(ClassroomTabEntrance(selection: $tab, index: 2))
                    .tabItem { Label(boardString("媒体"),systemImage:"photo.on.rectangle") }.tag(2)
                Form { NativePlanner(board:board,room:room,photo:photo,sound:sound,pane:$pane,message:$taskDraft) }
                    .boardForm()
                    .modifier(ClassroomTabEntrance(selection: $tab, index: 3))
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
            if !enabled { inputChannel.stop() }
        }
        .onChange(of: phase) { if $0 == .background { remoteControl = false; listening.stop() } }
        .onDisappear {
            if !viewport { inputChannel.stop(); remoteControl = false; listening.stop() }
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
                          clickMode: $clickMode, remoteStatus: $inputChannel.status, sendRemote: sendBoardRemote,
                          scrollTarget: { inputChannel.scrollTarget() },
                          onViewportChange: { inputChannel.updateViewport($0) })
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

    private var boardActions: some View {
        HStack(spacing: 8) {
            if room.base.scheme == "https" {
                Button {
                    remoteControl.toggle()
                    inputChannel.status = ""
                    if remoteControl { inlineTools = true }
                } label: {
                    BoardToolLabel(title: remoteControl ? boardString("切回浏览") : boardString("操控白板"), icon: "cursorarrow")
                }
                .buttonStyle(BoardPressStyle(.bordered))
                .tint(remoteControl ? boardFamily.tint(colorScheme) : Color.primary)
                .accessibilityValue(remoteControl ? boardString("开") : boardString("关"))
            }
            if remoteControl {
                Button { inlineTools.toggle() } label: {
                    Label(inlineTools ? boardString("隐藏工具栏") : boardString("显示工具栏"), systemImage: "slider.horizontal.3")
                        .labelStyle(.iconOnly)
                        .frame(width: 20)
                }
                .buttonStyle(BoardPressStyle(.bordered))
            }
            Button(action: preview) {
                BoardToolLabel(title: boardString("全屏"), icon: "arrow.up.left.and.arrow.down.right")
            }
            .buttonStyle(BoardPressStyle(.prominent)).tint(boardFamily.action)
            Menu {
                Button(boardString("退出展示"), role: .destructive) { board.stop() }
            } label: {
                Label(boardString("更多"), systemImage: "ellipsis.circle").labelStyle(.iconOnly)
                    .frame(width: 44, height: 44)
                    .background(.primary.opacity(0.08), in: RoundedRectangle(cornerRadius: 14))
                    .contentShape(Rectangle())
            }
        }
        .controlSize(.small)
        .disabled(board.busy)
    }

    private var boardScreen: some View {
        // 横屏合并成一行，为白板保留高度。只改变布局，不重建监听和遥控会话。
        let controls = verticalSize == .compact
            ? AnyLayout(HStackLayout(spacing: 8))
            : AnyLayout(VStackLayout(spacing: 8))
        return VStack(spacing: 10) {
            ZStack {
                Color.black
                if tab == 1 && !viewport && !showCallSheet {
                    HDCanvas(board: board, room: room, localViewport: true, remoteControl: remoteControl,
                             clickMode: clickMode, onRemoteSend: sendBoardRemote,
                             onViewportChange: { inputChannel.updateViewport($0) },
                             inputStatus: inputChannel.status)
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .clipShape(RoundedRectangle(cornerRadius: 20))
            .padding(.horizontal, 12).padding(.top, 8)
            if remoteControl && inlineTools {
                RemoteDeckBar(clickMode: $clickMode, send: sendBoardRemote,
                              scrollTarget: { inputChannel.scrollTarget() },
                              onText: { showRemoteText = true })
                    .padding(.horizontal, 12)
            }
            VStack(spacing: 6) {
                controls {
                    if room.base.scheme == "https" {
                        BoardListeningControls(listening: listening, board: board, room: room, expanded: true)
                    }
                    boardActions
                }
                .font(.subheadline.weight(.medium))
                if !listening.status.isEmpty {
                    Text(listening.status).font(.footnote).foregroundStyle(.secondary)
                        .frame(maxWidth: .infinity, alignment: .leading)
                }
            }
            .padding(8)
            .background { deskSurface(radius: 18) }
            .padding(.horizontal, 12).padding(.bottom, 8)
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
        inputChannel.stop()
        inputChannel.resetPointer()
        remoteControl = false
        clickMode = 76
        inputChannel.status = ""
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
    @State private var boardPassword = ""
    @State private var confirming = false
    @State private var working = false
    @State private var error = ""
    @State private var notice = ""
    @Environment(\.dismiss) private var dismiss

    init(board: BoardControl, room: Connection) {
        self.board = board
        self.room = room
        _name = State(initialValue: room.label)
    }

    private var owned: Bool { board.isOwnedSchoolRoom(room) }

    var body: some View {
        Form {
            Section(owned ? boardString("教室名称（同步到服务端）") : boardString("本机班级名称")) {
                TextField(boardString("班级名称"), text: $name)
                Text(room.base.absoluteString).font(.caption).foregroundStyle(.secondary)
                BoardRowButton(owned ? boardString("保存并同步名称") : boardString("保存名称")) {
                    guard !working else { return }
                    working = true; error = ""; notice = ""
                    Task {
                        defer { working = false }
                        do { try await board.renameRoomSync(room, to: name); dismiss() }
                        catch { self.error = (error as? BoardError)?.message ?? error.localizedDescription }
                    }
                }.disabled(working)
            }
            if owned {
                Section(boardString("白板登录密码（同步到服务端）")) {
                    SecureField(boardString("新白板登录密码（至少 10 位）"), text: $boardPassword)
                    BoardRowButton(boardString("重置白板登录密码")) {
                        guard !working else { return }
                        working = true; error = ""; notice = ""
                        let pw = boardPassword
                        Task {
                            defer { working = false }
                            do {
                                try await board.resetBoardPassword(for: room, password: pw)
                                boardPassword = ""
                                notice = boardString("白板登录密码已重置，旧白板需使用新密码重新登录。")
                            } catch {
                                self.error = (error as? BoardError)?.message ?? error.localizedDescription
                            }
                        }
                    }.disabled(working)
                }
            }
            BoardRowButton(owned ? boardString("删除教室（同步服务端）") : boardString("从本机移除"), role: .destructive) {
                confirming = true
            }.disabled(working)
            if working { ProgressView(boardString("正在同步…")) }
            if !notice.isEmpty { Text(notice).foregroundStyle(.secondary) }
            if !error.isEmpty { Text(error).foregroundStyle(.red) }
        }
        .boardForm()
        .boardBar()
        .navigationTitle(boardString("编辑班级"))
        .alert(owned ? boardString("删除教室“%@”？", room.label) : boardString("从本机移除“%@”？", room.label), isPresented: $confirming) {
            Button(boardString("取消"), role: .cancel) {}
            Button(owned ? boardString("确认删除") : boardString("移除"), role: .destructive) {
                guard !working else { return }
                working = true; error = ""
                Task {
                    defer { working = false }
                    do { try await board.deleteRoomSync(room); dismiss() }
                    catch { self.error = (error as? BoardError)?.message ?? error.localizedDescription }
                }
            }
        } message: {
            Text(owned
                 ? boardString("将从服务端和本机同时删除该教室，并断开其白板连接、清空消息记录。")
                 : boardString("移除后，可扫描该班级二维码或输入完整班级地址重新添加。"))
        }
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
                guard room.stillAuthorized else { continue }
                let key = room.inboxKey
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
                guard room.stillAuthorized else { continue }
                let latest = entries.map(\.id).max() ?? 0
                guard let previous, latest > previous else {
                    if previous == nil { defaults.set(String(latest), forKey: key) }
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

                let identifier = room.inboxKey + "." + String(latest)
                let notification = UNNotificationRequest(identifier: identifier, content: content, trigger: nil)
                do {
                    // 提交系统通知前后复核登录，处理系统调用期间退出的情况。
                    guard room.stillAuthorized, !Task.isCancelled else { continue }
                    try await center.add(notification)
                    guard room.stillAuthorized else {
                        center.removePendingNotificationRequests(withIdentifiers: [identifier])
                        center.removeDeliveredNotifications(withIdentifiers: [identifier])
                        continue
                    }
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
