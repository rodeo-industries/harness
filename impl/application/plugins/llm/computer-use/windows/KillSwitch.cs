using System.Runtime.InteropServices;
using System.Windows.Forms;

namespace CordisComputerUse;

/// <summary>
/// Out-of-band global kill switch running a dedicated STA WinForms message-pump thread calling
/// RegisterHotKey for Ctrl+Alt+Shift+Escape (MOD_CONTROL | MOD_ALT | MOD_SHIFT | MOD_NOREPEAT, VK_ESCAPE).
/// Pressing the hotkey immediately latches Killed, releases held modifiers, and emits
/// an out-of-band JSON-RPC event.kill_switch notification.
/// </summary>
public sealed class KillSwitch : IDisposable
{
    public const string DefaultHotkeyLabel = "ctrl+alt+shift+escape";

    private const int WM_HOTKEY = 0x0312;
    private const int HOTKEY_ID = 0xC0D1;
    private const uint MOD_ALT = 0x0001;
    private const uint MOD_CONTROL = 0x0002;
    private const uint MOD_SHIFT = 0x0004;
    private const uint MOD_NOREPEAT = 0x4000;
    private const uint VK_ESCAPE = 0x1B;

    private readonly Action<string, object> _emitNotification;
    private readonly ManualResetEventSlim _started = new(false);
    private readonly Thread _pumpThread;
    private KillSwitchMessageWindow? _window;
    private ApplicationContext? _appContext;
    private int _killed;
    private volatile bool _hotkeyRegistered;
    private volatile bool _disposed;

    public bool IsKilled => Volatile.Read(ref _killed) != 0;
    public bool HotkeyRegistered => _hotkeyRegistered;

    public KillSwitch(Action<string, object> emitNotification)
    {
        _emitNotification = emitNotification;
        _pumpThread = new Thread(MessagePumpLoop)
        {
            IsBackground = true,
            Name = "CordisCU-KillSwitch-Pump"
        };
        if (OperatingSystem.IsWindows())
            _pumpThread.SetApartmentState(ApartmentState.STA);
        _pumpThread.Start();
        _started.Wait(TimeSpan.FromSeconds(3));
    }

    public void Engage(string reason = "manual", bool emitEvent = false)
    {
        Interlocked.Exchange(ref _killed, 1);
        InputEngine.ReleaseAllModifiers();

        if (emitEvent)
        {
            _emitNotification("event.kill_switch", new Dictionary<string, object?>
            {
                ["hotkey"] = DefaultHotkeyLabel,
                ["reason"] = reason,
                ["timestamp"] = DateTime.UtcNow.ToString("O")
            });
        }
    }

    public void Reset() => Interlocked.Exchange(ref _killed, 0);

    private void MessagePumpLoop()
    {
        try
        {
            if (!OperatingSystem.IsWindows())
            {
                _started.Set();
                return;
            }

            _window = new KillSwitchMessageWindow(() => Engage(reason: "hotkey", emitEvent: true));
            _hotkeyRegistered = RegisterHotKey(
                _window.Handle,
                HOTKEY_ID,
                MOD_CONTROL | MOD_ALT | MOD_SHIFT | MOD_NOREPEAT,
                VK_ESCAPE);

            if (!_hotkeyRegistered)
            {
                Console.Error.WriteLine($"[cordis-cu] Warning: RegisterHotKey({DefaultHotkeyLabel}) failed (Win32 error {Marshal.GetLastWin32Error()}).");
            }

            _appContext = new ApplicationContext();
            _started.Set();
            Application.Run(_appContext);
        }
        catch (Exception ex)
        {
            Console.Error.WriteLine($"[cordis-cu] KillSwitch message pump error: {ex.Message}");
            _started.Set();
        }
        finally
        {
            if (_window is not null)
            {
                if (_hotkeyRegistered)
                {
                    try { UnregisterHotKey(_window.Handle, HOTKEY_ID); } catch { }
                }
                try { _window.DestroyHandle(); } catch { }
            }
        }
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        try { _appContext?.ExitThread(); } catch { }
        _pumpThread.Join(TimeSpan.FromSeconds(2));
        _started.Dispose();
    }

    private sealed class KillSwitchMessageWindow : NativeWindow
    {
        private readonly Action _onHotkey;

        public KillSwitchMessageWindow(Action onHotkey)
        {
            _onHotkey = onHotkey;
            CreateHandle(new CreateParams { Caption = "CordisComputerUseKillSwitch", Style = 0, ExStyle = 0 });
        }

        protected override void WndProc(ref Message m)
        {
            if (m.Msg == WM_HOTKEY && m.WParam.ToInt32() == HOTKEY_ID)
            {
                _onHotkey();
                return;
            }
            base.WndProc(ref m);
        }
    }

    [DllImport("user32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool RegisterHotKey(IntPtr hWnd, int id, uint fsModifiers, uint vk);

    [DllImport("user32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool UnregisterHotKey(IntPtr hWnd, int id);
}
