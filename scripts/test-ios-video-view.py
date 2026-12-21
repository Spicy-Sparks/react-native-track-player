#!/usr/bin/env python3
"""Exercise the real video view's lifecycle with Swift doubles on macOS."""
from pathlib import Path
import subprocess
import tempfile

root = Path(__file__).resolve().parents[1]
source = (root / 'ios/RNTrackPlayer/Video/RNTrackPlayerVideoView.swift').read_text()
source = source.replace('import AVFoundation', '').replace('import React', '')
stubs = """
import Foundation
import CoreGraphics
class RCTBridge {}
enum Color { case black }
class UIView: NSObject {
    class var layerClass: AnyClass { NSObject.self }
    let layer: AnyObject = AVPlayerLayer()
    var window: NSObject?
    var backgroundColor: Color?
    init(frame: CGRect) {}
    required init?(coder: NSCoder) {}
    func layoutSubviews() {}
    func didMoveToWindow() {}
}
class AVPlayerLayer {
    enum Gravity { case resizeAspectFill, resize, resizeAspect }
    var videoGravity = Gravity.resize
    var player: NSObject? { didSet { writes += 1 } }
    var writes = 0
}
enum RNTrackPlayer { static var sharedAVPlayer: NSObject? }
extension Notification.Name {
    static let RNTPPlayerRecreated = Notification.Name("swap")
}
class UIApplication {
    enum State { case active, inactive, background }
    static let shared = UIApplication()
    var applicationState = State.active
    static let didEnterBackgroundNotification = Notification.Name("background")
    static let willEnterForegroundNotification = Notification.Name("foreground")
    static let willResignActiveNotification = Notification.Name("resign")
    static let didBecomeActiveNotification = Notification.Name("active")
}
"""
cases = """
func post(_ name: Notification.Name) {
    NotificationCenter.default.post(name: name, object: nil)
}
var failures = 0
func check(_ value: Bool, _ message: String) {
    if !value { print("FAIL:", message); failures += 1 }
}
func swap() {
    RNTrackPlayer.sharedAVPlayer = NSObject()
    post(.RNTPPlayerRecreated)
}
let view = RNTrackPlayerVideoView(frame: .zero)
let layer = view.layer as! AVPlayerLayer
view.window = NSObject()
swap()
view.didMoveToWindow()
check(layer.player === RNTrackPlayer.sharedAVPlayer, "initial attachment")
for _ in 0..<3 {
    UIApplication.shared.applicationState = .inactive
    post(UIApplication.willResignActiveNotification)
    check(layer.player == nil, "inactive view retained video")
    UIApplication.shared.applicationState = .background
    post(UIApplication.didEnterBackgroundNotification)
    swap()
    check(layer.player == nil, "player swap reattached locked video")
    view.didMoveToWindow()
    check(layer.player == nil, "window change reattached locked video")
    UIApplication.shared.applicationState = .inactive
    post(UIApplication.willEnterForegroundNotification)
    check(layer.player == nil, "wake without activation reattached video")
    UIApplication.shared.applicationState = .active
    post(UIApplication.didBecomeActiveNotification)
    check(layer.player === RNTrackPlayer.sharedAVPlayer, "foreground missed latest player")
    let before = layer.writes
    swap()
    check(layer.player === RNTrackPlayer.sharedAVPlayer && layer.writes == before + 1, "duplicate or missed swap")
}
view.window = nil
view.didMoveToWindow()
swap()
check(layer.player == nil && !RNTrackPlayerVideoView.anyShown, "detached view retained video")
RNTrackPlayer.sharedAVPlayer = nil
let late = RNTrackPlayerVideoView(frame: .zero)
late.window = NSObject()
late.didMoveToWindow()
swap()
check((late.layer as! AVPlayerLayer).player === RNTrackPlayer.sharedAVPlayer, "late player missed")
if failures > 0 { exit(1) }
print("PASS: inactive, locked swap, wake, reactivation, detached and late player")
"""
with tempfile.TemporaryDirectory() as tmp:
    path = Path(tmp) / 'main.swift'
    path.write_text(stubs + source + cases)
    subprocess.run(['swiftc', '-swift-version', '5', str(path), '-o', str(path.parent / 'test')], check=True)
    subprocess.run([str(path.parent / 'test')], check=True)
