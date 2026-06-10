# Deploying the javalab relay (agent handoff)

Instructions for an agent setting up the relay on the javalab server.
Audience: an agent with shell access to the Linux box that serves
`javalab.dconn.dev`. The operator (Dylan) supplies the JARs over SFTP;
your job is everything after they land: directory layout, a unified
systemd runner for the relay and the site together, the nginx wiring,
and verification.

## What you are deploying

`JavalabRelay.jar` contains `javalabrelay.ReferenceRelayServer`, a
dependency-free (core JDK, Java 8+) WebSocket relay implementing
[PROTOCOL.md](../PROTOCOL.md). It serves two purposes for the CheerpJ
apps on the site:

- **pair** — rooms that forward lines between two players (Seas of
  Yore online multiplayer);
- **fetch** — a guarded HTTP GET proxy (SiteSelector's cross-origin
  browsing).

It listens on a plain-WS port (default **8765**) and expects nginx to
terminate TLS at `wss://javalab.dconn.dev/relay`. Any plain HTTP
request to it answers `JavalabRelay OK` (a health check).

## 0. Discover before changing

- Find how the site is currently served (`nginx -T | less`, look for
  the `javalab.dconn.dev` server block). The site is most likely
  static files + CheerpJ; note the root directory.
- Find whether any process already serves the site beyond nginx
  (`systemctl list-units 'javalab*'`, `ss -ltnp`). If the site is
  purely static, the "site half" of the unified runner is nginx
  itself and the site service below should be SKIPPED — do not invent
  a redundant process. Adapt; do not assume.
- Confirm a JRE: `java -version` (8 or newer). If absent:
  `sudo apt-get install -y default-jre-headless` (Debian/Ubuntu).

## 1. Layout and user

```sh
sudo useradd --system --home /opt/javalab --shell /usr/sbin/nologin javalab || true
sudo mkdir -p /opt/javalab/relay
# operator uploads JavalabRelay.jar here via SFTP:
#   /opt/javalab/relay/JavalabRelay.jar
sudo chown -R javalab:javalab /opt/javalab
```

App JARs (SeasOfYore.jar, SiteSelector.jar, JavalabRelay.jar for the
CheerpJ classpath, etc.) go wherever the site's existing CheerpJ pages
load them from — match the existing convention found in step 0.

## 2. The unified runner: a systemd target

One `javalab.target` groups the pieces so a single
`systemctl start|stop|restart javalab.target` governs the whole
deployment.

`/etc/systemd/system/javalab-relay.service`:

```ini
[Unit]
Description=Javalab relay (pair + fetch services)
After=network-online.target
Wants=network-online.target
PartOf=javalab.target

[Service]
Type=simple
User=javalab
Group=javalab
ExecStart=/usr/bin/java -cp /opt/javalab/relay/JavalabRelay.jar javalabrelay.ReferenceRelayServer 8765
Restart=always
RestartSec=3

# hardening: the relay needs the network and nothing else
NoNewPrivileges=yes
ProtectSystem=strict
ProtectHome=yes
PrivateTmp=yes
ReadWritePaths=

[Install]
WantedBy=javalab.target
```

`/etc/systemd/system/javalab.target`:

```ini
[Unit]
Description=Javalab: site and relay
Wants=javalab-relay.service
# If step 0 found a real site-serving process, write it a service with
# PartOf=javalab.target and add it to Wants= here. If nginx serves the
# site statically, nginx is managed by its own unit and nothing is
# added -- the target then governs the relay, and nginx as usual.

[Install]
WantedBy=multi-user.target
```

Enable and start:

```sh
sudo systemctl daemon-reload
sudo systemctl enable --now javalab.target
systemctl status javalab-relay --no-pager
```

The relay's stdout (one line per lifecycle event) lands in
`journalctl -u javalab-relay`.

**Never pass `--allow-private` in production.** It disables the SSRF
guard on the fetch proxy and exists only for development.

## 3. nginx

Inside the existing `javalab.dconn.dev` TLS server block:

```nginx
location /relay {
    proxy_pass http://127.0.0.1:8765;
    proxy_http_version 1.1;
    proxy_set_header Upgrade $http_upgrade;
    proxy_set_header Connection "Upgrade";
    proxy_read_timeout 1h;   # idle, turn-based connections live long
    proxy_send_timeout 1h;
}
```

```sh
sudo nginx -t && sudo systemctl reload nginx
```

Then keep port 8765 private: the relay binds all interfaces, so block
external access (e.g. `sudo ufw deny 8765`, or an equivalent rule in
whatever firewall step 0 found) — only nginx should reach it.

## 4. CheerpJ page wiring

For each app page that uses the relay (Seas of Yore, SiteSelector):

1. Serve `cheerpj-shim.js` (from this repo's `docs/`) alongside the
   page and register its natives:
   ```js
   await cheerpjInit({ natives: javalabRelayNatives });
   ```
2. Put `JavalabRelay.jar` on the app's CheerpJ classpath next to the
   app jar.
3. Launch with the browser flag so the app picks the browser
   transport:
   ```js
   await cheerpjRunMain("seasofyore.SeasOfYore",
       "/app/SeasOfYore.jar:/app/JavalabRelay.jar", "--browser");
   ```
4. The apps default to `wss://javalab.dconn.dev/relay`. To point
   elsewhere, set the property at init:
   ```js
   await cheerpjInit({ natives: javalabRelayNatives,
       javaProperties: ["javalab.relay.uri=wss://example.org/relay"] });
   ```

## 5. Verify (do not skip)

1. Health: `curl -s https://javalab.dconn.dev/relay` →
   `JavalabRelay OK`.
2. WebSocket upgrade, from any browser console:
   ```js
   const s = new WebSocket("wss://javalab.dconn.dev/relay");
   s.onopen = () => { s.send("HELLO smoke 1"); };
   s.onmessage = (e) => console.log(e.data);   // expect: WELCOME 1
   ```
3. Pairing end-to-end: open the Seas of Yore page in two browser
   tabs (or one tab + one desktop jar run with
   `-Djavalab.relay.uri=wss://javalab.dconn.dev/relay`), Host via
   Relay in one, join by room code in the other, and exchange a chat
   line.
4. Fetch service: load the SiteSelector page (launched with
   `--browser`) and open `https://wikipedia.org` — body should render.
5. Restart resilience: `sudo systemctl restart javalab.target`, then
   repeat check 1.

## 6. Updating later

The operator SFTPs a new `JavalabRelay.jar` (and/or app jars) over the
old ones, then:

```sh
sudo systemctl restart javalab.target
```

Protocol changes are versioned in the HELLO exchange; the server
answers `WELCOME <version>`. Keep server and client libraries from the
same repo revision unless PROTOCOL.md says otherwise.
