using System.Diagnostics;
using System.Text;
using System.Text.Json;

namespace PhoneBox.Agent;

/// <summary>
/// Fork: "Hey Claude" on the phone. What was said goes to one long-running <c>claude -p</c> on this computer, with the
/// same MCP servers, tools and permission settings as Claude Code itself, plus Claude in Chrome (only the permission mode is set: auto, since
/// nobody can answer a prompt), and the conversation continues across requests and agent restarts. The reply goes
/// back to the phone, which shows it and reads it aloud. Off until Claude.PhoneVoice is on.
/// </summary>
internal sealed class ClaudeVoice(ILogger<ClaudeVoice> log) : IDisposable
{
    private const string Prompt = "The user is speaking to their phone (\"Hey Claude\"): your answer is shown on the phone and read " +
        "aloud. Answer in the language the user spoke, in one to three short sentences, without markdown.";
    private static readonly string SessionFile = Path.Combine(AppPaths.LocalDir, "claude-voice.session");
    private readonly SemaphoreSlim _turn = new(1, 1);
    private readonly object _gate = new();
    private readonly Dictionary<string, Task<string>> _asked = new();
    private readonly Queue<string> _order = new();
    private Process? _claude;
    private volatile TaskCompletionSource<string>? _answer;
    private string? _session;

    /// <summary>One run per request id: the phone asking again (another route, a lost connection) gets the same answer.</summary>
    public Task<string> AskAsync(string id, string text)
    {
        lock (_gate)
        {
            if (id.Length > 0 && _asked.TryGetValue(id, out var running)) return running;
            var task = RunAsync(text);
            if (id.Length > 0)
            {
                _asked[id] = task;
                _order.Enqueue(id);
                while (_order.Count > 20) _asked.Remove(_order.Dequeue());
            }
            return task;
        }
    }

    /// <summary>The phone's Stop: interrupts the answer that is running (Claude ends its turn and the reply says so).</summary>
    public void Stop()
    {
        if (_claude is not { HasExited: false } claude || _answer is null) return;
        try
        {
            claude.StandardInput.WriteLine(JsonSerializer.Serialize(new { type = "control_request", request_id = $"stop-{Environment.TickCount64}", request = new { subtype = "interrupt" } }));
            claude.StandardInput.Flush();
        }
        catch (Exception e) when (e is IOException or InvalidOperationException) { }
    }

    private async Task<string> RunAsync(string text)
    {
        await _turn.WaitAsync();
        try
        {
            var claude = Start();
            var answer = new TaskCompletionSource<string>(TaskCreationOptions.RunContinuationsAsynchronously);
            _answer = answer;
            await claude.StandardInput.WriteLineAsync(JsonSerializer.Serialize(new { type = "user", message = new { role = "user", content = text } }));
            await claude.StandardInput.FlushAsync();
            if (await Task.WhenAny(answer.Task, Task.Delay(TimeSpan.FromMinutes(10))) != answer.Task)
            {
                Close(); // a late answer must not become the next request's: the next one starts Claude again (same conversation)
                return "Claude did not finish in time.";
            }
            var reply = (await answer.Task).Trim();
            return reply.Length > 0 ? reply : "(no answer)";
        }
        catch (Exception e)
        {
            log.LogWarning("Hey Claude: {Error}", e.Message);
            return "Claude is not available on this computer.";
        }
        finally
        {
            _answer = null;
            _turn.Release();
        }
    }

    private Process Start()
    {
        if (_claude is { HasExited: false } running) return running;
        var home = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
        var installed = Path.Combine(home, ".local", "bin", OperatingSystem.IsWindows() ? "claude.exe" : "claude");
        var psi = new ProcessStartInfo(File.Exists(installed) ? installed : "claude")
        {
            RedirectStandardInput = true, RedirectStandardOutput = true, RedirectStandardError = true,
            UseShellExecute = false, CreateNoWindow = true, WorkingDirectory = home,
            StandardInputEncoding = new UTF8Encoding(false), StandardOutputEncoding = Encoding.UTF8,
        };
        foreach (var arg in new[] { "-p", "--input-format", "stream-json", "--output-format", "stream-json", "--verbose",
                     "--model", "claude-opus-5-5", "--effort", "low", "--permission-mode", "auto", "--chrome", "--append-system-prompt", Prompt })
            psi.ArgumentList.Add(arg);
        _session ??= File.Exists(SessionFile) ? File.ReadAllText(SessionFile).Trim() : null;
        if (!string.IsNullOrEmpty(_session)) { psi.ArgumentList.Add("--resume"); psi.ArgumentList.Add(_session); }
        var claude = Process.Start(psi) ?? throw new InvalidOperationException("claude did not start");
        claude.ErrorDataReceived += (_, _) => { };
        claude.BeginErrorReadLine();
        _ = Task.Run(() => ReadAsync(claude));
        return _claude = claude;
    }

    private async Task ReadAsync(Process claude)
    {
        try
        {
            while (await claude.StandardOutput.ReadLineAsync() is { } line)
            {
                JsonElement e;
                try { using var doc = JsonDocument.Parse(line); e = doc.RootElement.Clone(); }
                catch (JsonException) { continue; }
                if (e.TryGetProperty("session_id", out var sid) && sid.GetString() is { Length: > 0 } id && id != _session)
                {
                    _session = id;
                    File.WriteAllText(SessionFile, id);
                }
                // the result carries the text of Claude's last message: the answer, without the "let me check" before tool calls
                if (e.TryGetProperty("type", out var type) && type.GetString() == "result")
                    _answer?.TrySetResult(e.TryGetProperty("result", out var result) ? result.GetString() ?? "" : "");
            }
        }
        catch (Exception e) when (e is IOException or ObjectDisposedException) { }
        _answer?.TrySetResult(""); // Claude exited in the middle of an answer
    }

    private void Close()
    {
        if (_claude is not { } claude) return;
        _claude = null;
        try
        {
            claude.StandardInput.Close(); // end of input: claude shuts down cleanly and closes its MCP sessions
            if (!claude.WaitForExit(10_000)) claude.Kill(entireProcessTree: true);
        }
        catch (Exception e) when (e is InvalidOperationException or System.ComponentModel.Win32Exception) { }
        claude.Dispose();
    }

    public void Dispose() => Close();
}
