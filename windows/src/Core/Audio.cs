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

    public bool IsPlaying => _buf != null && _buf.BufferedBytes > 480;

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
        LastPlayedUtc = DateTime.UtcNow;
        double sum = 0;
        for (int i = 0; i + 1 < pcm24k.Length; i += 2) { short s = (short)(pcm24k[i] | (pcm24k[i + 1] << 8)); sum += s * (double)s; }
        Level?.Invoke((float)(Math.Sqrt(sum / Math.Max(1, pcm24k.Length / 2)) / 32768.0));
    }

    public void Flush() { try { _buf?.ClearBuffer(); } catch { } }

    public void Stop()
    {
        var o = _out; _out = null;
        if (o != null) { try { o.Stop(); } catch { } o.Dispose(); }
        _buf = null;
    }

    public void Dispose() => Stop();
}
