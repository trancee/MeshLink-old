# BlueZ Kernel Protocols & Management Interface

## HCI Protocol (hci(7))

Host Controller Interface — raw communication with Bluetooth adapters.

```c
#include <sys/socket.h>
#include <bluetooth/bluetooth.h>
#include <bluetooth/hci.h>

int fd = socket(PF_BLUETOOTH, SOCK_RAW, BTPROTO_HCI);
```

### Socket address

```c
struct sockaddr_hci {
    sa_family_t    hci_family;   // AF_BLUETOOTH
    unsigned short hci_dev;       // HCI_DEV_NONE or device index
    unsigned short hci_channel;   // see below
};
```

### HCI Channels

| Channel | Value | Description |
|---------|-------|-------------|
| HCI_CHANNEL_RAW | 0x00 | Raw HCI (legacy) |
| HCI_CHANNEL_USER | 0x01 | Userspace HCI (bypasses kernel stack) |
| HCI_CHANNEL_MONITOR | 0x02 | Monitor HCI traffic (btmon) |
| HCI_CHANNEL_CONTROL | 0x03 | Mgmt interface (bluetoothd) |
| HCI_CHANNEL_LOGGING | 0x04 | Inject log messages |

---

## L2CAP Protocol (l2cap(7))

Logical Link Control and Adaptation Protocol — multiplexed channels over HCI.

```c
int fd = socket(PF_BLUETOOTH, SOCK_SEQPACKET, BTPROTO_L2CAP);

struct sockaddr_l2 {
    sa_family_t    l2_family;       // AF_BLUETOOTH
    unsigned short l2_psm;          // Protocol/Service Multiplexer
    bdaddr_t       l2_bdaddr;       // Remote address
    unsigned short l2_cid;          // Channel ID (fixed channels)
    uint8_t        l2_bdaddr_type;  // BDADDR_BREDR, BDADDR_LE_PUBLIC, BDADDR_LE_RANDOM
};
```

### Socket options (SOL_BLUETOOTH)

| Option | Description |
|--------|-------------|
| BT_SECURITY | Security level: SDP(0), LOW(1), MEDIUM(2, default), HIGH(3), FIPS(4) |
| BT_DEFER_SETUP | Defer connection for profile-level authorization |
| BT_FLUSHABLE | Allow flushing channel data |
| BT_POWER | Force exit sniff mode (FORCE_ACTIVE_ON default) |
| BT_CHANNEL_POLICY | AMP policy: BREDR_ONLY(0), BREDR_PREFERRED(1), AMP_PREFERRED(2) |
| BT_PHY | Supported PHYs bitmask |
| BT_MODE | BASIC(0), ERTM(1), STREAM(2), LE_FLOWCTL(3), EXT_FLOWCTL(4) |

---

## RFCOMM Protocol (rfcomm(7))

Serial port emulation over L2CAP.

```c
int fd = socket(PF_BLUETOOTH, SOCK_STREAM, BTPROTO_RFCOMM);

struct sockaddr_rc {
    sa_family_t    rc_family;    // AF_BLUETOOTH
    bdaddr_t       rc_bdaddr;    // Remote address
    unsigned char  rc_channel;   // RFCOMM channel (1-30)
};
```

---

## SCO Transport (sco(7))

Synchronous Connection-Oriented — voice/audio transport.

```c
int fd = socket(PF_BLUETOOTH, SOCK_SEQPACKET, BTPROTO_SCO);

struct sockaddr_sco {
    sa_family_t sco_family;
    bdaddr_t    sco_bdaddr;
};
```

**SCO options**: BT_VOICE (TRANSPARENT/CVSD_16BIT/TRANSPARENT_16BIT), BT_PKT_STATUS, BT_CODEC

---

## ISO Transport (iso(7)) — since Linux 6.0 [experimental]

Isochronous Channels for LE Audio (Bluetooth 5.2+).

```c
int fd = socket(PF_BLUETOOTH, SOCK_SEQPACKET, BTPROTO_ISO);
```

- **Unicast (CIS)**: connect() with remote address
- **Broadcast Source**: connect() with BDADDR_ANY
- **Broadcast Sink**: bind() to broadcaster address

---

## Management Protocol (mgmt)

Binary protocol on HCI_CHANNEL_CONTROL. Requires CAP_NET_ADMIN.

