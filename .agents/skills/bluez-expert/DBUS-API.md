# BlueZ D-Bus API Reference

## org.bluez.Adapter1

**Path**: `/org/bluez/{hci0,hci1,...}`

### Methods

| Method | Description |
|--------|-------------|
| `StartDiscovery()` | Begin scanning for devices (inquiry + LE scan) |
| `StopDiscovery()` | Stop scanning (shared between all sessions) |
| `RemoveDevice(object)` | Remove device and cached bonding info |
| `SetDiscoveryFilter(dict)` | Filter by UUIDs, RSSI, Pathloss, Transport (auto/bredr/le), Pattern, DuplicateData, Discoverable, AutoConnect |
| `GetDiscoveryFilters()` | List available filter names |
| `ConnectDevice(dict)` [experimental] | Connect without discovery (Address + AddressType) |

### Properties

| Property | Type | Access | Description |
|----------|------|--------|-------------|
| Address | string | ro | Adapter BD_ADDR |
| AddressType | string | ro | "public" or "random" |
| Name | string | ro | System name (pretty hostname) |
| Alias | string | rw | Friendly name (overrides Name) |
| Class | uint32 | ro | Bluetooth class of device |
| Powered | boolean | rw | On/off (not persistent across restarts) |
| Discoverable | boolean | rw | Visible to other devices (default: false) |
| DiscoverableTimeout | uint32 | rw | Seconds before auto-disable (default: 180, 0=forever) |
| Pairable | boolean | rw | Accept pairing requests (default: true) |
| PairableTimeout | uint32 | rw | Seconds (0=forever) |
| Discovering | boolean | ro | Discovery in progress |
| UUIDs | array{string} | ro | Available local service UUIDs |
| Modalias | string | ro | Device ID in modalias format |
| Roles | array{string} | ro | "central", "peripheral", "central-peripheral" |
| ExperimentalFeatures | array{string} | ro | Enabled experimental feature UUIDs |

---

## org.bluez.Device1

**Path**: `/org/bluez/{hci0,...}/dev_{BDADDR}`

### Methods

| Method | Description |
|--------|-------------|
| `Connect()` | Connect all auto-connectable profiles. For dual-mode: connects disconnected bearer, bonded bearer first, then last-used |
| `Disconnect()` | Disconnect all profiles + terminate ACL. Disables incoming for non-trusted LE |
| `ConnectProfile(uuid)` | Connect specific profile by UUID |
| `DisconnectProfile(uuid)` | Disconnect specific profile |
| `Pair()` | Initiate pairing + service discovery |
| `CancelPairing()` | Cancel ongoing pairing |

### Properties

| Property | Type | Access | Description |
|----------|------|--------|-------------|
| Address | string | ro | Remote BD_ADDR |
| AddressType | string | ro | "public" or "random" |
| Name | string | ro | Remote Bluetooth name |
| Alias | string | rw | User-friendly name (falls back to Name) |
| Class | uint32 | ro | Class of device |
| Appearance | uint16 | ro | GAP appearance |
| UUIDs | array{string} | ro | Remote service UUIDs |
| Paired | boolean | ro | Pairing info exchanged |
| Bonded | boolean | ro | Pairing info persisted |
| Connected | boolean | ro | Currently connected |
| Trusted | boolean | rw | Trusted device flag |
| Blocked | boolean | rw | Reject incoming connections |
| WakeAllowed | boolean | rw | Can wake host from suspend |
| Adapter | object | ro | Parent adapter path |
| LegacyPairing | boolean | ro | Pre-2.1 pairing only |
| RSSI | int16 | ro | Signal strength |
| TxPower | int16 | ro | Transmitted power level |
| ManufacturerData | dict | ro | Keys=manufacturer ID, values=bytes |
| ServiceData | dict | ro | Keys=UUID string, values=bytes |
| ServicesResolved | bool | ro | GATT discovery complete |
| AdvertisingData | dict | ro | AD type → byte array [experimental] |
| AdvertisingFlags | array{byte} | ro | AD flags [experimental] |

---

## org.bluez.AgentManager1

**Path**: `/org/bluez`

| Method | Description |
|--------|-------------|
| `RegisterAgent(object, capability)` | Register pairing agent. Capabilities: "DisplayOnly", "DisplayYesNo", "KeyboardOnly", "NoInputNoOutput", "KeyboardDisplay" |
| `UnregisterAgent(object)` | Unregister agent |
| `RequestDefaultAgent(object)` | Make this the default agent |

## org.bluez.Agent1

Implement on your own object path:

