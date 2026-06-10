# The Javalab Relay Protocol, version 1

One relay serves every javalab application. It offers two services over a
single WebSocket connection, namespaced by application id: **pair** (rooms
of two with verbatim line forwarding -- game multiplayer) and **fetch**
(proxied HTTP GET -- for CheerpJ builds, which may only fetch same-origin
resources directly). The relay never interprets application traffic; it is
a wire, not a referee.

This document is the contract a relay server must implement.
`javalabrelay.ReferenceRelayServer` in this repository implements it
exactly and may simply be deployed.

## Transport

- WebSocket (RFC 6455), text frames only. One protocol message per frame.
- Messages are UTF-8, space-delimited: a keyword, then arguments. The
  final argument may contain spaces.
- The public endpoint is expected to be TLS-terminated by a reverse proxy
  (e.g. nginx forwarding `wss://javalab.dconn.dev/relay` to the relay's
  plain-ws port). A plain HTTP request (no `Upgrade`) must be answered
  with a `200` health-check response.

## Session opening

| Direction | Message | Meaning |
|---|---|---|
| client → server | `HELLO <app-id> <version>` | First message, mandatory. `app-id` is lowercase kebab-case (e.g. `seas-of-yore`). |
| server → client | `WELCOME <version>` | The session is open. |

Any service request before `HELLO` is answered with `ERR no-hello ...`.

## Pair service

Rooms are keyed by `<app-id>/<ROOM>`; codes are uppercased by the server.
A room holds exactly two clients.

| Direction | Message | Meaning |
|---|---|---|
| client → server | `OPEN <room>` | Create a room and wait in it. |
| server → client | `OPENED <room>` | Room created; waiting for the peer. |
| client → server | `JOIN <room>` | Join a waiting room. |
| server → both | `PAIRED` | Both occupants present; forwarding active. |
| client → server | `SAY <line>` | Forward `<line>` to the peer, verbatim. |
| server → client | `PEER <line>` | A forwarded line from the peer. |
| client → server | `LEAVE` | Leave (and dissolve) the room. |
| server → client | `PEERLEFT` | The peer left or disconnected; the room is gone. |

Errors: `ERR room-taken`, `ERR no-such-room`, `ERR room-full`,
`ERR not-paired`, each followed by a human-readable detail.

A disconnect is equivalent to `LEAVE`: the survivor receives `PEERLEFT`
and the room is removed.

## Fetch service

| Direction | Message | Meaning |
|---|---|---|
| client → server | `FETCH <req-id> <url>` | Proxy a GET of `<url>`. `req-id` is a client-chosen integer echoed in every response message. |
| server → client | `FETCHHDR <req-id> <status> <content-type>` | Response begun. |
| server → client | `FETCHDATA <req-id> <base64>` | One body chunk (raw chunk size ≤ 6 KiB). |
| server → client | `FETCHEND <req-id>` | Body complete. |
| server → client | `FETCHERR <req-id> <reason>` | The fetch failed. |

### Mandatory guard rails

A fetch endpoint is an open proxy unless constrained. A conforming server
**must**:

- accept only `http` and `https` URLs;
- refuse loopback, private (RFC 1918), link-local, and wildcard
  destination addresses, **re-validating on every redirect hop** (follow
  redirects manually -- automatic following bypasses validation);
- bound redirect count (reference: 5), body size (reference: 2 MiB), and
  connect/read time (reference: 10 s);
- never forward client cookies or credentials.

Operators may additionally enforce a host allowlist; the reference server
leaves that as a deployment decision.

## Frame limits

Implementations must reject frames above 1 MiB and answer `PING` frames
with `PONG`.

## Deployment sketch (javalab)

```
java -cp JavalabRelay.jar javalabrelay.ReferenceRelayServer 8765
```

nginx:

```nginx
location /relay {
    proxy_pass http://127.0.0.1:8765;
    proxy_http_version 1.1;
    proxy_set_header Upgrade $http_upgrade;
    proxy_set_header Connection "Upgrade";
    proxy_read_timeout 1h;   # idle, turn-based connections live long
}
```

CheerpJ pages additionally load `docs/cheerpj-shim.js` (the WebSocket
natives) and launch the app with the `--browser` flag so it selects the
browser transport.
