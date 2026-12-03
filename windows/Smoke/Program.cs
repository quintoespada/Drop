using System.Net;
using System.Net.Sockets;
using Drop.Core;

var tmp = Directory.CreateTempSubdirectory("drop-smoke-");
try
{
    using var deadline = new CancellationTokenSource(TimeSpan.FromSeconds(40));
    using var aCert = TransferEngine.OpenIdentity(Path.Combine(tmp.FullName, "a"));
    using var bCert = TransferEngine.OpenIdentity(Path.Combine(tmp.FullName, "b"));
    using var reload = TransferEngine.OpenIdentity(Path.Combine(tmp.FullName, "a"));
    Require(aCert.RawData.SequenceEqual(reload.RawData), "persisted identity changed");
    var a = new TransferEngine(aCert, allowLoopback: true);
    var b = new TransferEngine(bCert, allowLoopback: true);
    string source = Path.Combine(tmp.FullName, "тест.bin");
    byte[] bytes = new byte[700_395];
    new Random(45).NextBytes(bytes);
    await File.WriteAllBytesAsync(source, bytes, deadline.Token);
    string received = Path.Combine(tmp.FullName, "received");
    var listener = new TcpListener(IPAddress.Loopback, 0);
    listener.Start();
    int port = ((IPEndPoint)listener.LocalEndpoint).Port;
    var quiet = new Progress<TransferProgress>();
    var checks = new System.Collections.Concurrent.ConcurrentBag<string>();

    Task<bool> Consent(RemoteIdentity peer, CancellationToken token)
    {
        Require(peer.Fingerprint.Length == 64, "fingerprint length");
        checks.Add(peer.PairingDigest);
        return Task.FromResult(true);
    }
    Task<bool> YesOffer(IncomingOffer offer, CancellationToken token) => Task.FromResult(true);
    Task<bool> RejectPeer(RemoteIdentity peer, CancellationToken token) => Task.FromResult(false);
    Task<bool> RejectOffer(IncomingOffer offer, CancellationToken token) => Task.FromResult(false);
    var paired = new System.Collections.Concurrent.ConcurrentBag<string>();
    Task OnPaired(RemoteIdentity peer, CancellationToken token)
    {
        paired.Add(peer.Fingerprint);
        return Task.CompletedTask;
    }
    async Task<string> Receive(TransferEngine engine, Func<RemoteIdentity, CancellationToken, Task<bool>> consent,
        Func<IncomingOffer, CancellationToken, Task<bool>> offer, bool countPairing = false)
    {
        using var incoming = await listener.AcceptTcpClientAsync(deadline.Token);
        return await engine.ReceiveAsync(incoming, received, "ПК", consent, offer, quiet, deadline.Token,
            onPaired: countPairing ? OnPaired : null);
    }
    try
    {
        var r = Receive(b, Consent, YesOffer, countPairing: true);
        await a.SendAsync(IPAddress.Loopback, source, "Телефон", Consent, quiet, deadline.Token, port, onPaired: OnPaired);
        string result = await r;
        Require(paired.Count == 2, "mutual consent must signal two pairing completions");
        Require(File.ReadAllBytes(result).SequenceEqual(bytes), "binary check failed");
        Require(checks.Count == 2 && checks.Distinct().Count() == 1, "pairing digest must match");

        var reverse = Receive(a, Consent, YesOffer);
        await b.SendAsync(IPAddress.Loopback, source, "ПК 2", Consent, quiet, deadline.Token, port);
        string second = await reverse;
        Require(result != second && File.ReadAllBytes(result).SequenceEqual(File.ReadAllBytes(second)), "collision or reverse transfer failed");

        string empty = Path.Combine(tmp.FullName, "empty.txt");
        File.WriteAllBytes(empty, []);
        var emptyReceive = Receive(b, Consent, YesOffer);
        await a.SendAsync(IPAddress.Loopback, empty, "Телефон", Consent, quiet, deadline.Token, port);
        Require(new FileInfo(await emptyReceive).Length == 0, "empty file failed");

        var rejectedPeer = Receive(b, RejectPeer, YesOffer, countPairing: true);
        await Declined(a.SendAsync(IPAddress.Loopback, source, "Телефон", Consent, quiet, deadline.Token, port, onPaired: OnPaired));
        await Declined(rejectedPeer);
        Require(paired.Count == 2, "declined remote must not signal pairing completion");

        var disconnectedPeer = Receive(b, (_, _) => throw new OperationCanceledException(), YesOffer, countPairing: true);
        bool senderDisconnected = false;
        try { await a.SendAsync(IPAddress.Loopback, source, "Телефон", Consent, quiet, deadline.Token, port, onPaired: OnPaired); }
        catch (IOException) { senderDisconnected = true; }
        catch (OperationCanceledException) { senderDisconnected = true; }
        try { await disconnectedPeer; }
        catch (OperationCanceledException) { }
        Require(senderDisconnected && paired.Count == 2, "disconnected remote must not signal pairing completion");
        var rejectedOffer = Receive(b, Consent, RejectOffer);
        await Declined(a.SendAsync(IPAddress.Loopback, source, "Телефон", Consent, quiet, deadline.Token, port));
        await Declined(rejectedOffer);
        Require(Directory.GetFiles(received).Length == 3, "rejection wrote a file");

        using var cancel = CancellationTokenSource.CreateLinkedTokenSource(deadline.Token);
        var rendezvous = Receive(b, Consent, YesOffer);
        try
        {
            await a.SendAsync(IPAddress.Loopback, source, "Телефон", Consent,
                new OnProgress(p => { if (p.Bytes > 0) cancel.Cancel(); }), cancel.Token, port);
            throw new Exception("Expected sender cancellation");
        }
        catch (OperationCanceledException) when (cancel.IsCancellationRequested) { }
        bool receiverAborted = false;
        try { await rendezvous; }
        catch (IOException) { receiverAborted = true; }
        Require(receiverAborted && Directory.GetFiles(received).Length == 3, "cancel left a partial or committed file");

        foreach (string bad in new[] { "", "..", "a/b", "a\\b", "a.", "LPT1.txt", "COM¹.log", "x:stream", "a\u202Eb" })
        {
            bool rejected = false;
            try { TransferEngine.ValidateFileName(bad); }
            catch (InvalidDataException) { rejected = true; }
            Require(rejected, "unsafe file name accepted");
        }

        Console.WriteLine("PASS: identity, TLS, matching pairing digest, binary transfer both ways, non-overwriting collision, zero bytes, both rejection paths, no trust on failed pairing, cancellation/partial cleanup, unsafe name checks.");
    }
    finally { listener.Stop(); }
}
finally { tmp.Delete(true); }

static async Task Declined(Task task)
{
    try { await task; }
    catch (UserDeclinedException) { return; }
    throw new Exception("Expected rejection.");
}
static void Require(bool condition, string message)
{
    if (!condition) throw new InvalidOperationException(message);
}

sealed class OnProgress(Action<TransferProgress> callback) : IProgress<TransferProgress>
{
    public void Report(TransferProgress value) => callback(value);
}