| Method | Description |
|--------|-------------|
| `Release()` | Agent unregistered |
| `RequestPinCode(device) → string` | Return PIN (1-16 alphanumeric chars) for legacy pairing |
| `DisplayPinCode(device, pincode)` | Show PIN to user (always 6-digit zero-padded) |
| `RequestPasskey(device) → uint32` | Enter passkey (0-999999) |
| `DisplayPasskey(device, passkey, entered)` | Show passkey + entered count (called multiple times) |
| `RequestConfirmation(device, passkey)` | Confirm passkey match (return empty or error) |
| `RequestAuthorization(device)` | Authorize incoming just-works pairing |
| `AuthorizeService(device, uuid)` | Authorize service access |
| `Cancel()` | Cancel pending request |

---

## GATT Interfaces

### org.bluez.GattManager1

**Path**: `/org/bluez/{hci0,...}`

| Method | Description |
|--------|-------------|
| `RegisterApplication(root, {})` | Register GATT services under ObjectManager at root |
| `UnregisterApplication(root)` | Unregister |

### org.bluez.GattService1

| Property | Type | Description |
|----------|------|-------------|
| UUID | string | 128-bit service UUID |
| Primary | boolean | Primary (true) or secondary |
| Device | object | Remote device (client only) |
| Includes | array{object} | Included services |
| Handle | uint16 | Attribute handle (server: rw, 0x0000=auto) |

### org.bluez.GattCharacteristic1

**Methods**:
- `ReadValue(dict options)` → `array{byte}` — options: offset, mtu, device, link
- `WriteValue(array{byte}, dict options)` — options: offset, type ("command"/"request"/"reliable"), mtu, device, link, prepare-authorize
- `AcquireWrite(dict) → fd, uint16` — Get write fd (write-without-response only)
- `AcquireNotify(dict) → fd, uint16` — Get notify fd
- `StartNotify()` / `StopNotify()` — Enable/disable notifications (shared sessions)
- `Confirm()` — Server confirms indication received

**Properties**: UUID, Service, Value, WriteAcquired, NotifyAcquired, Notifying, Handle, MTU

**Flags**: broadcast, read, write-without-response, write, notify, indicate, authenticated-signed-writes, extended-properties, reliable-write, writable-auxiliaries, encrypt-read, encrypt-write, encrypt-notify (server), encrypt-indicate (server), encrypt-authenticated-read, encrypt-authenticated-write, encrypt-authenticated-notify (server), encrypt-authenticated-indicate (server), secure-read (server), secure-write (server), secure-notify (server), secure-indicate (server), authorize

### org.bluez.GattDescriptor1

**Methods**: `ReadValue(dict)`, `WriteValue(array{byte}, dict)`

**Properties**: UUID, Characteristic, Value, Handle

**Flags**: read, write, encrypt-read, encrypt-write, encrypt-authenticated-read, encrypt-authenticated-write, secure-read (server), secure-write (server), authorize

### org.bluez.GattProfile1

Implement to auto-connect to devices with matching UUIDs.

| Property | Description |
|----------|-------------|
| UUIDs | array{string} of 128-bit service UUIDs to auto-connect |

---

## LE Advertising

### org.bluez.LEAdvertisingManager1

**Path**: `/org/bluez/{hci0,...}`

| Method | Description |
|--------|-------------|
| `RegisterAdvertisement(object, {})` | Register LE advertisement |
| `UnregisterAdvertisement(object)` | Unregister |

**Properties**: ActiveInstances (byte), SupportedInstances (byte), SupportedIncludes ("tx-power","appearance","local-name"), SupportedSecondaryChannels ("1M","2M","Coded") [experimental], SupportedCapabilities (MaxAdvLen, MaxScnRspLen, MinTxPower, MaxTxPower) [experimental], SupportedFeatures ("CanSetTxPower","HardwareOffload") [experimental]

### org.bluez.LEAdvertisement1

Implement on your object:

| Property | Type | Description |
|----------|------|-------------|
| Type | string | "broadcast" or "peripheral" |
| ServiceUUIDs | array{string} | UUIDs in advertising data |
| ManufacturerData | dict{uint16→variant} | Manufacturer-specific data |
| ServiceData | dict{string→variant} | Service data keyed by UUID |
| SolicitUUIDs | array{string} | Service solicitation |
| Data | dict | Raw AD type → bytes [experimental] |
| Discoverable | bool | Override adapter discoverability [experimental] |
| DiscoverableTimeout | uint16 | Seconds [experimental] |
| LocalName | string | Override local name (truncated to fit) |
| Appearance | uint16 | GAP appearance |
| Duration | uint16 | Rotation duration (seconds, default: 2) |
| Timeout | uint16 | Lifetime (seconds, 0=unlimited) |
| SecondaryChannel | string | "1M"/"2M"/"Coded" [experimental] |
| MinInterval | uint32 | Min interval (ms, 20–10485000) [experimental] |
| MaxInterval | uint32 | Max interval (ms) [experimental] |
| TxPower | int16 | Requested TX power (-127 to +20 dBm) [experimental] |
| Includes | array{string} | Features from SupportedIncludes |

