using System;
using System.Buffers.Binary;
using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Security;
using System.Net.Sockets;
using System.Security.Authentication;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;
using System.Threading;
using System.Threading.Tasks;

namespace Drop.Core;

public sealed record RemoteIdentity(string Name, string Fingerprint, string PairingDigest);
public sealed record IncomingOffer(RemoteIdentity Peer, string FileName, long Size);
public sealed record TransferProgress(string FileName, long Bytes, long Total, double BytesPerSecond, bool Incoming);

public sealed class UserDeclinedException : IOException
{
    public UserDeclinedException(string message) : base(message) { }
}

public static class LocalInterface
{
    public static UnicastIPAddressInformation[] List() =>
        NetworkInterface.GetAllNetworkInterfaces()
            .Where(n => n.OperationalStatus == OperationalStatus.Up &&
                        (n.NetworkInterfaceType is NetworkInterfaceType.Ethernet or NetworkInterfaceType.GigabitEthernet
                            or NetworkInterfaceType.FastEthernetFx or NetworkInterfaceType.FastEthernetT
                            or NetworkInterfaceType.Wireless80211))
            .SelectMany(n => n.GetIPProperties().UnicastAddresses)
            .Where(a => a.Address.AddressFamily == AddressFamily.InterNetwork)
            .ToArray();

    public static bool IsSameSubnet(IPAddress peer)
    {
        if (peer.AddressFamily != AddressFamily.InterNetwork || IPAddress.IsLoopback(peer)) return false;
        byte[] ip = peer.GetAddressBytes();
        if (ip[0] == 0 || ip[0] >= 224) return false;
        foreach (var entry in List())
        {
            byte[] addr = entry.Address.GetAddressBytes();
            byte[] mask = entry.IPv4Mask.GetAddressBytes();
            bool same = true, hostAllZero = true, hostAllOne = true;
            for (int j = 0; j < 4; j++)
            {
                same &= (addr[j] & mask[j]) == (ip[j] & mask[j]);
                int hostMask = ~mask[j] & 255;
                hostAllZero &= (ip[j] & hostMask) == 0;
                hostAllOne &= (ip[j] & hostMask) == hostMask;
            }
            if (same && (!hostAllZero && !hostAllOne || entry.PrefixLength >= 31))
                return true;
        }
        return false;
    }
}

public sealed class TransferEngine
{
    public const int TcpPort = 38472;
    private const int MaxFrame = 65536;
    private const int BufferSize = 128 * 1024;
    private static readonly TimeSpan IoTimeout = TimeSpan.FromSeconds(30);
    private static readonly TimeSpan UserTimeout = TimeSpan.FromMinutes(2);
    private readonly X509Certificate2 _certificate;
    private readonly bool _allowLoopback;

    public TransferEngine(X509Certificate2 certificate, bool allowLoopback = false)
    {
        _certificate = certificate;
        _allowLoopback = allowLoopback;
    }

