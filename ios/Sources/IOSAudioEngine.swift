import Foundation
import AVFoundation

/// Studio-grade iOS full-duplex audio engine (v5.1.0):
/// - Hardware VoiceProcessing AEC (enable on iOS inputNode!) + .voiceChat session
/// - Exact playout-end tracking (prevents queued AVAudioPlayerNode echo bleed!)
/// - Envelope-adaptive echo gate + strict echo lock
final class IOSAudioEngine {
    private let engine = AVAudioEngine()
    private let player = AVAudioPlayerNode()
    private let outFormat = AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: 24000, channels: 1, interleaved: false)!
    var micMuted = false
    var speakerMuted = false
    var strictEchoCancel = true
    private var estimatedPlayoutEnd = Date.distantPast
    private var lastPlayoutActive = Date.distantPast
    private var recentSpkRms: Float = 0
    private var bargeFrames = 0
    var onMicPcm16k: ((Data) -> Void)?
    private var running = false

    private func isEchoGuardedNow() -> Bool {
        guard !speakerMuted else { return false }
        let now = Date()
        if now < estimatedPlayoutEnd {
            lastPlayoutActive = estimatedPlayoutEnd
            return true
        }
        let tail = strictEchoCancel ? 0.65 : 0.42
        return now.timeIntervalSince(lastPlayoutActive) < tail
    }

    func start(keepAliveBackground: Bool) {
        guard !running else { return }
        estimatedPlayoutEnd = .distantPast
        lastPlayoutActive = .distantPast
        recentSpkRms = 0
        bargeFrames = 0
        let session = AVAudioSession.sharedInstance()
        try? session.setCategory(.playAndRecord, mode: .voiceChat, options: keepAliveBackground ? [.defaultToSpeaker, .allowBluetooth, .mixWithOthers] : [.defaultToSpeaker, .allowBluetooth])
        try? session.setActive(true)
        running = true

        let input = engine.inputNode
        try? input.setVoiceProcessingEnabled(true)
        let inFmt = input.outputFormat(forBus: 0)
        let targetFmt = AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: 16000, channels: 1, interleaved: true)!
        let converter = AVAudioConverter(from: inFmt, to: targetFmt)

        engine.attach(player)
        engine.connect(player, to: engine.mainMixerNode, format: outFormat)

        input.installTap(onBus: 0, bufferSize: 1024, format: inFmt) { [weak self] buf, _ in
            guard let self = self, !self.micMuted, let converter = converter else { return }
            let ratio = 16000.0 / max(1.0, inFmt.sampleRate)
            let cap = AVAudioFrameCount(max(128, Int(Double(buf.frameLength) * ratio) + 64))
            guard let outBuf = AVAudioPCMBuffer(pcmFormat: targetFmt, frameCapacity: cap) else { return }
            var err: NSError?
            var consumed = false
            converter.convert(to: outBuf, error: &err) { _, status in
                if consumed { status.pointee = .noDataNow; return nil }
                consumed = true; status.pointee = .haveData; return buf
            }
            if let ch = outBuf.int16ChannelData {
                let count = Int(outBuf.frameLength)
                var sum: Double = 0
                for i in 0..<count { let s = Double(ch[0][i]); sum += s * s }
                let rms = Float(sqrt(sum / Double(max(1, count))) / 32768.0)

                if self.isEchoGuardedNow() {
                    if !self.strictEchoCancel && rms >= max(0.12, self.recentSpkRms * 0.8) {
                        self.bargeFrames += 1
                        if self.bargeFrames < 3 { return }
                    } else {
                        self.bargeFrames = 0
                        return
                    }
                } else {
                    self.bargeFrames = 0
                    self.recentSpkRms *= 0.75
                    if rms < 0.004 { return }
                }
                self.onMicPcm16k?(Data(bytes: ch[0], count: count * 2))
            }
        }
        try? engine.start()
        player.play()
    }

    func playPcm24k(_ data: Data) {
        guard running, !speakerMuted, data.count >= 2 else { return }
        let frames = AVAudioFrameCount(data.count / 2)
        let now = Date()
        estimatedPlayoutEnd = max(now, estimatedPlayoutEnd).addingTimeInterval(Double(frames) / 24000.0)
        lastPlayoutActive = estimatedPlayoutEnd

        guard let buf = AVAudioPCMBuffer(pcmFormat: outFormat, frameCapacity: frames),
              let dst = buf.int16ChannelData else { return }
        buf.frameLength = frames
        data.withUnsafeBytes { raw in
            if let base = raw.baseAddress { memcpy(dst[0], base, Int(frames) * 2) }
        }
        var sum: Double = 0
        for i in 0..<Int(frames) { let s = Double(dst[0][i]); sum += s * s }
        let rms = Float(sqrt(sum / Double(max(1, Int(frames)))) / 32768.0)
        recentSpkRms = max(rms, recentSpkRms * 0.85)
        player.scheduleBuffer(buf, completionHandler: nil)
    }

    func flushSpeaker() {
        player.stop()
        estimatedPlayoutEnd = .distantPast
        recentSpkRms = 0
        bargeFrames = 0
        if running { player.play() }
    }

    func stop() {
        running = false
        estimatedPlayoutEnd = .distantPast
        engine.inputNode.removeTap(onBus: 0)
        player.stop()
        engine.stop()
    }
}