**Method**: `Release()` [noreply] — called when removed

---

## Media Interfaces

### org.bluez.Media1

**Path**: `/org/bluez/{hci0,...}`

| Method | Description |
|--------|-------------|
| `RegisterEndpoint(object, dict)` | Register audio endpoint (UUID, Codec, Capabilities) |
| `UnregisterEndpoint(object)` | |
| `RegisterPlayer(object, dict)` | Register MPRIS media player |
| `UnregisterPlayer(object)` | |
| `RegisterApplication(root, {})` | Register endpoints+players via ObjectManager |
| `UnregisterApplication(root)` | |

**Properties**: SupportedUUIDs (array{string})

### org.bluez.MediaEndpoint1

Implement for custom audio codecs:

- `SetConfiguration(transport, properties)` — Configure transport (Capabilities, Metadata, CIG, CIS, etc.)
- `SelectConfiguration(capabilities) → array{byte}` — Choose from capabilities
- `SelectProperties(dict) → dict` — BAP unicast config selection [ISO only]
- `ClearConfiguration(transport)` — Clear/close stream
- `Release()` — Endpoint unregistered

**Properties** (client role): UUID, Codec, Capabilities, Device, DelayReporting, plus ISO-specific (Framing, PHY, MaximumLatency, MinimumDelay, MaximumDelay, PreferredMinimumDelay, PreferredMaximumDelay, Location, SupportedContext, Context)

### org.bluez.MediaTransport1

**Path**: `.../dev_{BDADDR}/fdX`

| Method | Description |
|--------|-------------|
| `Acquire() → fd, uint16, uint16` | Get fd + read MTU + write MTU |
| `TryAcquire() → fd, uint16, uint16` | Acquire only if "pending" state |
| `Release()` | Release fd |

**States**: idle → pending → active

**Properties**: Device, UUID, Codec, Configuration, State, Delay (1/10 ms, writable when acquired), Volume (0-127, writable when acquired), Endpoint, Location [ISO], Metadata [ISO], Links [ISO]

### org.bluez.MediaControl1 [Deprecated]

**Path**: `.../dev_{BDADDR}`

Methods: Play, Pause, Stop, Next, Previous, VolumeUp, VolumeDown, FastForward, Rewind

Properties: Connected, Player

### org.bluez.MediaPlayer1

**Methods**: Play, Pause, Stop, Next, Previous, FastForward, Rewind, Press(avc_key), Hold(avc_key), Release

**Properties**: Equalizer, Repeat, Shuffle, Scan, Status ("playing"/"stopped"/"paused"/"forward-seek"/"reverse-seek"/"error"), Position (ms), Track (Title/Artist/Album/Genre/NumberOfTracks/TrackNumber/Duration), Device, Name, Type ("Audio"/"Video"/"Audio Broadcasting"/"Video Broadcasting"), Subtype ("Audio Book"/"Podcast"), Browsable, Searchable, Playlist

### org.bluez.MediaFolder1

**Methods**: Search(value, filter), ListItems(filter), ChangeFolder(folder)

**Properties**: NumberOfItems, Name

**Filters**: Start (offset), End, Attributes ("title","artist","album","genre","number-of-tracks","number","duration")

### org.bluez.MediaItem1

**Methods**: Play(), AddtoNowPlaying()

**Properties**: Player, Name, Type ("video"/"audio"/"folder"), FolderType ("mixed"/"titles"/"albums"/"artists"), Playable, Metadata

---

## Profile Manager

### org.bluez.ProfileManager1

**Path**: `/org/bluez`

| Method | Description |
|--------|-------------|
| `RegisterProfile(object, uuid, options)` | Register RFCOMM/L2CAP profile |
| `UnregisterProfile(object)` | |

**Options**: Name, Service, Role ("client"/"server"), Channel (RFCOMM), PSM (L2CAP), RequireAuthentication, RequireAuthorization, AutoConnect, ServiceRecord, Version, Features

**Built-in UUIDs**: HFP AG (0000111f), HFP HS (0000111e), HSP AG (00001112), HSP HS (00001108)

### org.bluez.Profile1

Implement: `Release()` [noreply], `NewConnection(device, fd, fd_properties)`, `RequestDisconnection(device)`

fd_properties: Version (uint16), Features (uint16)

---

## Network (PAN)