    public static X509Certificate2 OpenIdentity(string folder)
    {
        Directory.CreateDirectory(folder);
        string path = Path.Combine(folder, "identity.pfx");
        if (!File.Exists(path))
        {
            using RSA key = RSA.Create(2048);
            var request = new CertificateRequest("CN=Drop local device", key, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
            request.CertificateExtensions.Add(new X509BasicConstraintsExtension(false, false, 0, true));
            request.CertificateExtensions.Add(new X509KeyUsageExtension(X509KeyUsageFlags.DigitalSignature | X509KeyUsageFlags.KeyEncipherment, true));
            using X509Certificate2 created = request.CreateSelfSigned(DateTimeOffset.UtcNow.AddHours(-1), DateTimeOffset.UtcNow.AddYears(10));
            var pending = path + "." + Guid.NewGuid().ToString("N");
            try
            {
                File.WriteAllBytes(pending, created.Export(X509ContentType.Pfx, ""));
                try { File.Move(pending, path, false); }
                catch (IOException) when (File.Exists(path)) { }
            }
            finally { File.Delete(pending); }
        }
        // Schannel handles the TLS handshake outside this process and cannot
        // use an ephemeral PKCS#12 key. Load it into a user-scoped key store
        // for the certificate lifetime; the original local PFX is unchanged.
        var keyStorage = OperatingSystem.IsWindows()
            ? X509KeyStorageFlags.UserKeySet
            : X509KeyStorageFlags.EphemeralKeySet;
        return X509CertificateLoader.LoadPkcs12FromFile(path, "", keyStorage);
    }

    public async Task SendAsync(IPAddress endpoint, string filePath, string deviceName,
        Func<RemoteIdentity, CancellationToken, Task<bool>> consent,
        IProgress<TransferProgress> progress, CancellationToken ct, int port = TcpPort,
        Func<RemoteIdentity, CancellationToken, Task>? onPaired = null)
    {
        EnsureLocal(endpoint);
        string fileName = Path.GetFileName(filePath);
        ValidateFileName(fileName);
        await using var file = new FileStream(filePath, FileMode.Open, FileAccess.Read, FileShare.Read,
            BufferSize, FileOptions.Asynchronous | FileOptions.SequentialScan);
        using var client = new TcpClient(AddressFamily.InterNetwork);
        using (var phase = Phase(ct, IoTimeout))
            await client.ConnectAsync(endpoint, port, phase.Token).ConfigureAwait(false);
        await using SslStream tls = await OpenStreamAsync(client, false, ct).ConfigureAwait(false);
        await ConfirmPeerAsync(tls, deviceName, consent, ct, onPaired).ConfigureAwait(false);
        await WriteFrameAsync(tls, new { type = "offer", name = fileName, size = file.Length }, ct).ConfigureAwait(false);
        if (!Bool(await ReadFrameAsync(tls, "accept", ct, UserTimeout).ConfigureAwait(false), "ok"))
            throw new UserDeclinedException("Получатель отклонил файл.");
        string hash = await PumpAsync(file, tls, file.Length, fileName, false, progress, ct).ConfigureAwait(false);
        await WriteFrameAsync(tls, new { type = "finish", sha256 = hash }, ct).ConfigureAwait(false);
        if (!Bool(await ReadFrameAsync(tls, "result", ct).ConfigureAwait(false), "ok"))
            throw new IOException("Получатель не смог проверить или сохранить файл.");
    }

    public async Task<string> ReceiveAsync(TcpClient client, string directory, string deviceName,
        Func<RemoteIdentity, CancellationToken, Task<bool>> consent,
        Func<IncomingOffer, CancellationToken, Task<bool>> accept,
        IProgress<TransferProgress> progress, CancellationToken ct,
        Func<RemoteIdentity, CancellationToken, Task>? onPaired = null)
    {
        if (client.Client.RemoteEndPoint is not IPEndPoint endpoint)
            throw new IOException("Неизвестный сетевой адрес.");
        EnsureLocal(endpoint.Address);
        await using SslStream tls = await OpenStreamAsync(client, true, ct).ConfigureAwait(false);
        RemoteIdentity peer = await ConfirmPeerAsync(tls, deviceName, consent, ct, onPaired).ConfigureAwait(false);

        JsonElement offer = await ReadFrameAsync(tls, "offer", ct).ConfigureAwait(false);
        string fileName = String(offer, "name");
        ValidateFileName(fileName);
        if (!offer.TryGetProperty("size", out JsonElement sizeToken) || sizeToken.ValueKind != JsonValueKind.Number ||
            !sizeToken.TryGetInt64(out long size) || size < 0)
            throw new InvalidDataException("Недопустимый размер файла.");

        bool accepted;
        using (var phase = Phase(ct, UserTimeout))
            accepted = await accept(new IncomingOffer(peer, fileName, size), phase.Token).ConfigureAwait(false);
        if (!accepted)
        {
            await WriteFrameAsync(tls, new { type = "accept", ok = false }, ct).ConfigureAwait(false);
            throw new UserDeclinedException("Входящий файл отклонён.");
        }

        string temp = Path.Combine(directory, ".drop-" + Guid.NewGuid().ToString("N") + ".part");
        bool acceptedWire = false, committed = false;
        try
        {
            Directory.CreateDirectory(directory);
            string actual;
            await using (var output = new FileStream(temp, FileMode.CreateNew, FileAccess.Write, FileShare.None,
                BufferSize, FileOptions.Asynchronous | FileOptions.SequentialScan))
            {
                await WriteFrameAsync(tls, new { type = "accept", ok = true }, ct).ConfigureAwait(false);
                acceptedWire = true;
                actual = await PumpAsync(tls, output, size, fileName, true, progress, ct).ConfigureAwait(false);
                JsonElement finish = await ReadFrameAsync(tls, "finish", ct).ConfigureAwait(false);
                if (!string.Equals(String(finish, "sha256"), actual, StringComparison.Ordinal))
                    throw new InvalidDataException("Контрольная сумма не совпала.");
                await output.FlushAsync(ct).ConfigureAwait(false);
            }
            ct.ThrowIfCancellationRequested();
            string destination = CommitFile(temp, directory, fileName);
            committed = true;
            // Once the file has committed it is safe even if the sender disconnects during receipt.
            try { await WriteFrameAsync(tls, new { type = "result", ok = true }, ct).ConfigureAwait(false); }
            catch (Exception e) when (e is IOException or OperationCanceledException) { }
            return destination;
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            try
            {
                if (acceptedWire) await WriteFrameAsync(tls, new { type = "result", ok = false }, ct).ConfigureAwait(false);
                else await WriteFrameAsync(tls, new { type = "accept", ok = false }, ct).ConfigureAwait(false);
            }
            catch (Exception sendError) when (sendError is IOException or OperationCanceledException) { }
            throw;
        }
        finally
        {
            if (!committed)
            {
                try { File.Delete(temp); }
                catch (Exception cleanup) when (cleanup is IOException or UnauthorizedAccessException) { }
            }
        }
    }

    private async Task<SslStream> OpenStreamAsync(TcpClient client, bool asServer, CancellationToken ct)
    {
        // The chain is provisional only. ConfirmPeerAsync checks the presented key before any offer.
        var tls = new SslStream(client.GetStream(), false, (_, cert, _, _) => cert is not null,
            (_, _, _, _, _) => _certificate);
        try
        {
            using var phase = Phase(ct, IoTimeout);
            if (asServer)
                await tls.AuthenticateAsServerAsync(new SslServerAuthenticationOptions
                {
                    ServerCertificate = _certificate, ClientCertificateRequired = true,
                    EnabledSslProtocols = SslProtocols.Tls12 | SslProtocols.Tls13,
                    CertificateRevocationCheckMode = X509RevocationMode.NoCheck,
                    AllowRenegotiation = false,
                    AllowTlsResume = false
                }, phase.Token).ConfigureAwait(false);
            else
                await tls.AuthenticateAsClientAsync(new SslClientAuthenticationOptions
                {
                    TargetHost = "drop.local",
                    ClientCertificates = new X509CertificateCollection { _certificate },
                    EnabledSslProtocols = SslProtocols.Tls12 | SslProtocols.Tls13,
                    CertificateRevocationCheckMode = X509RevocationMode.NoCheck,
                    AllowRenegotiation = false,
                    AllowTlsResume = false
                }, phase.Token).ConfigureAwait(false);
            if (tls.RemoteCertificate is null)
                throw new AuthenticationException("У второго устройства нет ключа Drop.");
            return tls;
        }
        catch { await tls.DisposeAsync().ConfigureAwait(false); throw; }
    }

    private async Task<RemoteIdentity> ConfirmPeerAsync(SslStream tls, string deviceName,
        Func<RemoteIdentity, CancellationToken, Task<bool>> consent, CancellationToken ct,
        Func<RemoteIdentity, CancellationToken, Task>? onPaired)
    {
        await WriteFrameAsync(tls, new { type = "hello", version = 1, name = ValidateDeviceName(deviceName) }, ct).ConfigureAwait(false);
        JsonElement hello = await ReadFrameAsync(tls, "hello", ct).ConfigureAwait(false);
        if (!hello.TryGetProperty("version", out var version) || version.ValueKind != JsonValueKind.Number ||
            !version.TryGetInt32(out int supported) || supported != 1)
            throw new InvalidDataException("Версии приложений Drop несовместимы.");
        string ourPrint = Hex(SHA256.HashData(_certificate.RawData));
        string peerPrint = Hex(SHA256.HashData(tls.RemoteCertificate!.GetRawCertData()));
        if (ourPrint == peerPrint) throw new AuthenticationException("Нельзя подключиться к той же установке Drop. Устройствам нужны разные ключи.");
        string combined = string.CompareOrdinal(ourPrint, peerPrint) < 0 ? ourPrint + peerPrint : peerPrint + ourPrint;
        RemoteIdentity peer = new(ValidateDeviceName(String(hello, "name")), peerPrint, Hex(SHA256.HashData(Encoding.ASCII.GetBytes(combined))));
        bool ownOk;
        using (var phase = Phase(ct, UserTimeout))
            ownOk = await consent(peer, phase.Token).ConfigureAwait(false);
        await WriteFrameAsync(tls, new { type = "consent", ok = ownOk }, ct).ConfigureAwait(false);
        bool peerOk = Bool(await ReadFrameAsync(tls, "consent", ct, UserTimeout).ConfigureAwait(false), "ok");
        if (!ownOk || !peerOk) throw new UserDeclinedException("Сопряжение не подтверждено.");
        ct.ThrowIfCancellationRequested();
        if (onPaired is not null) await onPaired(peer, ct).ConfigureAwait(false);
        return peer;
    }

    private void EnsureLocal(IPAddress ip)
    {
        if (!(_allowLoopback && IPAddress.IsLoopback(ip)) && !LocalInterface.IsSameSubnet(ip))
            throw new IOException("Drop принимает только IPv4-адреса своей локальной сети.");
    }

    public static string ValidateDeviceName(string name)
    {
        if (name.Length is < 1 or > 64 || string.IsNullOrWhiteSpace(name) ||
            name.Any(c => char.IsControl(c) || char.GetUnicodeCategory(c) == UnicodeCategory.Format))
            throw new InvalidDataException("Имя устройства должно содержать от 1 до 64 обычных символов.");
        return name;
    }

    public static void ValidateFileName(string name)
    {
        if (name.Length is < 1 or > 180 || name.Trim() != name || name.EndsWith('.') ||
            name.Any(c => c < ' ' || "<>:\"/\\|?*".Contains(c) || char.IsControl(c) ||
                char.GetUnicodeCategory(c) == UnicodeCategory.Format) ||
            Regex.IsMatch(name.Split('.')[0].Trim(), @"^(CON|PRN|AUX|NUL|CLOCK\$|CONIN\$|CONOUT\$|COM[0-9¹²³]|LPT[0-9¹²³])$", RegexOptions.IgnoreCase | RegexOptions.CultureInvariant))
            throw new InvalidDataException("Имя файла небезопасно или не поддерживается Windows.");
    }

    private static string CommitFile(string temp, string directory, string name)
    {
        for (int n = 1; n <= 9999; n++)
        {
            string candidate = n == 1 ? name : $"{Path.GetFileNameWithoutExtension(name)} ({n}){Path.GetExtension(name)}";
            string path = Path.Combine(directory, candidate);
            try { File.Move(temp, path, false); return path; }
            catch (IOException) when (File.Exists(path) || Directory.Exists(path)) { }
        }
        throw new IOException("Слишком много файлов с таким именем.");
    }

    private static async Task<string> PumpAsync(Stream source, Stream target, long size, string name, bool incoming,
        IProgress<TransferProgress> progress, CancellationToken ct)
    {
        using var digest = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
        var buffer = new byte[BufferSize];
        var watch = Stopwatch.StartNew();
        long copied = 0, lastReport = 0;
        progress.Report(new(name, 0, size, 0, incoming));
        while (copied < size)
        {
            using var phase = Phase(ct, IoTimeout);
            int count = await source.ReadAsync(buffer.AsMemory(0, (int)Math.Min(buffer.Length, size - copied)), phase.Token).ConfigureAwait(false);
            if (count == 0) throw new EndOfStreamException("Соединение оборвалось до конца файла.");
            digest.AppendData(buffer, 0, count);
            await target.WriteAsync(buffer.AsMemory(0, count), phase.Token).ConfigureAwait(false);
            copied += count;
            long since = watch.ElapsedMilliseconds;
            if (since - lastReport >= 150 || copied == size)
            {
                lastReport = since;
                progress.Report(new(name, copied, size, copied / Math.Max(.001, watch.Elapsed.TotalSeconds), incoming));
            }
        }
        if (size == 0) progress.Report(new(name, 0, 0, 0, incoming));
        return Hex(digest.GetHashAndReset());
    }

    private static string Hex(byte[] bytes) => Convert.ToHexStringLower(bytes);
    private static CancellationTokenSource Phase(CancellationToken ct, TimeSpan timeout)
    {
        var linked = CancellationTokenSource.CreateLinkedTokenSource(ct);
        linked.CancelAfter(timeout);
        return linked;
    }
    private static string String(JsonElement json, string property) =>
        json.TryGetProperty(property, out var value) && value.ValueKind == JsonValueKind.String
            ? value.GetString()! : throw new InvalidDataException("Отсутствует строковое поле протокола.");
    private static bool Bool(JsonElement json, string property) =>
        json.TryGetProperty(property, out var value) && value.ValueKind is JsonValueKind.True or JsonValueKind.False
            ? value.GetBoolean() : throw new InvalidDataException("Отсутствует логическое поле протокола.");

    private static async Task WriteFrameAsync(Stream output, object message, CancellationToken ct)
    {
        byte[] body = JsonSerializer.SerializeToUtf8Bytes(message);
        if (body.Length is <= 0 or > MaxFrame) throw new InvalidDataException("Сообщение Drop слишком большое.");
        byte[] frame = new byte[4 + body.Length];
        BinaryPrimitives.WriteInt32BigEndian(frame, body.Length);
        body.CopyTo(frame, 4);
        using var phase = Phase(ct, IoTimeout);
        await output.WriteAsync(frame, phase.Token).ConfigureAwait(false);
        await output.FlushAsync(phase.Token).ConfigureAwait(false);
    }

    private static async Task<JsonElement> ReadFrameAsync(Stream input, string type, CancellationToken ct, TimeSpan? timeout = null)
    {
        using var phase = Phase(ct, timeout ?? IoTimeout);
        byte[] prefix = new byte[4];
        await input.ReadExactlyAsync(prefix, phase.Token).ConfigureAwait(false);
        int length = BinaryPrimitives.ReadInt32BigEndian(prefix);
        if (length is <= 0 or > MaxFrame) throw new InvalidDataException("Недопустимая длина сообщения Drop.");
        var data = new byte[length];
        await input.ReadExactlyAsync(data, phase.Token).ConfigureAwait(false);
        using var doc = JsonDocument.Parse(data, new JsonDocumentOptions { MaxDepth = 8 });
        if (doc.RootElement.ValueKind != JsonValueKind.Object || String(doc.RootElement, "type") != type)
            throw new InvalidDataException("Неожиданное сообщение Drop.");
        return doc.RootElement.Clone();
    }
}