```c
int fd = socket(PF_BLUETOOTH, SOCK_RAW | SOCK_CLOEXEC | SOCK_NONBLOCK, BTPROTO_HCI);
struct sockaddr_hci addr = { .hci_family = AF_BLUETOOTH, .hci_dev = HCI_DEV_NONE, .hci_channel = HCI_CHANNEL_CONTROL };
bind(fd, (struct sockaddr *)&addr, sizeof(addr));
```

### Packet format (all little-endian)

Commands: `[Command Code (2)] [Controller Index (2)] [Parameter Length (2)] [Parameters...]`
Events: `[Event Code (2)] [Controller Index (2)] [Parameter Length (2)] [Parameters...]`

Controller index 0xFFFF = non-controller (global commands).

### Key commands

| Code | Command | Description |
|------|---------|-------------|
| 0x0001 | Read Version | Get mgmt API version/revision |
| 0x0002 | Read Supported Commands | List supported commands+events |
| 0x0003 | Read Controller Index List | List adapters |
| 0x0004 | Read Controller Info | Address, version, settings, name, class |
| 0x0005 | Set Powered | Power on/off |
| 0x0006 | Set Discoverable | 0=off, 1=general, 2=limited (with timeout) |
| 0x0007 | Set Connectable | Page scan (BR/EDR) / adv type (LE) |
| 0x0008 | Set Fast Connectable | Faster page scan params |
| 0x0009 | Set Bondable | Accept bonding |
| 0x000A | Set Link Security | Security Mode 3 |
| 0x000B | Set SSP | Secure Simple Pairing |
| 0x000C | Set High Speed | Bluetooth High Speed |
| 0x000D | Set Low Energy | Enable/disable LE |
| 0x000E | Set Device Class | Major/minor class |
| 0x000F | Set Local Name | Name + short name |
| 0x0010 | Add UUID | Add to EIR/SDP |
| 0x0011 | Remove UUID | Remove (empty=all) |
| 0x0012 | Load Link Keys | Feed stored BR/EDR keys |
| 0x0013 | Load Long Term Keys | Feed stored LE LTKs |
| 0x0014 | Disconnect | Force disconnect |
| 0x0015 | Get Connections | List connected devices |
| 0x0019 | Pair Device | Initiate pairing |
| 0x001A | Cancel Pair Device | Cancel |
| 0x001B | Unpair Device | Remove all keys |
| 0x0023 | Start Discovery | Begin scanning (address type bitmask) |
| 0x0024 | Stop Discovery | Stop scanning |
| 0x0029 | Set Advertising | 0=off, 1=use connectable setting, 2=force connectable |
| 0x002A | Set BR/EDR | Enable/disable BR/EDR |
| 0x002B | Set Static Address | LE static random address |
| 0x002D | Set Secure Connections | 0=off, 1=on, 2=SC-only |
| 0x002F | Set Privacy | 0=off, 1=always, 2=limited (expose identity when bondable+discoverable) |
| 0x0030 | Load IRKs | Feed identity resolving keys |
| 0x0031 | Get Connection Info | RSSI, TX power |
| 0x0033 | Add Device | Action: 0=bg scan, 1=allow incoming, 2=auto-connect |
| 0x0034 | Remove Device | Remove from action list |
| 0x003A | Start Service Discovery | UUID+RSSI filtered discovery |
| 0x003E | Add Advertising | Add advertising instance (flags, duration, timeout, adv/scan data) |
| 0x003F | Remove Advertising | Remove instance (0=all) |
| 0x0043 | Set Appearance | LE appearance value |
| 0x0044 | Get PHY Configuration | Supported/configurable/selected PHYs |
| 0x0045 | Set PHY Configuration | Set preferred PHYs |
| 0x0046 | Load Blocked Keys | Feed known vulnerable keys |
| 0x0049 | Read Experimental Features | List experimental feature UUIDs |
| 0x004A | Set Experimental Feature | Toggle experimental feature |
| 0x0052 | Add Adv Patterns Monitor | Add advertisement pattern filter |
| 0x0053 | Remove Adv Monitor | Remove (0=all) |
| 0x0054 | Add Extended Adv Params | Extended advertising with intervals/txpower |
| 0x0055 | Add Extended Adv Data | Set data for extended advertising instance |

### Settings bitmask (Read Controller Info)

