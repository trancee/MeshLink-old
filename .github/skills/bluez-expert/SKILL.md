---
name: bluez-expert
description: Expert guidance on BlueZ, the Linux Bluetooth stack. Covers D-Bus APIs (Adapter, Device, GATT, Media, LEAdvertising, Profile, Network, OBEX, Mesh), bluetoothctl commands, kernel protocols (HCI, L2CAP, RFCOMM, SCO, ISO), mgmt protocol, settings storage, and troubleshooting. Use when user asks about Bluetooth on Linux, BlueZ, bluetoothctl, BLE/GATT programming, Bluetooth pairing, A2DP/HFP audio, LE advertising, Bluetooth mesh, or D-Bus Bluetooth APIs.
---

# BlueZ Expert

## Architecture overview

BlueZ is the official Linux Bluetooth stack. Key components:

- **bluetoothd** — main daemon, exposes D-Bus API on `org.bluez`
- **bluetoothctl** — interactive CLI tool
- **btmon** — HCI traffic monitor
- **btmgmt** — management interface tool
- **obexd** — OBEX daemon for file transfer, phonebook, messages
- **bluetooth-meshd** — Bluetooth Mesh daemon on `org.bluez.mesh`

## D-Bus object hierarchy

```
/org/bluez
├── /org/bluez/hci0                    → Adapter1, Media1, GattManager1, LEAdvertisingManager1
│   ├── /org/bluez/hci0/dev_XX_XX...   → Device1, GattService1, Network1, MediaControl1, Battery1
│   │   ├── /service0                  → GattService1
│   │   │   ├── /char0                 → GattCharacteristic1
│   │   │   │   └── /desc0            → GattDescriptor1
│   │   │   └── /char1
│   │   ├── /player0                   → MediaPlayer1
│   │   ├── /fd0                       → MediaTransport1
│   │   └── /sep0                      → MediaEndpoint1
│   └── /org/bluez/hci0/set_XX        → DeviceSet1
```

## Quick reference

| Task | D-Bus Interface | bluetoothctl |
|------|----------------|--------------|
| Scan | Adapter1.StartDiscovery | `scan on` |
| Connect | Device1.Connect | `connect XX:XX:...` |
| Pair | Device1.Pair | `pair XX:XX:...` |
| GATT read | GattCharacteristic1.ReadValue | `gatt.read` |
| GATT notify | GattCharacteristic1.StartNotify | `gatt.notify on` |
| Register GATT server | GattManager1.RegisterApplication | `gatt.register-application` |
| LE advertise | LEAdvertisingManager1.RegisterAdvertisement | `advertise on` |
| Audio stream | MediaTransport1.Acquire | `transport.acquire` |
| Custom profile | ProfileManager1.RegisterProfile | — |

## Detailed references

- [DBUS-API.md](DBUS-API.md) — All D-Bus interfaces (Adapter, Device, Agent, GATT, Media, LE Advertising, Profile, Network, Battery, OBEX, Mesh, etc.)
- [PROTOCOLS.md](PROTOCOLS.md) — Kernel socket protocols (HCI, L2CAP, RFCOMM, SCO, ISO), mgmt protocol, and socket options
- [TOOLS-AND-STORAGE.md](TOOLS-AND-STORAGE.md) — bluetoothctl subcommands, btmon, btmgmt, settings storage format, supported features
- [BEST-PRACTICES.md](BEST-PRACTICES.md) — D-Bus usage patterns, discovery, GATT, advertising, audio, error handling, debugging, common pitfalls

## Common workflows

### Scan and connect (D-Bus, Python)

```python
import dbus
bus = dbus.SystemBus()
adapter = dbus.Interface(bus.get_object("org.bluez", "/org/bluez/hci0"), "org.bluez.Adapter1")
adapter.StartDiscovery()
device = dbus.Interface(bus.get_object("org.bluez", "/org/bluez/hci0/dev_XX_XX_XX_XX_XX_XX"), "org.bluez.Device1")
device.Connect()
```

### GATT server: Implement ObjectManager → expose GattService1/Characteristic1/Descriptor1 → call GattManager1.RegisterApplication

### Custom profile: ProfileManager1.RegisterProfile(path, uuid, {Channel, PSM, ...})

### LE advertising: Implement LEAdvertisement1 → call LEAdvertisingManager1.RegisterAdvertisement

### Pairing agent: Implement Agent1 → AgentManager1.RegisterAgent → RequestDefaultAgent

## Troubleshooting

- **No adapter**: Check `rfkill list`, `systemctl status bluetooth`, `hciconfig`
- **Can't discover**: Ensure `Powered=true`, call `StartDiscovery()`
- **Pairing fails**: Check agent is registered, security level sufficient
- **GATT not visible**: Ensure `ServicesResolved=true` on Device before accessing services
- **Audio issues**: Check MediaTransport state transitions: idle → pending → active
- **Permission denied**: bluetoothd PolicyKit policies, or run as root for btmgmt

## Storage

Config: `/var/lib/bluetooth/<adapter-addr>/`
- `settings` — adapter config
- `<device-addr>/info` — pairing keys, trust, device class
- `<device-addr>/attributes` — cached GATT database
- `cache/<device-addr>` — device name, SDP records
