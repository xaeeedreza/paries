import Foundation
import AVFoundation
import AppKit

final class MacCameraStreamer: NSObject, AVCaptureVideoDataOutputSampleBufferDelegate {
    private let session = AVCaptureSession()
    private let queue = DispatchQueue(label: "com.paries.mac.camera")
    private var lastSent = Date.distantPast
    var onJpeg: ((Data) -> Void)?
    var running = false

    func start() {
        guard !running else { return }
        session.beginConfiguration()
        session.sessionPreset = .medium
        guard let dev = AVCaptureDevice.default(for: .video),
              let input = try? AVCaptureDeviceInput(device: dev),
              session.canAddInput(input) else { session.commitConfiguration(); return }
        session.addInput(input)
        let out = AVCaptureVideoDataOutput()
        out.videoSettings = [kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA]
        out.setSampleBufferDelegate(self, queue: queue)
        if session.canAddOutput(out) { session.addOutput(out) }
        session.commitConfiguration()
        running = true
        queue.async { [weak self] in self?.session.startRunning() }
    }

    func stop() {
        running = false
        queue.async { [weak self] in
            self?.session.stopRunning()
            self?.session.inputs.forEach { self?.session.removeInput($0) }
            self?.session.outputs.forEach { self?.session.removeOutput($0) }
        }
    }

    func captureOutput(_ output: AVCaptureOutput, didOutput sampleBuffer: CMSampleBuffer, from connection: AVCaptureConnection) {
        guard running, Date().timeIntervalSince(lastSent) >= 1.0,
              let pb = CMSampleBufferGetImageBuffer(sampleBuffer) else { return }
        lastSent = Date()
        let ci = CIImage(cvPixelBuffer: pb)
        let rep = NSBitmapImageRep(ciImage: ci)
        if let jpg = rep.representation(using: .jpeg, properties: [.compressionFactor: 0.65]) {
            onJpeg?(jpg)
        }
    }
}

enum MacMediaAI {
    static func testGeminiKey(_ raw: String) async -> (Bool, String) {
        let key = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard key.count >= 12, key.rangeOfCharacter(from: .whitespacesAndNewlines) == nil else {
            return (false, "فرمت کلید نامعتبر است (AIza... یا AQ....)")
        }
        var req = URLRequest(url: URL(string: "https://generativelanguage.googleapis.com/v1beta/models?pageSize=100")!)
        req.setValue(key, forHTTPHeaderField: "x-goog-api-key")
        req.timeoutInterval = 12
        do {
            let (data, resp) = try await URLSession.shared.data(for: req)
            let code = (resp as? HTTPURLResponse)?.statusCode ?? 0
            let body = String(data: data, encoding: .utf8) ?? ""
            guard (200...299).contains(code) else { return (false, "HTTP \(code): \(diagnose(code, body))") }
            let hasLive = body.localizedCaseInsensitiveContains("gemini-4-live")
            let count = ((try? JSONSerialization.jsonObject(with: data) as? [String: Any])?["models"] as? [[String: Any]])?.count ?? 0
            return (true, "متصل · \(count) مدل · Gemini 4 Live: \(hasLive ? "✓" : "✗")")
        } catch { return (false, "خطای شبکه: \(error.localizedDescription)") }
    }

    static func testOpenAIKey(_ raw: String) async -> (Bool, String) {
        let key = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard key.count >= 15 else { return (false, "فرمت کلید OpenAI نامعتبر است (sk-...)") }
        var req = URLRequest(url: URL(string: "https://api.openai.com/v1/models")!)
        req.setValue("Bearer \(key)", forHTTPHeaderField: "Authorization")
        req.timeoutInterval = 12
        do {
            let (data, resp) = try await URLSession.shared.data(for: req)
            let code = (resp as? HTTPURLResponse)?.statusCode ?? 0
            guard (200...299).contains(code) else { return (false, "OpenAI HTTP \(code)") }
            let count = ((try? JSONSerialization.jsonObject(with: data) as? [String: Any])?["data"] as? [[String: Any]])?.count ?? 0
            return (true, "ChatGPT متصل · \(count) مدل ✓")
        } catch { return (false, "خطای OpenAI: \(error.localizedDescription)") }
    }

    static func diagnose(_ code: Int?, _ raw: String) -> String {
        let l = raw.lowercased()
        if l.contains("user location is not supported") { return "محدودیت موقعیت جغرافیایی — VPN را روی آمریکا/اروپا بگذارید." }
        if l.contains("api key not valid") || l.contains("api_key_invalid") { return "کلید نامعتبر است (AIza... یا AQ....)." }
        if code == 403 { return "دسترسی محدود یا Generative Language API غیرفعال است." }
        if code == 429 { return "سقف سهمیه پر شده است." }
        return String(raw.prefix(140))
    }

