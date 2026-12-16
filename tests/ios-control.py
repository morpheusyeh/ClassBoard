"""用 Swift 编译实际手势、坐标和发送队列。UI 触点及网络回调由测试注入。"""
from pathlib import Path
import subprocess
import tempfile

source = (Path(__file__).resolve().parents[1]/'iOS/ClassBoard/Sources/BoardPreview.swift').read_text()
def section(start, end):
    pos = source.index(start)
    return source[pos:source.index(end, pos)] + "\n"

swift = """
import Foundation
protocol ObservableObject {}
@propertyWrapper struct Published<Value> { var wrappedValue: Value }
func boardString(_ value: String) -> String { value }
struct Connection {}
struct BoardError: LocalizedError {
    let message: String
    var errorDescription: String? { message }
    init(_ message: String) { self.message = message }
}
@MainActor final class BoardControl {
    var sent = [Data]()
    var stalled: CheckedContinuation<String, Never>?
    var reply = "idle|1"
    func call(_ room: Connection, _ action: String, payload: Data, observing: Bool) async throws -> String {
        precondition(action == "scene" && observing)
        sent.append(payload)
        if sent.count == 1 { return await withCheckedContinuation { stalled = $0 } }
        return reply
    }
}
class UITouch: NSObject {
    var point = CGPoint.zero
    func location(in view: UIView) -> CGPoint { point }
}
class UIEvent {}
class UIView {
    var bounds = CGRect(x: 0, y: 0, width: 400, height: 200)
    func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent?) {}
    func touchesMoved(_ touches: Set<UITouch>, with event: UIEvent?) {}
    func touchesEnded(_ touches: Set<UITouch>, with event: UIEvent?) {}
    func touchesCancelled(_ touches: Set<UITouch>, with event: UIEvent?) {}
}
struct UIImage { let size = CGSize(width: 1600, height: 800) }
""" + section('@MainActor final class BoardInputChannel', 'enum RemoteDeckKey') + """
final class Viewport {
    var zoom: CGFloat = 1, pinch: CGFloat = 1
    var pan = CGSize.zero, translation = CGSize.zero
    var image: UIImage? = UIImage()
    var recovering = false
    var clickMode: UInt8 = 76
    var onRemoteSend: ((Data) -> Void)?
    var onViewportChange: ((CGRect) -> Void)?
    func showRipple(_ point: CGPoint) {}
""" + section('    final class TouchView:', '\n}\n') + section('    private func fittedSize', '    private func showRipple') + section('    private func adjustViewport', '    // 手势给出') + """
    func check() {
        let view = TouchView(), a = UITouch(), b = UITouch()
        var packets = [Data]()
        onRemoteSend = { packets.append($0) }
        view.ready = true
        view.single = { self.handleRemoteGesture($0, $1, size: view.bounds.size) }
        view.transformView = { self.adjustViewport($0, $1, $2, size: view.bounds.size) }
        a.point = CGPoint(x: 150, y: 100)
        b.point = CGPoint(x: 250, y: 100)
        view.touchesBegan([a], with: nil)
        view.touchesBegan([b], with: nil)
        a.point.x = 130
        b.point.x = 330
        view.touchesMoved([a,b], with: nil)
        view.touchesEnded([a], with: nil)
        view.touchesEnded([b], with: nil)
        precondition(packets.isEmpty && zoom == 2 && pan.width == 30)
        a.point.x = 230
        view.touchesBegan([a], with: nil)
        view.touchesEnded([a], with: nil)
        precondition(packets == [Data([77,76,0,128,0,128])])
        view.touchesBegan([a,b], with: nil)
        a.point.x -= 30
        b.point.x -= 30
        view.touchesMoved([a,b], with: nil)
        view.touchesEnded([b], with: nil)
        view.touchesEnded([a], with: nil)
        precondition(pan.width == 0 && packets.count == 1)
        view.touchesBegan([a], with: nil)
        view.touchesCancelled([a], with: nil)
        view.touchesEnded([a], with: nil)
        // 旋转改变视口尺寸时不能将过渡中的手势误作点击。
        view.touchesBegan([a], with: nil)
        view.bounds.size = CGSize(width: 200, height: 400)
        view.touchesEnded([a], with: nil)
        precondition(packets.count == 1)
        view.touchesBegan([a,b], with: nil)
        a.point.x = 99
        b.point.x = 101
        view.touchesMoved([a,b], with: nil)
        view.touchesEnded([a,b], with: nil)
        precondition(zoom == 1 && pan == .zero)
        a.point = CGPoint(x: 100, y: 10)
        view.touchesBegan([a], with: nil)
        view.touchesEnded([a], with: nil)
        precondition(packets.count == 1)
    }
}
@main struct Check {
    @MainActor static func main() async throws {
        Viewport().check()
        let channel = BoardInputChannel(), board = BoardControl(), room = Connection()
        let initialTarget = channel.scrollTarget()
        precondition(initialTarget.0 == 32768 && initialTarget.1 == 32768)
        func send(_ x: UInt16) {
            channel.send(RemotePacket.mouse(76,x,10), board: board, room: room) { fatalError() }
        }
        send(1)
        send(2)
        try await Task.sleep(nanoseconds: 4_800_000_000)
        precondition(board.sent.count == 1 && channel.status.contains("未收到"))
        send(3)
        try await Task.sleep(nanoseconds: 50_000_000)
        precondition(board.sent.count == 2 && board.sent.last?[2] == 3 && channel.status == "白板已确认")
        board.stalled?.resume(returning: "bad")
        try await Task.sleep(nanoseconds: 50_000_000)
        precondition(channel.status == "白板已确认")
        board.reply = "bad"
        send(4)
        try await Task.sleep(nanoseconds: 50_000_000)
        precondition(channel.status.contains("未收到"))
        let clickedTarget = channel.scrollTarget()
        precondition(clickedTarget.0 == 4 && clickedTarget.1 == 10)
        channel.updateViewport(CGRect(x: 0.5, y: 0.5, width: 0.5, height: 0.5))
        let pannedTarget = channel.scrollTarget()
        precondition(pannedTarget.0 == 49151 && pannedTarget.1 == 49151)
        channel.send(RemotePacket.drag(1000, 1000, 50000, 52000), board: board, room: room) { fatalError() }
        let draggedTarget = channel.scrollTarget()
        precondition(draggedTarget.0 == 50000 && draggedTarget.1 == 52000)
        channel.resetPointer()
        let resetTarget = channel.scrollTarget()
        precondition(resetTarget.0 == 32768 && resetTarget.1 == 32768)
    }
}
"""
with tempfile.TemporaryDirectory() as tmp:
    Path(tmp, 'Input.swift').write_text(swift)
    subprocess.run(['swiftc','-swift-version','5','-parse-as-library','Input.swift','-o','check'],cwd=tmp,check=True)
    subprocess.run(['./check'],cwd=tmp,check=True,timeout=15)
print("PASS: pinch, two-finger pan, single pointer mapping, cancellation, stalled worker, stale and invalid replies")
