using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using Drop.Core;

var testRoot = Path.Combine(Path.GetTempPath(), "drop-smoke-" + Guid.NewGuid().ToString("N"));
Directory.CreateDirectory(testRoot);
try
{
    using var alphaCert = TransferEngine.OpenIdentity(Path.Combine(testRoot, "alpha"));
    using var betaCert = TransferEngine.OpenIdentity(Path.Combine(testRoot, "beta"));
    using var alphaReloaded = TransferEngine.OpenIdentity(Path.Combine(testRoot, "alpha"));
    Assert(alphaCert.Thumbprint == alphaReloaded.Thumbprint, "identity persists");
    var alpha = new TransferEngine(alphaCert, allowLoopback: true);
    var beta = new TransferEngine(betaCert, allowLoopback: true);
    var source = Directory.CreateDirectory(Path.Combine(testRoot, "source")).FullName;
    var sink = Directory.CreateDirectory(Path.Combine(testRoot, "sink")).FullName;
    var largeName = "Фото (тест) 🎧.bin";
    var big = Path.Combine(source, largeName);
    var empty = Path.Combine(source, "empty.bin");
    var original = new byte[5 * 1024 * 1024 + 113];
    new Random(574).NextBytes(original);
    await File.WriteAllBytesAsync(big, original);
    await File.WriteAllBytesAsync(empty, []);
    await File.WriteAllTextAsync(Path.Combine(sink, largeName), "do not overwrite");

    async Task Transfer(TransferEngine sender, TransferEngine receiver, string path,
        bool allowPeer, bool allowOffer, string label)
    {
        using var whole = new CancellationTokenSource(TimeSpan.FromSeconds(15));
        using var listener = new TcpListener(IPAddress.Loopback, 0);
        listener.Start();
        var port = ((IPEndPoint)listener.LocalEndpoint).Port;
        RemoteIdentity? senderSaw = null, receiverSaw = null;
        string? receivedPath = null;
        long bytes = -1;
        var wireProgress = new DirectProgress(p => { if (p.Incoming) bytes = p.Bytes; });
        var receive = Task.Run(async () =>
        {
            using var socket = await listener.AcceptTcpClientAsync(whole.Token);
            receivedPath = await receiver.ReceiveAsync(socket, sink, "Receiver",
                (peer, _) => { receiverSaw = peer; return Task.FromResult(allowPeer); },
                (offer, _) => Task.FromResult(allowOffer), wireProgress, whole.Token);
        });

        Task send = sender.SendAsync(IPAddress.Loopback, path, "Sender",
            (peer, _) => { senderSaw = peer; return Task.FromResult(allowPeer); },
            wireProgress, whole.Token, port);
        try { await Task.WhenAll(receive, send); }
        catch when (!(allowPeer && allowOffer) && receive.IsFaulted && send.IsFaulted)
        {
            Assert(receivedPath is null, "rejected transfer cannot commit");
            Assert(!Directory.GetFiles(sink, "*.part").Any(), "rejected transfer leaves no partial files");
            if (allowPeer)
                Assert(receive.Exception!.GetBaseException() is UserDeclinedException &&
                    send.Exception!.GetBaseException() is UserDeclinedException,
                    "file refusal must be explicit, not a TLS failure");
            else
                Assert(senderSaw is not null && receiverSaw is not null, "TLS happened before consent refusal");
            Console.WriteLine("PASS " + label);
            return;
        }
        Assert(allowPeer && allowOffer, "rejected transfer did not unexpectedly succeed");
        Assert(senderSaw?.Name == "Receiver" && receiverSaw?.Name == "Sender", "hello identity received");
        Assert(senderSaw!.PairingDigest == receiverSaw!.PairingDigest, "pairing digest matches on both ends");
        Assert(senderSaw.Fingerprint != receiverSaw.Fingerprint, "peer fingerprints are distinct");
        var saved = receivedPath ?? throw new Exception("Missing final file");
        Assert(Hash(saved) == Hash(path), "destination SHA-256 matches source");
        if (new FileInfo(path).Length > 0)
            Assert(bytes == new FileInfo(path).Length, "last progress event reports exact byte count");
        Assert(!Directory.GetFiles(sink, "*.part").Any(), "successful transfer leaves no partial files");
        Console.WriteLine("PASS " + label);
    }

    await Transfer(alpha, beta, big, true, true, "A → B: 5 MiB, Unicode and collision-safe save");
    await Transfer(beta, alpha, empty, true, true, "B → A: zero-byte file");
    await Transfer(alpha, beta, big, true, false, "explicit incoming file refusal");
    await Transfer(beta, alpha, big, false, true, "refused peer cannot send a file");
    var cancelledName = "cancel-me.bin";
    var cancelledInput = Path.Combine(source, cancelledName);
    await using (var output = File.Create(cancelledInput)) output.SetLength(32L << 20);
    using (var abort = new CancellationTokenSource(TimeSpan.FromSeconds(15)))
    using (var receiveDeadline = new CancellationTokenSource(TimeSpan.FromSeconds(15)))
    using (var listener = new TcpListener(IPAddress.Loopback, 0))
    {
        listener.Start();
        var port = ((IPEndPoint)listener.LocalEndpoint).Port;
        var sawBytes = false;
        var cancelProgress = new DirectProgress(p =>
        {
            if (!p.Incoming && p.Bytes > 0) { sawBytes = true; abort.Cancel(); }
        });
        var receive = Task.Run(async () =>
        {
            using var socket = await listener.AcceptTcpClientAsync(receiveDeadline.Token);
            await beta.ReceiveAsync(socket, sink, "Receiver", (_, _) => Task.FromResult(true),
                (_, _) => Task.FromResult(true), cancelProgress, receiveDeadline.Token);
        });
        var send = alpha.SendAsync(IPAddress.Loopback, cancelledInput, "Sender",
            (_, _) => Task.FromResult(true), cancelProgress, abort.Token, port);
        try { await Task.WhenAll(send, receive); }
        catch when (send.IsCanceled && receive.IsFaulted) { }
        Assert(sawBytes && send.IsCanceled && receive.IsFaulted, "active send is cancellable");
        Assert(!File.Exists(Path.Combine(sink, cancelledName)), "cancelled file is not published");
        Assert(!Directory.GetFiles(sink, "*.part").Any(), "cancelled transfer cleans partial storage");
        Console.WriteLine("PASS cancellation cleans partial file");
    }
    Assert(await File.ReadAllTextAsync(Path.Combine(sink, largeName)) == "do not overwrite",
        "existing file remains unchanged");
    Console.WriteLine("PASS existing destination untouched");
}
finally
{
    Directory.Delete(testRoot, true);
}

static string Hash(string path)
{
    using var file = File.OpenRead(path);
    return Convert.ToHexString(SHA256.HashData(file));
}
static void Assert(bool ok, string text)
{
    if (!ok) throw new InvalidOperationException(text);
}
sealed class DirectProgress(Action<TransferProgress> handle) : IProgress<TransferProgress>
{
    public void Report(TransferProgress progress) => handle(progress);
}
