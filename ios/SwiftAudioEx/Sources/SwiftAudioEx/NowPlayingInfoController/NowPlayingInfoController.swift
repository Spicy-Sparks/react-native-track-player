//
//  MediaInfoController.swift
//  SwiftAudio
//
//  Created by Jørgen Henrichsen on 15/03/2018.
//

import Foundation
import MediaPlayer

public class NowPlayingInfoController: NowPlayingInfoControllerProtocol {
    private var infoQueue: DispatchQueueType = DispatchQueue(
        label: "NowPlayingInfoController.infoQueue",
        attributes: .concurrent
    )

    private(set) var infoCenter: NowPlayingInfoCenter
    private(set) var info: [String: Any] = [:]
    private var sessionInfoCenter: MPNowPlayingInfoCenter?
    private var sessionIsActive = false
    
    public required init() {
        infoCenter = MPNowPlayingInfoCenter.default()
    }

    /// Used for testing purposes.
    public required init(dispatchQueue: DispatchQueueType, infoCenter: NowPlayingInfoCenter) {
        infoQueue = dispatchQueue
        self.infoCenter = infoCenter
    }
    
    public required init(infoCenter: NowPlayingInfoCenter = MPNowPlayingInfoCenter.default()) {
        self.infoCenter = infoCenter
    }
    
    public func set(keyValues: [NowPlayingInfoKeyValue]) {
        infoQueue.async(flags: .barrier) { [weak self] in
            guard let self = self else { return }
            keyValues.forEach {
                (keyValue) in self.info[keyValue.getKey()] = keyValue.getValue()
            }
            self.update()
        }
    }

    public func setWithoutUpdate(keyValues: [NowPlayingInfoKeyValue]) {
        infoQueue.async(flags: .barrier) { [weak self] in
            guard let self = self else { return }
            keyValues.forEach {
                (keyValue) in self.info[keyValue.getKey()] = keyValue.getValue()
            }
        }
    }
    
    public func set(keyValue: NowPlayingInfoKeyValue) {
        infoQueue.async(flags: .barrier) { [weak self] in
            guard let self = self else { return }
            self.info[keyValue.getKey()] = keyValue.getValue()
            self.update()
        }
    }
   
    // A candidate session needs the current metadata before MediaPlayer can
    // activate it. Keep publishing to the fallback until activation succeeds.
    func setSessionInfoCenter(
        _ center: MPNowPlayingInfoCenter?,
        isActive: Bool = false,
        completion: (() -> Void)? = nil
    ) {
        infoQueue.async(flags: .barrier) { [weak self] in
            guard let self = self else { return }
            let previous = self.sessionInfoCenter
            self.sessionInfoCenter = center
            self.sessionIsActive = center != nil && isActive
            self.publish(self.info.isEmpty ? nil : self.info)
            if previous !== center {
                previous?.nowPlayingInfo = nil
            }
            if let completion = completion {
                DispatchQueue.main.async(execute: completion)
            }
        }
    }

    private func publish(_ metadata: [String: Any]?) {
        if !sessionIsActive {
            infoCenter.nowPlayingInfo = metadata
        }
        sessionInfoCenter?.nowPlayingInfo = metadata
    }

    private func update() {
        publish(info)
    }
    
    public func clear() {
        infoQueue.async(flags: .barrier) { [weak self] in
            guard let self = self else { return }
            self.info = [:]
            self.publish(nil)
        }
    }
    
}
