using NAudio.Wave;

namespace GeminiLive.Core;

/// <summary>16 kHz mono PCM16 microphone capture with ~30 ms chunks for minimum latency.</summary>
public sealed class MicCapture : IDisposable
{
    private WaveInEvent? _in;
    public bool Muted { get; set; }
    public bool Running => _in != null;
    public event Action<byte[]>? Chunk;
    public event Action<float>? Level;

    public static string[] Devices()
    {
        var names = new List<string>();
        for (int i = 0; i < WaveInEvent.DeviceCount; i++) names.Add(WaveInEvent.GetCapabilities(i).ProductName);
        return names.ToArray();
    }

    public void Start(int deviceNumber = -1)
    {
        if (_in != null) return;
        _in = new WaveInEvent
        {
            DeviceNumber = deviceNumber,
            WaveFormat = new WaveFormat(16000, 16, 1),
            BufferMilliseconds = 30,
            NumberOfBuffers = 3,
        };
        _in.DataAvailable += (_, e) =>
        {
            if (e.BytesRecorded <= 0) return;
            var data = new byte[e.BytesRecorded];
            Buffer.BlockCopy(e.Buffer, 0, data, 0, e.BytesRecorded);
            double sum = 0;
            for (int i = 0; i + 1 < data.Length; i += 2) { short s = (short)(data[i] | (data[i + 1] << 8)); sum += s * (double)s; }
            float rms = (float)(Math.Sqrt(sum / Math.Max(1, data.Length / 2)) / 32768.0);
            Level?.Invoke(Muted ? 0f : rms);
            if (!Muted) Chunk?.Invoke(data);
        };
        _in.StartRecording();
    }

    public void Stop()
    {
        var w = _in; _in = null;
        if (w == null) return;
        try { w.StopRecording(); } catch { }
        w.Dispose();
    }

    public void Dispose() => Stop();
}

/// <summary>24 kHz mono PCM16 playback with instant flush (barge-in) and mute.</summary>
public sealed class Speaker : IDisposable
{
    private BufferedWaveProvider? _buf;
    private WaveOutEvent? _out;
    public bool Muted { get; set; }
    public event Action<float>? Level;
    public DateTime LastPlayedUtc { get; private set; } = DateTime.MinValue;
    public DateTime EstimatedPlayoutEndUtc { get; private set; } = DateTime.MinValue;
    public float RecentRms { get; private set; }

    public bool IsPlaying => (_buf != null && _buf.BufferedBytes > 480) || DateTime.UtcNow < EstimatedPlayoutEndUtc;

    public bool IsInEchoTail(int tailMs = 360) =>
        !Muted && (IsPlaying || (DateTime.UtcNow - EstimatedPlayoutEndUtc).TotalMilliseconds < tailMs);

    public void Start()
    {
        if (_out != null) return;
        _buf = new BufferedWaveProvider(new WaveFormat(24000, 16, 1)) { BufferDuration = TimeSpan.FromSeconds(30), DiscardOnBufferOverflow = true };
        _out = new WaveOutEvent { DesiredLatency = 70, NumberOfBuffers = 3 };
        _out.Init(_buf);
        _out.Play();
    }

    public void Play(byte[] pcm24k)
    {
        if (Muted || _buf == null) return;
        _buf.AddSamples(pcm24k, 0, pcm24k.Length);
        var now = DateTime.UtcNow;
        LastPlayedUtc = now;
        var durMs = pcm24k.Length * 1000.0 / 48000.0; // 24kHz * 2 bytes
        var nextEnd = (EstimatedPlayoutEndUtc > now ? EstimatedPlayoutEndUtc : now).AddMilliseconds(durMs);
        var capEnd = now.AddMilliseconds(2200);
        EstimatedPlayoutEndUtc = nextEnd < capEnd ? nextEnd : capEnd;
        double sum = 0;
        for (int i = 0; i + 1 < pcm24k.Length; i += 2) { short s = (short)(pcm24k[i] | (pcm24k[i + 1] << 8)); sum += s * (double)s; }
        var rms = (float)(Math.Sqrt(sum / Math.Max(1, pcm24k.Length / 2)) / 32768.0);
        RecentRms = Math.Max(rms, RecentRms * 0.85f);
        Level?.Invoke(rms);
    }

    public void Flush()
    {
        try { _buf?.ClearBuffer(); } catch { }
        EstimatedPlayoutEndUtc = DateTime.MinValue;
        RecentRms = 0f;
    }

    public void Stop()
    {
        var o = _out; _out = null;
        if (o != null) { try { o.Stop(); } catch { } o.Dispose(); }
        _buf = null;
    }

    public void Dispose() => Stop();
}

/// <summary>Records raw 16kHz mono WAV voice notes straight into RAM for native Gemini audio understanding (zero STT downgrade!).</summary>
public sealed class VoiceNoteRecorder
{
    private WaveInEvent? _in;
    private MemoryStream? _pcm;
    public bool IsRecording => _in != null;

    public bool Start()
    {
        if (_in != null) return true;
        try
        {
            _pcm = new MemoryStream();
            _in = new WaveInEvent { WaveFormat = new WaveFormat(16000, 16, 1), BufferMilliseconds = 40 };
            _in.DataAvailable += (_, e) =>
            {
                if (_pcm != null && e.BytesRecorded > 0 && _pcm.Length < 4_800_000)
                {
                    lock (_pcm) { _pcm.Write(e.Buffer, 0, e.BytesRecorded); }
                }
            };
            _in.StartRecording();
            return true;
        }
        catch { StopAndBuildWav(); return false; }
    }

    public byte[]? StopAndBuildWav()
    {
        var w = _in; _in = null;
        if (w != null) { try { w.StopRecording(); } catch { } w.Dispose(); }
        if (_pcm == null) return null;
        byte[] pcm;
        lock (_pcm) { pcm = _pcm.ToArray(); }
        _pcm.Dispose(); _pcm = null;
        if (pcm.Length < 1600) return null;
        using var ms = new MemoryStream(pcm.Length + 44);
        using var bw = new BinaryWriter(ms);
        bw.Write("RIFF"u8); bw.Write(pcm.Length + 36);
        bw.Write("WAVE"u8); bw.Write("fmt "u8);
        bw.Write(16); bw.Write((short)1); bw.Write((short)1);
        bw.Write(16000); bw.Write(32000); bw.Write((short)2); bw.Write((short)16);
        bw.Write("data"u8); bw.Write(pcm.Length); bw.Write(pcm);
        return ms.ToArray();
    }
}
