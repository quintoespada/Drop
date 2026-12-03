using System;
using System.Collections.Generic;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;

namespace Drop.Core;

public sealed record DiscoveredPeer(string Name, IPAddress Ip)
{
    public string Caption => Name + "  ·  " + Ip;
}

public sealed class Discovery : IDisposable
{
    public const int Port = 38473;
    private readonly UdpClient _udp;
    private static readonly byte[] Query = JsonSerializer.SerializeToUtf8Bytes(new { type = "drop-query", version = 1 });

    public Discovery()
    {
        _udp = new UdpClient(AddressFamily.InterNetwork);
        try
        {
            _udp.EnableBroadcast = true;
            _udp.Client.Bind(new IPEndPoint(IPAddress.Any, Port));
        }
        catch { _udp.Dispose(); throw; }
    }

    public async Task FindAsync(CancellationToken token)
    {
        var broadcasts = new HashSet<IPAddress> { IPAddress.Broadcast };
        foreach (var address in LocalInterface.List())
        {
            if (address.PrefixLength >= 31) continue;
            byte[] ip = address.Address.GetAddressBytes(), mask = address.IPv4Mask.GetAddressBytes();
            broadcasts.Add(new IPAddress(ip.Select((b, i) => (byte)(b | (~mask[i] & 255))).ToArray()));
        }
        foreach (IPAddress ip in broadcasts)
        {
            try { await _udp.SendAsync(Query, new IPEndPoint(ip, Port), token).ConfigureAwait(false); }
            catch (SocketException) { /* Another adapter may still be available. */ }
        }
    }

    public async Task RunAsync(Func<string> getName, Action<DiscoveredPeer> found, CancellationToken token)
    {
        while (!token.IsCancellationRequested)
        {
            UdpReceiveResult message;
            try { message = await _udp.ReceiveAsync(token).ConfigureAwait(false); }
            catch (Exception e) when (token.IsCancellationRequested && e is OperationCanceledException or ObjectDisposedException or SocketException) { return; }
            catch (SocketException) { await Task.Delay(250, token).ConfigureAwait(false); continue; }
            IPAddress sender = message.RemoteEndPoint.Address;
            if (message.Buffer.Length is 0 or > 512 || !LocalInterface.IsSameSubnet(sender) ||
                LocalInterface.List().Any(a => a.Address.Equals(sender))) continue;
            try
            {
                using var parsed = JsonDocument.Parse(message.Buffer, new JsonDocumentOptions { MaxDepth = 3 });
                var data = parsed.RootElement;
                if (data.ValueKind != JsonValueKind.Object || !data.TryGetProperty("version", out var version) ||
                    !version.TryGetInt32(out int v) || v != 1 || !data.TryGetProperty("type", out var type) ||
                    type.ValueKind != JsonValueKind.String) continue;
                if (type.GetString() == "drop-query")
                {
                    byte[] response = JsonSerializer.SerializeToUtf8Bytes(
                        new { type = "drop-here", version = 1, name = getName(), port = TransferEngine.TcpPort },
                        new JsonSerializerOptions { Encoder = System.Text.Encodings.Web.JavaScriptEncoder.UnsafeRelaxedJsonEscaping });
                    if (response.Length <= 512) await _udp.SendAsync(response, message.RemoteEndPoint, token).ConfigureAwait(false);
                }
                else if (type.GetString() == "drop-here" && data.TryGetProperty("port", out var port) &&
                         port.TryGetInt32(out int p) && p == TransferEngine.TcpPort &&
                         data.TryGetProperty("name", out var name) && name.ValueKind == JsonValueKind.String)
                    found(new(TransferEngine.ValidateDeviceName(name.GetString()!), sender));
            }
            catch (Exception e) when (e is JsonException or InvalidOperationException or System.IO.InvalidDataException or SocketException) { }
        }
    }

    public void Dispose() => _udp.Dispose();
}
