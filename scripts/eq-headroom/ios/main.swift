// Regression probe for the equalizer headroom (ClickUp 124ckhdh3z0). Built by
// scripts/test-eq-headroom.sh against the real EqualizerAudioTap.swift on macOS.
//
// 1. Pumping: a steady 60 Hz "bass" plus a "vocal" (220 Hz harmonic stack) that is on for 1 s and
//    off for 1 s. With a boost, the safety limiter used to pull the bass down whenever the vocal
//    came in. Pumping = bass level with the vocal off minus with it on. A boost must not pump more
//    than the same mix with the equalizer off.
// 2. Switching: effects switched and moved mid-stream, three buffer sizes. No click (largest
//    second difference after an event no larger than the signal's own) and no sample above the
//    limiter's ceiling (the boosts no longer drive it).
// 3. Re-prepare: one tap prepared again (the next item, a crossfade tap reused) after its gains and
//    the sample rate changed while it was unprepared. Its headroom must follow, as on a fresh tap.
import Foundation
import AVFoundation

let sr = 44100.0
var failures = 0
func db(_ v: Double) -> Double { 20 * log10(max(v, 1e-12)) }
let desc = AudioStreamBasicDescription(mSampleRate: sr, mFormatID: kAudioFormatLinearPCM,
    mFormatFlags: kAudioFormatFlagIsFloat | kAudioFormatFlagIsNonInterleaved | kAudioFormatFlagIsPacked,
    mBytesPerPacket: 4, mFramesPerPacket: 1, mBytesPerFrame: 4, mChannelsPerFrame: 2, mBitsPerChannel: 32, mReserved: 0)

func render(setup: (EqualizerAudioTap) -> Void, events: [(Double, (EqualizerAudioTap) -> Void)],
            block: Int, seconds: Int, signal: (Int) -> Double) -> [Float] {
    let tap = EqualizerAudioTap()
    tap.isEnabled = false
    setup(tap)
    tap.initialize(); tap.prepare(description: desc)
    let total = Int(sr) * seconds
    var out = [Float](repeating: 0, count: total)
    let abl = AudioBufferList.allocate(maximumBuffers: 2)
    let l = UnsafeMutablePointer<Float>.allocate(capacity: block)
    let r = UnsafeMutablePointer<Float>.allocate(capacity: block)
    var i = 0; var pending = events
    while i < total {
        while let e = pending.first, Double(i) / sr >= e.0 { e.1(tap); pending.removeFirst() }
        let n = min(block, total - i)
        for k in 0..<n { let v = Float(signal(i + k)); l[k] = v; r[k] = v }
        abl[0] = AudioBuffer(mNumberChannels: 1, mDataByteSize: UInt32(n * 4), mData: UnsafeMutableRawPointer(l))
        abl[1] = AudioBuffer(mNumberChannels: 1, mDataByteSize: UInt32(n * 4), mData: UnsafeMutableRawPointer(r))
        tap.process(numberOfFrames: n, buffer: abl)
        for k in 0..<n { out[i + k] = l[k] }
        i += n
    }
    return out
}

func amp(_ x: [Float], _ start: Int, _ len: Int, _ f: Double) -> Double {
    let w = 2 * Double.pi * f / sr, c = 2 * cos(w)
    var s1 = 0.0, s2 = 0.0
    for i in start..<(start + len) { let s0 = Double(x[i]) + c * s1 - s2; s2 = s1; s1 = s0 }
    let re = s1 - s2 * cos(w), im = s2 * sin(w)
    return 2 * sqrt(re * re + im * im) / Double(len)
}

func pumping(bass: Double, vocal: Double, setup: (EqualizerAudioTap) -> Void) -> Double {
    let sec = Int(sr), fade = Int(sr * 0.02)
    let out = render(setup: setup, events: [], block: 1024, seconds: 8) { i in
        let t = Double(i) / sr, pos = i % (sec * 2)
        var g = 0.0
        if pos >= sec { let k = pos - sec, e = min(k, sec - 1 - k); g = e >= fade ? 1 : 0.5 - 0.5 * cos(Double.pi * Double(e) / Double(fade)) }
        let v = 0.5 * sin(2 * .pi * 220 * t) + 0.3 * sin(2 * .pi * 440 * t) + 0.15 * sin(2 * .pi * 660 * t) + 0.05 * sin(2 * .pi * 880 * t)
        return bass * sin(2 * .pi * 60 * t) + vocal * g * v
    }
    var on = 0.0, off = 0.0
    for s in 2..<8 {
        let a = amp(out, s * sec + Int(sr * 0.3), Int(sr * 0.4), 60)
        if s % 2 == 1 { on += a / 3 } else { off += a / 3 }
    }
    return db(off) - db(on)
}

for (label, bass, vocal) in [("mix peaking -2.5 dBFS", 0.40, 0.35), ("hot mix peaking -0.4 dBFS", 0.50, 0.45)] {
    let flat = pumping(bass: bass, vocal: vocal) { _ in }
    let cases: [(String, (EqualizerAudioTap) -> Void)] = [
        ("EQ 60 Hz +2 dB", { $0.isEnabled = true; $0.setGain(band: 0, gainDB: 2) }),
        ("EQ 60 Hz +3 dB", { $0.isEnabled = true; $0.setGain(band: 0, gainDB: 3) }),
        ("EQ Bass Booster preset", { $0.isEnabled = true; $0.applyPreset(.bass) }),
        ("bass boost, level 0", { $0.isBassBoostEnabled = true; $0.updateBassBoostLevel(0) }),
        ("bass boost, level 0.5", { $0.isBassBoostEnabled = true; $0.updateBassBoostLevel(0.5) }),
        ("loudness, level 0.5", { $0.isLoudnessEnabled = true; $0.updateLoudnessLevel(0.5) }),
    ]
    for (name, setup) in cases {
        let p = pumping(bass: bass, vocal: vocal, setup: setup)
        let ok = p <= max(flat, 0) + 0.05
        if !ok { failures += 1 }
        print(String(format: "%@ pumping %-24@ %5.2f dB (EQ off: %5.2f dB) [%@]", ok ? "PASS" : "FAIL", "\(label), \(name):" as NSString, p, flat, label as NSString))
    }
}

