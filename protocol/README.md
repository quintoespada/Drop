# Drop wire protocol, version 1

No external routing, login, cloud storage, or relay. IPv4 LAN only in v1.
TCP port **38472**. Each connection transfers one file in one direction; either
platform can initiate or receive. A group of files is processed sequentially.

## Connection

1. Open TLS 1.2 or later, with a persistent self-signed certificate on both ends.
   A provisional chain acceptance is **not** approval. No offer or file bytes
   may be sent until the peers' application-level consent succeeds.
2. Both send and read `{"type":"hello","version":1,"name":"Drop device"}`.
3. For a new peer, display a full comparison digest on both screens:
   SHA-256 of the ASCII concatenation of the two lower-case, lexicographically
   sorted 64-character SHA-256 fingerprints of the presented DER certificates.
   Display it in groups; prompt the user to check **every group** on the other
   physical device. A mismatch or no opportunity to compare means reject.
   A previous trust record matches the same certificate fingerprint, not the
   advertised device name or IP. Forgetting a peer removes its trust record.
4. Both send and read `{"type":"consent","ok":true}` (or `false`).
   Proceed only if both accept. Never persist trust before both accept.
5. Sender offers `{"type":"offer","name":"cover.png","size":123}`.
   Receiver presents a separate file confirmation even for a trusted peer,
   then replies `{"type":"accept","ok":true}` (or `false`).
6. Sender streams exactly `size` raw bytes, then a framed
   `{"type":"finish","sha256":"<lowercase hex SHA-256>"}`. Empty files
   have no raw payload, but still have a finish frame.
7. Receiver verifies length and hash and commits without overwriting existing
   files. Only after the commit it responds `{"type":"result","ok":true}`.
   Close connection to cancel; delete/discard partial data instead of making
   it visible under the requested name.

A frame is a 4-byte unsigned big-endian length (1–65536) followed by that
number of bytes of UTF-8 JSON. No BOM or newline required. File sizes are
nonnegative signed 64-bit integers. File names are single basenames; reject
path separators and traversal components, normalize reserved local names and
collisions safely. Do not parse or execute received content.

## Discovery (optional on this protocol version)

Implementations with discovery use IPv4 UDP port **38473**. On startup/refresh,
broadcast a UTF-8 JSON datagram `{"type":"drop-query","version":1}`; recipients
reply by unicast with `{"type":"drop-here","version":1,"name":"Drop device","port":38472}`.
Ignore malformed/oversized packets and non-local sources. The receiver uses
the datagram's observed source IP, never an address asserted in its payload.
Discovery is deliberately unauthenticated and advertises no filenames,
certificates, or approval tokens; it cannot create trust. Manual IP remains
available when broadcast is filtered. No cross-subnet traversal.

For v1 this is one small compatibility layer rather than parallel platform
mDNS implementations. Standard DNS-SD is a future protocol-independent option.
