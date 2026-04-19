# BlueZ Tools, bluetoothctl & Storage

## bluetoothctl

Interactive CLI for BlueZ. Launch: `bluetoothctl`

### Core commands

| Command | Description |
|---------|-------------|
| `list` | List adapters |
| `show [ctrl]` | Show adapter info |
| `select <ctrl>` | Select default adapter |
| `power <on/off>` | Power adapter |
| `pairable <on/off>` | Set pairable mode |
| `discoverable <on/off>` | Set discoverable |
| `discoverable-timeout [value]` | Set timeout |
| `system-alias <name>` | Set adapter alias |
| `agent <on/off/capability>` | Configure pairing agent |
| `default-agent` | Set as default agent |
| `devices [Keyword]` | List known devices |
| `paired-devices` | List paired devices |
| `info [dev]` | Show device info |
| `connect <dev> [uuid]` | Connect to device |
| `disconnect [dev] [uuid]` | Disconnect |
| `pair [dev]` | Pair with device |
| `trust [dev]` | Trust device |
| `block [dev]` | Block device |
| `remove <dev>` | Remove device |

### Scan submenu (`scan`)

| Command | Description |
|---------|-------------|
| `on/off/bredr/le` | Start/stop scan |
| `uuids [all/uuid ...]` | Filter by UUIDs |
| `rssi [value]` | Set RSSI threshold |
| `transport [auto/bredr/le]` | Set transport filter |
| `duplicate-data [on/off]` | Toggle duplicate detection |
| `pattern [value]` | Address/name prefix pattern |
| `clear [filter]` | Clear filters |

### GATT submenu (`gatt`)

| Command | Description |
|---------|-------------|
| `list-attributes [dev/UUID]` | List GATT attributes |
| `select-attribute <attribute/UUID>` | Select attribute |
| `read [offset]` | Read characteristic/descriptor |
| `write <data=xx xx ...> [offset] [type]` | Write value |
| `acquire-write` | Get write fd |
| `acquire-notify` | Get notify fd |
| `notify <on/off>` | Toggle notifications |
| `register-application [UUID ...]` | Register GATT server |
| `register-service <UUID>` | Register service |
| `register-characteristic <UUID> <Flags>` | Register characteristic |
| `register-descriptor <UUID> <Flags>` | Register descriptor |

### Advertise submenu (`advertise`)

| Command | Description |
|---------|-------------|
| `<on/off/type>` | Toggle advertising |
| `name [on/off/name]` | Set local name |
| `appearance <value>` | Set appearance |
| `uuids [uuid ...]` | Set service UUIDs |
| `service [uuid] [data]` | Set service data |
| `manufacturer [id] [data]` | Set manufacturer data |
| `discoverable [on/off]` | Set discoverable flag |
| `tx-power [on/off]` | Include TX power |
| `timeout [seconds]` | Ad lifetime |
| `secondary [1M/2M/Coded]` | Secondary channel |
| `min [milliseconds]` | Min interval |
| `max [milliseconds]` | Max interval |

### Player submenu (`player`)

Play, Pause, Stop, Next, Previous, FastForward, Rewind, equalizer, repeat, shuffle, scan, show

### Transport submenu (`transport`)

list, show, acquire, release, select, unselect, volume

---

## btmon

HCI traffic monitor. Essential for debugging.

```bash
btmon                    # Live monitoring
btmon -w trace.btsnoop   # Write to file
btmon -r trace.btsnoop   # Read from file
btmon -a                 # Analyze all fields
btmon -T                 # Show timestamps
```

---

## btmgmt

Direct management interface tool:

```bash
btmgmt info                    # Show adapter info
btmgmt power on/off            # Power control
btmgmt find                    # Start discovery
btmgmt pair -c <cap> <addr>    # Pair with device
btmgmt unpair <addr>           # Unpair
btmgmt name <name>             # Set local name
btmgmt class <major> <minor>   # Set device class
btmgmt le on/off               # Toggle LE
btmgmt bredr on/off            # Toggle BR/EDR
btmgmt ssp on/off              # Toggle SSP
btmgmt advertising on/off      # Toggle advertising
btmgmt phy                     # Show/set PHY config
```

---

## Settings Storage

**Root**: `/var/lib/bluetooth/`

### Directory structure

```
/var/lib/bluetooth/
├── addresses                          # Static address assignments (optional)
└── <adapter-addr>/
    ├── settings                       # Adapter config
    ├── attributes                     # Local LE service attributes
    ├── admin_policy_settings          # Service allowlist
    ├── cache/
    │   └── <remote-addr>             # Name, SDP records, GATT cache, endpoints
    └── <remote-addr>/
        ├── info                       # Device info (see below)
        ├── attributes                 # Remote GATT database
        └── ccc                        # Client Characteristic Configuration
```

### Adapter settings file

```ini
[General]
Alias=My PC
Discoverable=false
Pairable=true
DiscoverableTimeout=0
PairableTimeout=0
```

### Device info file sections

**[General]**: Name, Alias, Class (hex), Appearance (hex), SupportedTechnologies (BR/EDR;LE), AddressType (static/public), Trusted, Blocked, Services (UUID list)

**[DeviceID]**: Source, Vendor, Product, Version

**[LinkKey]**: Key (hex), Type (0-8), PINLength

Key types: 0=Combination, 1=Local Unit, 2=Remote Unit, 3=Debug Combination, 4=Unauth P-192, 5=Auth P-192, 6=Changed Combination, 7=Unauth P-256, 8=Auth P-256

**[LongTermKey]** / **[PeripheralLongTermKey]**: Key, Authenticated, EncSize, EDiv, Rand

**[ConnectionParameters]**: MinInterval, MaxInterval, Latency, Timeout

**[LocalSignatureKey]** / **[RemoteSignatureKey]**: Key, Counter, Authenticated

**[ServiceChanged]**: CCC_LE, CCC_BR/EDR

### Cache file sections

**[General]**: Name, ShortName

**[ServiceRecords]**: `0xHANDLE = <hex SDP record>`

**[Attributes]**: GATT database in compact format:
- `2800:end_handle:uuid` — Primary service
- `2801:end_handle:uuid` — Secondary service
- `2802:start_handle:end_handle:uuid` — Included service
- `2803:value_handle:properties:uuid` — Characteristic
- `value:uuid` or `uuid` — Descriptor

**[Endpoints]**: A2DP endpoints `<type>:<codec>:<delay_reporting>::<capabilities>`; `LastUsed:<local_seid>:<remote_seid>`

**[NameResolving]**: FailedTime

### CCC file format

Group name = CCC attribute handle (decimal). Each group contains `Value` = hex-encoded CCC descriptor value.

### Admin policy file

```ini
[General]
ServiceAllowlist=
```
