# EtherMesh

EtherMesh is an Android fork of [Syncthing](https://syncthing.net/) that uses a shared folder as a transport layer for small peer-to-peer apps. Everything runs over Syncthing's normal file sync — no central server, no custom backend, no extra daemon to maintain.

The app uses the **LinkThing** convention internally: messages, profiles, acknowledgments, and app state are plain files dropped into the shared `EtherMesh` folder (`ethermesh-default-folder`).

## What's in the app

- **Syncthing core**: Manage folders, devices, run conditions (Wi-Fi SSID, battery, charging, schedules), and open the bundled Web UI when needed.
- **Mesh chat & encrypted mail**: Global chat across connected peers plus direct encrypted messages, replies, attachments, audio clips, and delivery acks.
- **File vault**: Browse shared files separately from internal protocol files, with a built-in text/markdown editor.
- **Calendar & Chess**: Basic offline-first `.cal` events and `.chess` game state synced as files.
- **Pairing & discovery**: QR code and NFC pairing, Syncthing local discovery, and UDP unicast probes for Android Wi-Fi hotspots where multicast is often dropped.
- **Network view & graph**: See active contacts, nodes still syncing metadata, and always-on infrastructure relays.

## Folder layout (LinkThing)

Inside the shared `EtherMesh` folder, protocol files follow simple naming rules:

- `{timestamp}_{device_id}.msg` — global chat message
- `{timestamp}_{device_id}_{reply_ts}_{reply_device_id}.msg` — reply
- `{timestamp}_{sender_id}_{recipient_id}.mail` — encrypted direct message
- `{timestamp}_{sender_id}_{receiver_id}.ack` — delivery receipt
- `{node_a}_{node_b}.net` — mesh topology beacon
- `.linkthing/peers/{device_id}.json` — EtherMesh presence record

## Using plain Syncthing nodes as relays

You can add a vanilla Syncthing instance (VPS, NAS, Raspberry Pi) as an always-on storage/introducer node without installing anything extra on it.

The rule is simple: **if a device doesn't declare itself, it's treated as infrastructure.**

- Each EtherMesh client writes its own immutable presence file at `.linkthing/peers/<DEVICE_ID>.json`:

```json
{
  "schemaVersion": 1,
  "deviceId": "AAAAAAA-BBBBBBB-CCCCCCC-DDDDDDD-EEEEEEE-FFFFFFF-GGGGGGG-HHHHHHH",
  "displayName": "Mario Rossi",
  "timestamp": 1735642800000,
  "capabilities": ["chat", "mail", "vault", "calendar", "chess"],
  "appVersion": "1.0.3",
  "ext": {}
}
```

- A peer starts in `UNKNOWN` while its initial index sync runs.
- Once the initial sync finishes with no presence file found (after a short warm-up window), it moves to `INFRASTRUCTURE`. It still relays and stores files, including when configured as *Untrusted* or *Introducer*, but it is hidden from contacts, online user counts, and app invites.
- As soon as a valid `.linkthing/peers/<DEVICE_ID>.json` appears on disk, that peer is promoted immediately to `ACTIVE_PEER`.

Because each device only writes its own file and only rewrites it when identity metadata changes, there are no write conflicts and minimal sync noise.

## Getting started

1. Install the APK on two or more Android devices (or pair one with a regular Syncthing node).
2. Finish the onboarding wizard to grant notification, location, camera, and battery-exemption permissions and generate your Syncthing keys.
3. Open your QR code on one device and scan it from the other, or tap phones with NFC.
4. Once devices connect and finish the initial sync, active EtherMesh peers appear under contacts while standard Syncthing nodes show up under the diagnostics relay section.

## Building

Open the project in Android Studio or run:

```bash
./gradlew :app:assembleDebug :app:testDebugUnitTest
```

The native Syncthing binary (`libsyncthingnative.so`) is bundled under `app/src/main/jniLibs`.

## Contributing

Issues and pull requests are welcome, whether for UI fixes, transport improvements, or new file-based apps on top of LinkThing.

---

*EtherMesh is an independent fork of the syncthing-android community app.*