let own = 0.25 * pow(2 * Double.pi * 1000 / sr, 2) + 0.35 * pow(2 * Double.pi * 60 / sr, 2)
let switches: [(String, (EqualizerAudioTap) -> Void, [(Double, (EqualizerAudioTap) -> Void)])] = [
    ("bass boost on/off/on", { $0.updateBassBoostLevel(0.3) },
     [(1, { $0.isBassBoostEnabled = true }), (2, { $0.isBassBoostEnabled = false }), (3, { $0.isBassBoostEnabled = true })]),
    ("EQ preset none/Bass Booster/flat/Bass Booster", { _ in },
     [(1, { $0.isEnabled = true; $0.applyPreset(.bass) }), (2, { $0.applyPreset(.flat) }), (3, { $0.applyPreset(.bass) })]),
    ("EQ 60 Hz 0/+6/+2/+12 dB", { $0.isEnabled = true; $0.setGain(band: 4, gainDB: -1) },
     [(1, { $0.setGain(band: 0, gainDB: 6) }), (2, { $0.setGain(band: 0, gainDB: 2) }), (3, { $0.setGain(band: 0, gainDB: 12) })]),
    ("loudness on/level/off", { $0.updateLoudnessLevel(0.2) },
     [(1, { $0.isLoudnessEnabled = true }), (2, { $0.updateLoudnessLevel(0.9) }), (3, { $0.isLoudnessEnabled = false })]),
]
for block in [64, 512, 4096] {
    for (name, setup, events) in switches {
        let out = render(setup: setup, events: events, block: block, seconds: 4) { i in
            let t = Double(i) / sr
            return 0.35 * sin(2 * .pi * 60 * t) + 0.25 * sin(2 * .pi * 1000 * t)
        }
        var worst = 0.0
        for e in events {
            let s = Int(e.0 * sr)
            for j in s..<(s + Int(sr * 0.1)) { worst = max(worst, abs(Double(out[j]) - 2 * Double(out[j - 1]) + Double(out[j - 2]))) }
        }
        let overMs = Double(out.filter { abs($0) > 0.794 }.count) * 1000 / sr
        let ok = worst <= own * 1.05 && overMs == 0
        if !ok { failures += 1 }
        print(String(format: "%@ switching %-46@ block %4d: largest 2nd difference %.5f (signal's own %.5f), above the limiter ceiling %.1f ms",
            ok ? "PASS" : "FAIL", name as NSString, block, worst, own, overMs))
    }
}
func steady60(_ tap: EqualizerAudioTap, rate: Double) -> Double {
    var d = desc; d.mSampleRate = rate
    tap.prepare(description: d)
    let block = 1024, total = Int(rate) * 2
    var out = [Float](repeating: 0, count: total)
    let abl = AudioBufferList.allocate(maximumBuffers: 2)
    let l = UnsafeMutablePointer<Float>.allocate(capacity: block)
    let r = UnsafeMutablePointer<Float>.allocate(capacity: block)
    var i = 0
    while i < total {
        let n = min(block, total - i)
        for k in 0..<n { let v = Float(0.5 * sin(2 * .pi * 60 * Double(i + k) / rate)); l[k] = v; r[k] = v }
        abl[0] = AudioBuffer(mNumberChannels: 1, mDataByteSize: UInt32(n * 4), mData: UnsafeMutableRawPointer(l))
        abl[1] = AudioBuffer(mNumberChannels: 1, mDataByteSize: UInt32(n * 4), mData: UnsafeMutableRawPointer(r))
        tap.process(numberOfFrames: n, buffer: abl)
        for k in 0..<n { out[i + k] = l[k] }
        i += n
    }
    tap.unprepare()
    let len = Int(rate) / 2, start = total - len, w = 2 * Double.pi * 60 / rate, c = 2 * cos(w)
    var s1 = 0.0, s2 = 0.0
    for j in start..<total { let s0 = Double(out[j]) + c * s1 - s2; s2 = s1; s1 = s0 }
    let re = s1 - s2 * cos(w), im = s2 * sin(w)
    return 2 * sqrt(re * re + im * im) / Double(len)
}
let reused = EqualizerAudioTap(); reused.isEnabled = true; reused.setGain(band: 0, gainDB: 2); reused.initialize()
_ = steady60(reused, rate: 44100)
reused.setGain(band: 0, gainDB: 12)
let reusedLevel = steady60(reused, rate: 48000)
let fresh = EqualizerAudioTap(); fresh.isEnabled = true; fresh.setGain(band: 0, gainDB: 12); fresh.initialize()
let freshLevel = steady60(fresh, rate: 48000)
let reprepareOK = abs(db(reusedLevel) - db(freshLevel)) <= 0.1
if !reprepareOK { failures += 1 }
print(String(format: "%@ re-prepare 60 Hz +2 dB at 44.1 kHz, then +12 dB at 48 kHz: %.2f dBFS (fresh tap: %.2f dBFS)",
    reprepareOK ? "PASS" : "FAIL", db(reusedLevel), db(freshLevel)))

print(failures == 0 ? "iOS equalizer headroom: all checks passed" : "iOS equalizer headroom: \(failures) check(s) failed")
exit(failures == 0 ? 0 : 1)
