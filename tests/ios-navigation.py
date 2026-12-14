"""编译实际路由、文件草稿和滑动判断。模拟信令与文件访问许可，不连接真实教室。"""
from pathlib import Path
import subprocess
import tempfile

root = Path(__file__).resolve().parents[1]/'iOS/ClassBoard/Sources'
def extract(name,start,stop):
    source=(root/name).read_text()
    a=source.index(start)
    return source[a:source.index(stop,a)]+'\n'

swift = '''
import Foundation
func boardString(_ text: String) -> String { text }
struct Connection { let base = URL(string: "https://example.invalid")! }
struct NativeSignal: Encodable { let type: String }
struct BoardError: LocalizedError {
    var message: String
    init(_ message: String) { self.message = message }
}
extension URL {
    func startAccessingSecurityScopedResource() -> Bool { false }
    func stopAccessingSecurityScopedResource() {}
}
@propertyWrapper struct State<T> { var wrappedValue: T }
''' + extract('BoardAppearance.swift','enum BoardNavigation','extension View {') + extract(
    'LiveCall.swift','enum VideoRoute','@MainActor final class NativeCall') + '''
@MainActor final class Session {
    var ready=true, videoSession=true, switchingRoute=false, rtcConnected=false, videoUnavailable=false
    var videoSessionID: String? = "one"
    var videoRoute = VideoRoute.automatic
    var status="", routeFailure: String?, frame: Data?
    var rtcTask: Task<Void,Never>?, callTask: Task<Void,Never>?
    var log=[String]()
    func closeRTC() { log.append("close"); rtcConnected=false }
    func request(_ r:Connection,_ a:String,id:String,body:Data) async throws -> Data? {
        precondition(a=="signal" && id=="one" && String(decoding:body,as:UTF8.self).contains("fallback"))
        log.append("fallback")
        return nil
    }
    func upgrade(_ r:Connection,id:String,video:Bool) async { log.append("offer");rtcConnected=true }
''' + extract('LiveCall.swift','    func changeRoute(', '    func stop() { callTask') + '''
}
''' + extract('MediaPanel.swift','enum ClassroomFileSize','struct ClassroomAlbumFile') + '''
final class Review {
    var upload: Int?, note = ""
    enum Tone { case error }
    var tone = Tone.error
    var room=Connection()
''' + extract('MediaPanel.swift','    private enum Source { case files','    private func confirmation') + '''
    func check(_ url: URL) {
        for source in [Source.files, .shared, .album] {
            review(url, source:source)
            precondition(draft?.size == 3 && draft?.roomURL == room.base && upload == nil)
            discardAlbum(url, source:source)
            draft=nil
            precondition(FileManager.default.fileExists(atPath:url.path) == (source != .album))
        }
    }
}
@main struct Check {
    @MainActor static func main() async throws {
        let n=BoardNavigation.self
        precondition(n.back(start:12,dx:110,dy:8))
        precondition(!n.back(start:90,dx:110,dy:8) && !n.back(start:12,dx:70,dy:85))
        precondition(n.destination(0,dx:90,dy:0)==0 && n.destination(3,dx:-90,dy:1)==3)
        precondition(n.destination(1,dx:-70,dy:1)==2 && n.destination(1,dx:60,dy:4)==0)
        precondition(n.destination(1,dx:60,dy:85)==1)
        for r in VideoRoute.allCases {
            precondition(r.resolved(video:false) == .automatic && r.resolved(video:true) == r)
            precondition(r.usesHTTPS == (r != .webRTC) && r.negotiatesRTC == (r != .https))
        }
        let s=Session(), room=Connection()
        s.changeRoute(.https,room:room)
        await s.rtcTask?.value
        precondition(s.log == ["close","fallback"] && !s.switchingRoute)
        s.changeRoute(.webRTC,room:room)
        await s.rtcTask?.value
        precondition(s.log.last=="offer" && s.rtcConnected)
        s.changeRoute(.automatic,room:room)
        precondition(s.log.count==4 && s.rtcConnected && s.videoRoute == .automatic)
        s.ready=false
        s.changeRoute(.https,room:room)
        precondition(s.videoRoute == .automatic)
        let file=URL(fileURLWithPath:"album/test.bin")
        try FileManager.default.createDirectory(at:file.deletingLastPathComponent(),withIntermediateDirectories:true)
        try Data([1,2,3]).write(to:file)
        Review().check(file)
    }
}
'''
with tempfile.TemporaryDirectory() as tmp:
    Path(tmp,'Navigation.swift').write_text(swift)
    subprocess.run(['swiftc','-swift-version','5','-parse-as-library','Navigation.swift','-o','check'],cwd=tmp,check=True)
    subprocess.run(['./check'],cwd=tmp,check=True,timeout=10)
print("PASS: video route policy, live switch, swipe boundaries, file review and cancellation")
