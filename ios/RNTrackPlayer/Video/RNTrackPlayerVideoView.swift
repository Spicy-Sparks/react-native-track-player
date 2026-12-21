import AVFoundation
import Foundation
import React

@objc(RNTrackPlayerVideoView)
class RNTrackPlayerVideoView: UIView {
    override class var layerClass: AnyClass { AVPlayerLayer.self }

    private var playerLayer: AVPlayerLayer {
        return self.layer as! AVPlayerLayer
    }

    weak var bridge: RCTBridge?

    // Views on screen. While none is, the player holds HLS video to the 240p
    // rung (AudioPlayer.videoOnScreen). On screen means in a window with the app
    // active: the apps unmount this view in audio mode. One kept
    // mounted but hidden (opacity 0, a hidden ancestor) would count as shown and
    // keep the hold lifted.
    private static var shown = Set<ObjectIdentifier>()
    static var anyShown: Bool { !shown.isEmpty }

    private var active = UIApplication.shared.applicationState == .active
    private var resizeMode: String = "contain" {
        didSet { updateResizeMode() }
    }

    override init(frame: CGRect) {
        super.init(frame: frame)
        configure()
    }

    required init?(coder: NSCoder) {
        super.init(coder: coder)
        configure()
    }

    private func configure() {
        backgroundColor = .black
        updateResizeMode()
        // Observe once, even when the first player arrives after the view.
        let center = NotificationCenter.default
        for name in [UIApplication.willResignActiveNotification, UIApplication.didEnterBackgroundNotification] {
            center.addObserver(self, selector: #selector(deactivate), name: name, object: nil)
        }
        center.addObserver(self, selector: #selector(activate),
                           name: UIApplication.didBecomeActiveNotification, object: nil)
        center.addObserver(self, selector: #selector(onPlayerRecreated),
                           name: .RNTPPlayerRecreated, object: nil)
    }

    deinit {
        if RNTrackPlayerVideoView.shown.remove(ObjectIdentifier(self)) != nil {
            NotificationCenter.default.post(name: .RNTPVideoOnScreenChanged, object: nil)
        }
    }

    override func didMoveToWindow() {
        super.didMoveToWindow()
        updateSurface()
    }

    // A crossfade can replace the player while the phone is locked. Waking
    // the lock screen alone must not reconnect the video output.
    private func updateSurface() {
        let onScreen = window != nil && active
        let target = onScreen ? RNTrackPlayer.sharedAVPlayer : nil
        if playerLayer.player !== target {
            playerLayer.player = target
        }
        let id = ObjectIdentifier(self)
        if onScreen == RNTrackPlayerVideoView.shown.contains(id) { return }
        if onScreen {
            RNTrackPlayerVideoView.shown.insert(id)
        } else {
            RNTrackPlayerVideoView.shown.remove(id)
        }
        NotificationCenter.default.post(name: .RNTPVideoOnScreenChanged, object: nil)
    }

    @objc private func onPlayerRecreated() {
        if Thread.isMainThread {
            updateSurface()
        } else {
            DispatchQueue.main.async { [weak self] in self?.updateSurface() }
        }
    }

    @objc private func deactivate() {
        active = false
        updateSurface()
    }

    @objc private func activate() {
        active = true
        updateSurface()
    }

    private func updateResizeMode() {
        switch resizeMode {
        case "cover": playerLayer.videoGravity = .resizeAspectFill
        case "stretch": playerLayer.videoGravity = .resize
        case "none": playerLayer.videoGravity = .resizeAspect
        default: playerLayer.videoGravity = .resizeAspect // contain
        }
    }

    @objc func setResizeMode(_ mode: NSString) {
        resizeMode = mode as String
    }
}

extension Notification.Name {
    static let RNTPVideoOnScreenChanged = Notification.Name("RNTPVideoOnScreenChanged")
}
