import Foundation
import AVFoundation

final class IOSAudioEngine {
    private let engine = AVAudioEngine()
    private let player = AVAudioPlayerNode()
    private let outFormat = AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: 24000, channels: 1, interleaved: false)!
    var micMuted = false
    var speakerMuted = false
    private var lastPlayed = Date.distantPast
    var onMicPcm16k: ((Data) -> Void)?
    private var running = false

    func start(keepAliveBackground: Bool) {
        guard !running else { return }
        let session = AVAudioSession.sharedInstance()
        try? session.setCategory(.playAndRecord, mode: .voiceChat, options: keepAliveBackground ? [.defaultToSpeaker, .allowBluetooth, .mixWithOthers] : [.defaultToSpeaker, .allowBluetooth])
        try? session.setActive(true)
        running = true

        let input = engine.inputNode
        let inFmt = input.outputFormat(forBus: 0)
        let targetFmt = AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: 16000, channels: 1, interleaved: true)!
        let converter = AVAudioConverter(from: inFmt, to: targetFmt)

        engine.attach(player)
        engine.connect(player, to: engine.mainMixerNode, format: outFormat)

        input.installTap(onBus: 0, bufferSize: 1024, format: inFmt) { [weak self] buf, _ in
            guard let self = self, !self.micMuted else { return }
            let echoGuard = !self.speakerMuted && Date().timeIntervalSince(self.lastPlayed) < 0.42
            guard !echoGuard, let converter = converter else { return }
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
                self.onMicPcm16k?(Data(bytes: ch[0], count: Int(outBuf.frameLength) * 2))
            }
        }
        try? engine.start()
        player.play()
    }

    func playPcm24k(_ data: Data) {
        guard running, !speakerMuted, data.count >= 2 else { return }
        lastPlayed = Date()
        let frames = AVAudioFrameCount(data.count / 2)
        guard let buf = AVAudioPCMBuffer(pcmFormat: outFormat, frameCapacity: frames),
              let dst = buf.int16ChannelData else { return }
        buf.frameLength = frames
        data.withUnsafeBytes { raw in
            if let base = raw.baseAddress { memcpy(dst[0], base, Int(frames) * 2) }
        }
        player.scheduleBuffer(buf, completionHandler: nil)
    }

    func flushSpeaker() { player.stop(); if running { player.play() } }

    func stop() {
        running = false
        engine.inputNode.removeTap(onBus: 0)
        player.stop()
        engine.stop()
    }
}
