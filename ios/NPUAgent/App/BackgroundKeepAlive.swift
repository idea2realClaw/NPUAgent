import AVFoundation
import UIKit

/// Keeps the NPUAgent process alive while it is in the background.
///
/// iOS normally suspends (and eventually jetsams) a background app. For an
/// on-device inference session that must survive leaving the foreground we
/// combine two mechanisms:
///   1. a `UIBackgroundTask` that is renewed in its expiration handler;
///   2. a wrapped, zero-volume silent audio loop with the `playback`
///      audio-session category, which keeps the process running while the
///      declared `audio` background mode is active.
///
/// This does not promise unlimited execution under extreme memory pressure,
/// but it prevents routine suspension and keeps the llama server + sockets up.
final class BackgroundKeepAlive {
    static let shared = BackgroundKeepAlive()

    private var backgroundTask: UIBackgroundTaskIdentifier = .invalid
    private var silencePlayer: AVAudioPlayer?

    private init() {}

    func start() {
        guard backgroundTask == .invalid else { return }
        backgroundTask = UIApplication.shared.beginBackgroundTask(withName: "NPUAgent.Inference") { [weak self] in
            self?.renew()
        }
        startSilenceLoop()
    }

    func stop() {
        endBackgroundTask()
        silencePlayer?.stop()
        silencePlayer = nil
    }

    // MARK: - private

    private func renew() {
        endBackgroundTask()
        // Re-arm only while still backgrounded; AppScene forwards phase changes.
        if UIApplication.shared.applicationState != .active {
            start()
        }
    }

    private func endBackgroundTask() {
        guard backgroundTask != .invalid else { return }
        UIApplication.shared.endBackgroundTask(backgroundTask)
        backgroundTask = .invalid
    }

    private func startSilenceLoop() {
        guard silencePlayer == nil else { return }
        let session = AVAudioSession.sharedInstance()
        try? session.setCategory(.playback, mode: .default, options: [.mixWithOthers])
        try? session.setActive(true)

        guard let player = try? AVAudioPlayer(data: Self.silentWav(), fileTypeHint: AVFileType.wav.rawValue) else {
            return
        }
        player.numberOfLoops = -1
        player.volume = 0
        player.prepareToPlay()
        player.play()
        silencePlayer = player
    }

    /// One second of 44.1 kHz mono 16-bit silence, built in memory.
    private static func silentWav() -> Data {
        let sampleRate: UInt32 = 44_100
        let frames: UInt32 = sampleRate
        let dataSize: UInt32 = frames * 2
        var data = Data()
        data.append(contentsOf: Array("RIFF".utf8))
        data.append(contentsOf: le(36 + dataSize))
        data.append(contentsOf: Array("WAVE".utf8))
        data.append(contentsOf: Array("fmt ".utf8))
        data.append(contentsOf: le(UInt32(16)))
        data.append(contentsOf: le(UInt16(1)))          // PCM
        data.append(contentsOf: le(UInt16(1)))          // mono
        data.append(contentsOf: le(sampleRate))
        data.append(contentsOf: le(sampleRate * 2))     // byte rate
        data.append(contentsOf: le(UInt16(2)))          // block align
        data.append(contentsOf: le(UInt16(16)))         // bits per sample
        data.append(contentsOf: Array("data".utf8))
        data.append(contentsOf: le(dataSize))
        data.append(contentsOf: [UInt8](repeating: 0, count: Int(dataSize)))
        return data
    }

    private static func le<T>(_ value: T) -> [UInt8] {
        withUnsafeBytes(of: value) { Array($0) }
    }
}