| Bit | Setting |
|-----|---------|
| 0 | Powered |
| 1 | Connectable |
| 2 | Fast Connectable |
| 3 | Discoverable |
| 4 | Bondable |
| 5 | Link Level Security |
| 6 | SSP |
| 7 | BR/EDR |
| 8 | High Speed |
| 9 | Low Energy |
| 10 | Advertising |
| 11 | Secure Connections |
| 12 | Debug Keys |
| 13 | Privacy |
| 14 | Controller Configuration |
| 15 | Static Address |
| 16 | PHY Configuration |
| 17 | Wideband Speech |
| 18 | Quality Report |

### Key events

| Code | Event | Description |
|------|-------|-------------|
| 0x0001 | Command Complete | Command finished with status+return params |
| 0x0002 | Command Status | Early status (failure = command done) |
| 0x0003 | Controller Error | HCI hardware error |
| 0x0004 | Index Added | New controller |
| 0x0005 | Index Removed | Controller removed |
| 0x0006 | New Settings | Settings changed |
| 0x0009 | New Link Key | BR/EDR key generated (pairing complete) |
| 0x000A | New Long Term Key | LE LTK generated (pairing complete) |
| 0x000B | Device Connected | Baseband connection (address, flags, EIR) |
| 0x000C | Device Disconnected | Connection lost (reason: unspecified/timeout/local/remote/auth/suspend) |
| 0x000D | Connect Failed | Connection attempt failed |
| 0x000E | PIN Code Request | Legacy PIN needed |
| 0x000F | User Confirmation Request | SSP confirm (with confirm_hint) |
| 0x0010 | User Passkey Request | SSP passkey entry |
| 0x0011 | Authentication Failed | Auth failure |
| 0x0012 | Device Found | Discovery result (address, RSSI, flags, EIR) |
| 0x0013 | Discovering | Discovery state changed |
| 0x0017 | Passkey Notify | Display passkey + entered count |
| 0x0018 | New IRK | Identity resolving key |
| 0x0019 | New CSRK | Signature resolving key |
| 0x001C | New Connection Parameter | Peripheral requested params |

### Address types in mgmt

| Value | Type |
|-------|------|
| 0 | BR/EDR |
| 1 | LE Public |
| 2 | LE Random |

### Error codes

| Code | Meaning |
|------|---------|
| 0x00 | Success |
| 0x01 | Unknown Command |
| 0x02 | Not Connected |
| 0x03 | Failed |
| 0x04 | Connect Failed |
| 0x05 | Authentication Failed |
| 0x06 | Not Paired |
| 0x07 | No Resources |
| 0x08 | Timeout |
| 0x09 | Already Connected |
| 0x0A | Busy |
| 0x0B | Rejected |
| 0x0C | Not Supported |
| 0x0D | Invalid Parameters |
| 0x0E | Disconnected |
| 0x0F | Not Powered |
| 0x10 | Cancelled |
| 0x11 | Invalid Index |
| 0x12 | RFKilled |
| 0x13 | Already Paired |
| 0x14 | Permission Denied |

---

## Security Levels

| Level | Name | Description |
|-------|------|-------------|
| 0 | BT_SECURITY_SDP | No security |
| 1 | BT_SECURITY_LOW | Unauthenticated, no encryption required |
| 2 | BT_SECURITY_MEDIUM | Unauthenticated, encryption desired |
| 3 | BT_SECURITY_HIGH | Authenticated, encryption required |
| 4 | BT_SECURITY_FIPS | P-256 authenticated, encryption required |

---

## D-Bus Error Codes

- `org.bluez.Error.Failed` — General failure
- `org.bluez.Error.InvalidArguments` — Bad parameters
- `org.bluez.Error.NotReady` — Adapter not powered
- `org.bluez.Error.NotSupported` — Feature not available
- `org.bluez.Error.NotConnected` — Device not connected
- `org.bluez.Error.AlreadyConnected` — Already connected
- `org.bluez.Error.InProgress` — Operation in progress
- `org.bluez.Error.NotAuthorized` — Authorization required
- `org.bluez.Error.NotPermitted` — Operation not permitted
- `org.bluez.Error.DoesNotExist` — Object not found
- `org.bluez.Error.AlreadyExists` — Already registered
- `org.bluez.Error.InvalidOffset` — Invalid offset for read/write
- `org.bluez.Error.InvalidValueLength` — Invalid value length
- `org.bluez.Error.AuthenticationFailed` / `Canceled` / `Rejected` / `Timeout` — Pairing errors
