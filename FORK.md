# qWDTT Fork

This fork starts from upstream stable `a296c57` (qWDTT 1.4.4). Its package is
`net.qwdtt.client.fork`, shown as **qWDTT Fork**. Releases and in-app update checks
use [this fork](https://github.com/avanturist888/proxy-turn-vk-android/releases).
It installs alongside upstream; it cannot update an APK signed by another key.

## Migration and Android settings

1. Export connection profiles from the old app, then import them into the fork.
   Keep the original app and its data until the fork works. Profile files contain
   connection secrets; keep them private. Account login and global settings may
   need to be configured separately.
2. Connect once and grant Android VPN permission. Verify a working saved server.
3. Open **Exceptions → Android VPN settings**, select **qWDTT Fork**, and enable
   **Always-on VPN** and **Block connections without VPN**. Only Android/the user
   can grant this system policy; installing the app alone does not enable it.
4. With these settings, apps wait during recovery instead of falling back to the
   mobile/Wi-Fi connection. System always-on starts try saved servers in order.
   A manual connection is also supervised: its exact parameters are tried first,
   followed by saved profiles after the selected profile, wrapping to the start.
   Enabling always-on on an already connected VPN retains this recovery loop.

By default, all application IPv4, IPv6 and DNS traffic enters the VPN. Imported
app/site exclusions are ignored until **Allow selected exclusions directly** is
explicitly enabled. There is no automatic Russian-site classification. Optional
site rules use the existing IPv4 route exclusions; IPv6 stays captured. Excluded
apps can use the direct network only when Android lockdown is disabled. Disabling
lockdown also weakens protection during VPN outages; always-on alone is not a
kill switch. Domain rules can affect unrelated domains sharing an IP address.

IPv6 cannot fall back directly outside the VPN even with an IPv4-only server.
In full-tunnel mode (`0.0.0.0/0` on a single peer), Android's `VpnService` /
WireGuard `GoBackend` blocks `AF_INET6` natively without synthetic blackhole
routes so apps fail over to IPv4 immediately (`ENETUNREACH`), and IPv4-only
WireGuard MTU is capped at 1228 bytes (1200 B IPv4 UDP payload, meeting the
RFC 9000 QUIC minimum while keeping outer TURN frames under 1400 B even over
464XLAT; Chromium/Cronet QUIC Initial packets of 1250 B payload fall back to
TCP). When IPv4 site exclusions split `0.0.0.0/0`, synthetic `::/0` capture
(`MTU >= 1280`) is retained so IPv6 still does not leak directly. Android
platform traffic has system-defined VPN exceptions; this is application traffic
protection, not a claim that every packet emitted by the operating system is
inside the tunnel.
VPN transport/control sockets (VK/TURN, transport DNS/DoH, WireGuard loopback)
must reach the underlying network to build the tunnel. These narrowly protected
sockets do not exclude the app's or VK's entire UID from VPN.

Account sign-in, account TURN renewal and CAPTCHA use Android WebView, whose
individual sockets cannot be protected by this app. During these control flows
the fork temporarily releases an existing WireGuard interface, keeps Android's
lockdown policy enabled, and restores the saved interface afterwards. Android
permits the VPN application's own UID to bootstrap while ordinary apps remain
blocked by lockdown. This interval therefore requires **Block connections without
VPN** for fail-closed behavior; without it, other apps can use the direct network.
Normal anonymous recovery keeps the interface when no WebView is needed. An
advisory application DNS probe cannot veto transport startup: the protected Go
resolver makes the actual bootstrap queries. Control flows and network recovery
are serialized, and Stop prevents a stale flow from restoring the old interface.

Account TURN joins first try VK's HTTP API with the WebView session cookies
(about one second per link, up to four links in parallel) and fall back to the
WebView flow when the session, token or API response is unusable. These HTTP
requests and their bounded direct-UDP DNS fallback are ordinary application
sockets: they run inside the same control interval as WebView, so they use the
underlying network then, and the tunnel when called while the VPN is up. They
are not protected individually and are bounded by per-call timeouts.

Account mode uses up to 10 call links with a per-link stream count (default 8,
maximum 10, VK's relay quota being per link); the Go client runs one worker
group per link. Anonymous mode keeps the total-stream setting (up to 108).

## Recovery

Network/address changes restart the outer transport while retaining the VPN
interface where possible. TCP checks bind explicitly to the current Android VPN
network and reject a missing/changed VPN, so the VPN owner's underlay exemption
cannot produce a false success. These checks detect a dead path
even if local statistics keep arriving. Two failed checks trigger recovery;
success clears the failure streak. Repeated failures are rate limited. Recovery
does not require Android's Internet-validation probe to succeed, and continues
with the screen off. Unattended attempts have a hard 60-second limit and control
WebViews a 20-second limit. The first explicit connection allows up to 180 seconds
overall and 120 seconds for interactive sign-in. Deadlines never extend while
CAPTCHA or account login repeats. Established sessions also abandon stalled
control/reconnect work within these unattended limits and try the next server.
The list is retried after a 60-second cooldown; automatic attempts do not keep
opening interactive sign-in or manual CAPTCHA. Wrong credentials need correction.

Stop revokes the current session before cancelling work. The next attempt waits
for its predecessor's teardown; buffered output and delayed callbacks retain the
process/session identity that produced them. Warmed VPN services are released
even when startup fails before an interface exists. Sticky restarts resume only
a persisted connection request or Android's system always-on request; explicit
Stop clears the persisted request.

Settings reloads retain their source configuration and session identity; terminal
teardown cancels and joins them before closing WireGuard. Internal service warmup
does not request a connection, even when Android always-on is enabled. A newly
accepted manual command retires the previous recovery loop before loading settings.
Manual parameters are tried first, followed by every saved candidate: matching only
a host/password does not remove a saved profile with different ports or hashes.
Reader retirement includes its control-flow children and captured subprocess;
replacement publication waits for them before reusing the VPN. Applying a saved
profile commits connection fields, encrypted password and selected identity in
one settings transaction, including when recovery is cancelled.

Network availability belongs to the requested connection, not to the lifetime
of its subprocess. The same recovery loop waits while offline and starts a fresh
attempt after network loss/return, including during server cooldown. Terminal
Stop clears reconnect and retained-VPN state before retiring old jobs. Transport
sockets are individually protected; Android selects the physical network without
an application-level Wi-Fi preference or a process-wide network binding.
Bootstrap does not require validation under lockdown. A healthy VPN stays up
through unrelated network changes; VPN reachability detects a broken path.
Stabilization has a fixed delay rather than waiting for every network to settle.
Requested connection state keeps Stop available while offline or retrying.
This does not bypass the VPN for other application sockets.

When an entry fails while the device is online, the log says which entry failed,
why, and where recovery goes next. Saved servers are tried in list order;
profiles without an address or password are skipped.

## Shared transport core

`go_client/wdttcore` is generated from a shared core and must not be edited here.
`go_client` itself is a thin shell: command-line flags, the stdin/stdout protocol
with the app, DNS, socket protection, TUN handover and the userspace SOCKS mode.

- `-diagnose-chain` checks network, DNS, VK TURN credentials and the entry
  without starting a tunnel or binding a device, and prints a JSON report.
  `-diagnose-exit host:port` adds an exit check, through a running tunnel when
  `-diagnose-socks` is given.
- `-remote-config-verify` / `-remote-config-apply` accept a config signed with
  Ed25519, reject expired and older ones, and print JSON without secret values.
- `-failover-config` (only with `-mode socks`) keeps one local SOCKS5 port while
  switching VK entries and, when none works, an external SOCKS5 endpoint. In VPN
  modes the app owns the TUN, so it switches saved profiles instead. With a
  fallback configured, a silent outage of every entry reaches it within 20 s.

In the app, the check icon on the log tab diagnoses the current connection.
**Settings → Signed config** updates entries and call links from an HTTPS file;
passwords never come from that file, they are taken from profiles on the device.
It refreshes on the subscription schedule, also during a long session. Entries
deleted on the device come back only after a manual refresh.

## Integration and validation

The old `network-recovery` branch is retained, including its previous fixes.
This branch uses the modern stable transport and keeps the relevant recovery
invariants: real downlink activity, no screen-off recovery gate, no dependence
on validated connectivity, and preserved VPN during transport recovery. It does
not require a new server PONG protocol. New upstream work should be fetched and
reviewed against these invariants before merging; stable releases are the base.

Build on Linux with Java 17, Android SDK 35, an installed Android NDK
(`ANDROID_NDK_HOME`), and Go as declared by `go_client/go.mod`:

```sh
cd go_client && go test ./... && cd ..
./gradlew -PtargetAbis=arm64-v8a testDebugUnitTest assembleRelease
```

Tests use synthetic recovery inputs and a local Unix descriptor-passing fixture;
they do not read profiles or connect to a real VPN. APKs must retain the fork's
signing key between releases. Before trusting a release, device checks must
cover always-on after reboot/process death, saved-server fallback, mobile/Wi-Fi
switches, a period without coverage and recovery with the screen off, plus DNS
and IPv6 egress and lockdown while transport is down. A successful build does
not establish those device results or compatibility with a particular server.