### org.bluez.Network1 (on Device)

- `Connect(uuid) → string` — Connect PAN ("panu"/"nap"/"gn"), returns interface name (e.g. bnep0)
- `Disconnect()`
- Properties: Connected, Interface, UUID

### org.bluez.NetworkServer1 (on Adapter)

- `Register(uuid, bridge)` — Register PAN server role, add connections to bridge
- `Unregister(uuid)`

---

## Input

### org.bluez.Input1

**Properties**: ReconnectMode ("none"/"host"/"device"/"any") — HID reconnect behavior

---

## Health (HDP)

### org.bluez.HealthManager1

**Path**: `/org/bluez/`

- `CreateApplication(dict) → object` — config: DataType, Role ("source"/"sink"), Description, ChannelType ("reliable"/"streaming")
- `DestroyApplication(object)`

### org.bluez.HealthDevice1

- `Echo() → boolean`, `CreateChannel(app, config) → object`, `DestroyChannel(channel)`
- Signals: ChannelConnected, ChannelDeleted
- Properties: MainChannel

### org.bluez.HealthChannel1

- `Acquire() → fd`, `Release()`
- Properties: Type ("reliable"/"streaming"), Device, Application

---

## SIM Access (SAP)

### org.bluez.SimAccess1

- `Disconnect()` — Disconnect SAP client
- Properties: Connected

---

## OBEX Interfaces

All on `org.bluez.obex` service.

### org.bluez.obex.AgentManager1

**Path**: `/org/bluez/obex`

- `RegisterAgent(object)` / `UnregisterAgent(object)`

### org.bluez.obex.Agent1

- `Release()`, `AuthorizePush(transfer) → string` (return full path), `Cancel()`

### org.bluez.obex.Client1

**Path**: `/org/bluez/obex`

- `CreateSession(destination, dict)` → object — options: Target ("ftp"/"map"/"opp"/"pbap"/"sync"), Source, Channel
- `RemoveSession(session)`

### org.bluez.obex.Session1

Properties: Source, Destination, Channel, Target, Root

### org.bluez.obex.Transfer1

Methods: `Cancel()`, `Suspend()`, `Resume()`

Properties: Status ("queued"/"active"/"suspended"/"complete"/"error"), Session, Name, Type, Time, Size, Transferred, Filename

### org.bluez.obex.ObjectPush1

- `SendFile(sourcefile) → transfer, properties`
- `PullBusinessCard(targetfile) → transfer, properties`
- `ExchangeBusinessCards(clientfile, targetfile) → transfer, properties`

### org.bluez.obex.FileTransfer

- `ChangeFolder(folder)`, `CreateFolder(folder)`, `ListFolder() → array{dict}`
- `GetFile(targetfile, sourcefile)`, `PutFile(sourcefile, targetfile)`
- `CopyFile(src, dst)`, `MoveFile(src, dst)`, `Delete(file)`

### org.bluez.obex.PhonebookAccess1

- `Select(location, phonebook)` — locations: "int"/"sim"/"sim2", phonebooks: "pb"/"ich"/"och"/"mch"/"cch"/"spd"/"fav"
- `PullAll(targetfile, filters)`, `Pull(vcard, targetfile, filters)`, `List(filters)`
- `Search(field, value, filters)` — fields: "name"/"number"/"sound"
- `GetSize() → uint16`, `UpdateVersion()`, `ListFilterFields() → array{string}`

**Filters**: Format ("vcard21"/"vcard30"), Order ("indexed"/"alphanumeric"/"phonetic"), Offset, MaxCount, Fields, FilterAll, FilterAny, ResetNewMissedCalls

**Properties**: Folder, DatabaseIdentifier, PrimaryCounter, SecondaryCounter, FixedImageSize

### org.bluez.obex.Synchronization1

- `SetLocation(location)`, `GetPhonebook(targetfile)`, `PutPhonebook(sourcefile)`

### org.bluez.obex.MessageAccess1

- `SetFolder(name)`, `ListFolders(dict)`, `ListFilterFields() → array{string}`
- `ListMessages(folder, dict)`, `UpdateInbox()`, `PushMessage(sourcefile, folder, args)`

**Filters**: Offset, MaxCount, SubjectLength, Fields, Types ("sms"/"email"/"mms"), PeriodBegin, PeriodEnd, Read, Recipient, Sender, Priority

### org.bluez.obex.Message1

Properties: Folder, Subject, Timestamp, Sender, SenderAddress, ReplyTo, Recipient, RecipientAddress, Type ("email"/"sms-gsm"/"sms-cdma"/"mms"), Size, Status, Priority, Read (rw), Deleted (wo), Sent, Protected