    static func testClaudeKey(_ raw: String, model: String = "claude-sonnet-4-5") async -> (Bool, String) {
        let key = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        let relay = KeychainVault.loadRelayUrl().trimmingCharacters(in: .whitespacesAndNewlines)
        let useRelay = KeychainVault.useRelay() && !relay.isEmpty
        guard useRelay || key.count >= 15 else { return (false, "فرمت کلید Claude نامعتبر است (sk-ant-...)") }
        let urlStr = useRelay ? "\(relay)/claude/v1/messages" : "https://api.anthropic.com/v1/messages"
        var req = URLRequest(url: URL(string: urlStr)!)
        req.httpMethod = "POST"
        req.setValue("2023-06-01", forHTTPHeaderField: "anthropic-version")
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        if useRelay { req.setValue(KeychainVault.loadRelayToken(), forHTTPHeaderField: "X-Paries-Token") }
        if !key.isEmpty { req.setValue(key, forHTTPHeaderField: "x-api-key") }
        req.httpBody = try? JSONSerialization.data(withJSONObject: ["model": model, "max_tokens": 16, "messages": [["role": "user", "content": "OK"]]])
        do {
            let (_, resp) = try await URLSession.shared.data(for: req)
            let code = (resp as? HTTPURLResponse)?.statusCode ?? 0
            return (200...299).contains(code) ? (true, "Claude متصل شد · \(model) ✓") : (false, "Claude HTTP \(code)")
        } catch { return (false, "خطای Claude: \(error.localizedDescription)") }
    }

    static func analyze(prompt: String, fileURL: URL?, provider: String) async -> (Bool, String) {
        let gemKey = KeychainVault.load()
        let oaiKey = KeychainVault.loadOpenAI()
        let claudeKey = KeychainVault.loadClaude()
        let relay = KeychainVault.loadRelayUrl().trimmingCharacters(in: .whitespacesAndNewlines)
        let useRelay = KeychainVault.useRelay() && !relay.isEmpty
        if provider == "claude" && (!claudeKey.isEmpty || useRelay) {
            let urlStr = useRelay ? "\(relay)/claude/v1/messages" : "https://api.anthropic.com/v1/messages"
            var req = URLRequest(url: URL(string: urlStr)!)
            req.httpMethod = "POST"
            req.setValue("2023-06-01", forHTTPHeaderField: "anthropic-version")
            req.setValue("application/json", forHTTPHeaderField: "Content-Type")
            if useRelay { req.setValue(KeychainVault.loadRelayToken(), forHTTPHeaderField: "X-Paries-Token") }
            if !claudeKey.isEmpty { req.setValue(claudeKey, forHTTPHeaderField: "x-api-key") }
            req.httpBody = try? JSONSerialization.data(withJSONObject: ["model": "claude-sonnet-4-5", "max_tokens": 4096, "messages": [["role": "user", "content": prompt]]])
            do {
                let (rd, rs) = try await URLSession.shared.data(for: req)
                let code = (rs as? HTTPURLResponse)?.statusCode ?? 0
                guard (200...299).contains(code) else { return (false, "Claude HTTP \(code)") }
                let arr = (try? JSONSerialization.jsonObject(with: rd) as? [String: Any])?["content"] as? [[String: Any]] ?? []
                let txt = arr.compactMap { ($0["type"] as? String) == "text" ? ($0["text"] as? String) : nil }.joined(separator: "\n")
                return (true, "[Claude]\n\(txt)")
            } catch { return (false, error.localizedDescription) }
        }
        let data = fileURL.flatMap { try? Data(contentsOf: $0) }
        let ext = fileURL?.pathExtension.lowercased() ?? ""
        let isText = ["txt", "md", "py", "swift", "kt", "cs", "js", "ts", "json", "html", "css", "xml"].contains(ext)
        let mime: String = {
            switch ext {
            case "png": return "image/png"
            case "jpg", "jpeg": return "image/jpeg"
            case "mp4": return "video/mp4"
            case "mov": return "video/quicktime"
            case "mp3": return "audio/mpeg"
            case "wav": return "audio/wav"
            case "pdf": return "application/pdf"
            default: return "text/plain"
            }
        }()

        let useOai = (provider == "openai" && !oaiKey.isEmpty) || (provider == "auto" && gemKey.isEmpty && !oaiKey.isEmpty)
        if useOai {
            var content: [[String: Any]] = [["type": "text", "text": isText ? "\(String(data: data ?? Data(), encoding: .utf8)?.prefix(20000) ?? "")\n\n\(prompt)" : prompt]]
            if let d = data, mime.hasPrefix("image/") {
                content.append(["type": "image_url", "image_url": ["url": "data:\(mime);base64,\(d.base64EncodedString())"]])
            }
            let body: [String: Any] = ["model": "gpt-4o-mini", "messages": [["role": "user", "content": content]]]
            var req = URLRequest(url: URL(string: "https://api.openai.com/v1/chat/completions")!)
            req.httpMethod = "POST"
            req.setValue("Bearer \(oaiKey)", forHTTPHeaderField: "Authorization")
            req.setValue("application/json", forHTTPHeaderField: "Content-Type")
            req.httpBody = try? JSONSerialization.data(withJSONObject: body)
            do {
                let (rd, rs) = try await URLSession.shared.data(for: req)
                let code = (rs as? HTTPURLResponse)?.statusCode ?? 0
                guard (200...299).contains(code) else { return (false, "OpenAI HTTP \(code)") }
                let msg = (((try? JSONSerialization.jsonObject(with: rd) as? [String: Any])?["choices"] as? [[String: Any]])?.first?["message"] as? [String: Any])?["content"] as? String ?? ""
                return (true, "[ChatGPT]\n\(msg)")
            } catch { return (false, error.localizedDescription) }
        }
        guard !gemKey.isEmpty else { return (false, "کلید Gemini یا OpenAI وارد نشده است.") }
        var parts: [[String: Any]] = []
        if let d = data {
            if isText { parts.append(["text": String(data: d.prefix(28000), encoding: .utf8) ?? ""]) }
            else { parts.append(["inlineData": ["mimeType": mime, "data": d.base64EncodedString()]]) }
        }
        parts.append(["text": prompt.isEmpty ? "این فایل را دقیق فارسی تحلیل کن." : prompt])
        let body: [String: Any] = ["contents": [["parts": parts]]]
        var req = URLRequest(url: URL(string: "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash:generateContent")!)
        req.httpMethod = "POST"
        req.setValue(gemKey, forHTTPHeaderField: "x-goog-api-key")
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.httpBody = try? JSONSerialization.data(withJSONObject: body)
        do {
            let (rd, rs) = try await URLSession.shared.data(for: req)
            let code = (rs as? HTTPURLResponse)?.statusCode ?? 0
            let raw = String(data: rd, encoding: .utf8) ?? ""
            guard (200...299).contains(code) else { return (false, "Gemini HTTP \(code): \(diagnose(code, raw))") }
            let txt = ((((try? JSONSerialization.jsonObject(with: rd) as? [String: Any])?["candidates"] as? [[String: Any]])?.first?["content"] as? [String: Any])?["parts"] as? [[String: Any]])?.compactMap { $0["text"] as? String }.joined(separator: "\n") ?? ""
            return (true, "[Gemini]\n\(txt)")
        } catch { return (false, error.localizedDescription) }
    }

