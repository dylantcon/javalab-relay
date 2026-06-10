# JavalabRelay

The shared relay infrastructure for the [javalab](https://javalab.dconn.dev)
applications: one small server, one client library, two services.

- **pair** — rooms of two with verbatim line forwarding. This is how the
  javalab games (Seas of Yore first) do online multiplayer from inside a
  browser, where a page can neither listen for nor dial raw TCP.
- **fetch** — proxied HTTP GET with open-proxy guard rails, so CheerpJ
  builds (which may only fetch same-origin resources) can reach the wider
  web. SiteSelector uses this to browse.

Everything is core JDK, Java 8, no dependencies — including the WebSocket
implementation itself (Java 8 predates the JDK's WebSocket client, so
RFC 6455 is implemented here and shared between the client transport and
the reference server).

## Pieces

| Class | Role |
|---|---|
| `RelayTransport` | One full-duplex text pipe; the seam everything rides on. |
| `DesktopWebSocketTransport` | From-scratch RFC 6455 client (`ws://` and `wss://`) for ordinary JVMs. |
| `BrowserWebSocketTransport` | CheerpJ shim over the browser's WebSocket (natives in `docs/cheerpj-shim.js`). |
| `RelayTransports` | Picks a transport from the `javalab.browser` system property; holds the default endpoint. |
| `RelayClient` | The protocol session: HELLO/WELCOME, rooms, peer lines, fetches. |
| `ReferenceRelayServer` | A deployable relay implementing [PROTOCOL.md](PROTOCOL.md) exactly. |
| `SelfTest` | Localhost integration test of all of the above. |

## Running the relay

```
java -cp dist/JavalabRelay.jar javalabrelay.ReferenceRelayServer 8765
```

Put TLS in front with a reverse proxy (sketch in PROTOCOL.md). Health
check: any plain HTTP request answers `JavalabRelay OK`.

## Using the client

```java
RelayTransport t = RelayTransports.create(
    RelayTransports.relayUri(), SwingUtilities::invokeLater );
RelayClient relay = new RelayClient( t, "seas-of-yore" );
relay.connect(); // off the EDT

relay.openRoom( RelayClient.randomRoomCode(), listener ); // host
relay.joinRoom( "K7Q2D", listener );                      // or join
relay.sendToPeer( "GSHOT 3 4" );                          // once paired
```

In a CheerpJ page, load `docs/cheerpj-shim.js` into `cheerpjInit`'s
natives and launch the app with `--browser` so it sets the
`javalab.browser` system property.

## Testing

```
java -cp build/classes javalabrelay.SelfTest
```

Boots a relay and an origin server on ephemeral ports and walks the whole
protocol with two real WebSocket clients.

## License

MIT — see LICENSE.
