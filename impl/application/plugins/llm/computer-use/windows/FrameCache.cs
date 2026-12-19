namespace CordisComputerUse;

public sealed record CachedFrameMetadata(
    string FrameId,
    string TargetKind,
    string? WindowId,
    int? WindowPid,
    string? AppName,
    string? AppId,
    string? Title,
    string? DisplayId,
    int ImageWidth,
    int ImageHeight,
    int OriginalWidth,
    int OriginalHeight,
    RectDto PhysicalBounds,
    double ScaleFactor,
    IntPtr WindowHwnd = default,
    bool WindowFocused = false);

/// <summary>
/// Thread-safe concrete 4-frame LRU ring buffer with deterministic disposal on eviction, Clear, and Dispose.
/// </summary>
public sealed class FrameCache : IDisposable
{
    private readonly object _lock = new();
    private readonly List<(string Id, IDisposable Frame, CachedFrameMetadata Meta)> _entries = new();
    private readonly int _capacity;
    private bool _disposed;

    public int Count { get { lock (_lock) return _entries.Count; } }

    public FrameCache(int capacity = 4) => _capacity = Math.Max(1, capacity);

    public void Store(string frameId, IDisposable frame, CachedFrameMetadata metadata)
    {
        lock (_lock)
        {
            if (_disposed) { frame.Dispose(); return; }
            for (var i = 0; i < _entries.Count; i++)
            {
                if (_entries[i].Id == frameId)
                {
                    _entries[i].Frame.Dispose();
                    _entries.RemoveAt(i);
                    break;
                }
            }
            _entries.Add((frameId, frame, metadata));
            while (_entries.Count > _capacity)
            {
                _entries[0].Frame.Dispose();
                _entries.RemoveAt(0);
            }
        }
    }

    public bool TryGetMetadata(string frameId, out CachedFrameMetadata? metadata)
    {
        lock (_lock)
        {
            var idx = FindAndTouchLocked(frameId);
            if (idx >= 0) { metadata = _entries[idx].Meta; return true; }
        }
        metadata = null;
        return false;
    }

    public bool TryUseFrame<TFrame, TResult>(
        string frameId,
        Func<TFrame, CachedFrameMetadata, TResult> reader,
        out TResult result) where TFrame : class, IDisposable
    {
        lock (_lock)
        {
            var idx = FindAndTouchLocked(frameId);
            if (idx >= 0 && _entries[idx].Frame is TFrame typed)
            {
                result = reader(typed, _entries[idx].Meta);
                return true;
            }
        }
        result = default!;
        return false;
    }

    public int Clear()
    {
        lock (_lock)
        {
            var n = _entries.Count;
            foreach (var e in _entries) e.Frame.Dispose();
            _entries.Clear();
            return n;
        }
    }

    public void Dispose()
    {
        lock (_lock)
        {
            if (_disposed) return;
            _disposed = true;
            foreach (var e in _entries) e.Frame.Dispose();
            _entries.Clear();
        }
    }

    private int FindAndTouchLocked(string frameId)
    {
        if (_disposed) return -1;
        for (var i = 0; i < _entries.Count; i++)
        {
            if (_entries[i].Id == frameId)
            {
                var item = _entries[i];
                _entries.RemoveAt(i);
                _entries.Add(item);
                return _entries.Count - 1;
            }
        }
        return -1;
    }
}