    static func generateImage(prompt: String, provider: String) async -> (Bool, String) {
        let gemKey = KeychainVault.load()
        let oaiKey = KeychainVault.loadOpenAI()
        if !oaiKey.isEmpty && (provider == "openai" || gemKey.isEmpty) {
            var req = URLRequest(url: URL(string: "https://api.openai.com/v1/images/generations")!)
            req.httpMethod = "POST"
            req.setValue("Bearer \(oaiKey)", forHTTPHeaderField: "Authorization")
            req.setValue("application/json", forHTTPHeaderField: "Content-Type")
            req.httpBody = try? JSONSerialization.data(withJSONObject: ["model": "gpt-image-2.5-flare", "prompt": prompt, "size": "1024x1024"])
            if let (rd, rs) = try? await URLSession.shared.data(for: req), (200...299).contains((rs as? HTTPURLResponse)?.statusCode ?? 0),
               let b64 = ((try? JSONSerialization.jsonObject(with: rd) as? [String: Any])?["data"] as? [[String: Any]])?.first?["b64_json"] as? String,
               let bytes = Data(base64Encoded: b64) {
                let p = savePng(bytes)
                return (true, "🎨 تصویر با ChatGPT ساخته و ذخیره شد: \(p)")
            }
        }
        guard !gemKey.isEmpty else { return (false, "برای ساخت تصویر کلید Gemini یا OpenAI لازم است.") }
        var req = URLRequest(url: URL(string: "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.1-flash-lite-image:generateContent")!)
        req.httpMethod = "POST"
        req.setValue(gemKey, forHTTPHeaderField: "x-goog-api-key")
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.httpBody = try? JSONSerialization.data(withJSONObject: [
            "contents": [["parts": [["text": prompt]]]],
            "generationConfig": ["responseModalities": ["IMAGE", "TEXT"]]
        ])
        do {
            let (rd, rs) = try await URLSession.shared.data(for: req)
            let code = (rs as? HTTPURLResponse)?.statusCode ?? 0
            let raw = String(data: rd, encoding: .utf8) ?? ""
            guard (200...299).contains(code) else { return (false, "HTTP \(code): \(diagnose(code, raw))") }
            let parts = (((try? JSONSerialization.jsonObject(with: rd) as? [String: Any])?["candidates"] as? [[String: Any]])?.first?["content"] as? [String: Any])?["parts"] as? [[String: Any]] ?? []
            for p in parts {
                if let b64 = ((p["inlineData"] ?? p["inline_data"]) as? [String: Any])?["data"] as? String,
                   let bytes = Data(base64Encoded: b64) {
                    return (true, "🎨 تصویر ساخته و ذخیره شد: \(savePng(bytes))")
                }
            }
            return (false, "پاسخ تصویر بدون داده خام بود.")
        } catch { return (false, error.localizedDescription) }
    }

    private static func savePng(_ bytes: Data) -> String {
        let dir = FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent("Movies/Paries/generated")
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let df = DateFormatter(); df.dateFormat = "yyyyMMdd_HHmmss"
        let url = dir.appendingPathComponent("paries_\(df.string(from: Date())).png")
        try? bytes.write(to: url)
        return url.path
    }
}
