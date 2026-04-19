# BlueZ Best Practices

## D-Bus Connection & Object Management

### Use ObjectManager for discovery, not hardcoded paths

```python
# ✅ Good: discover objects dynamically
om = dbus.Interface(bus.get_object("org.bluez", "/"),
                    "org.freedesktop.DBus.ObjectManager")
objects = om.GetManagedObjects()
adapters = {p: i["org.bluez.Adapter1"]
            for p, i in objects.items()
            if "org.bluez.Adapter1" in i}
```

```python
# ❌ Bad: assume /org/bluez/hci0 exists
adapter = bus.get_object("org.bluez", "/org/bluez/hci0")
```

Adapter indices can change after reboot, USB re-plug, or rfkill cycles.

### Watch PropertiesChanged, don't poll

```python
# ✅ Subscribe to property changes
bus.add_signal_receiver(
    handler_function,
    signal_name="PropertiesChanged",
    dbus_interface="org.freedesktop.DBus.Properties",
    path_keyword="path"
)
```

Polling properties wastes CPU and misses transient state changes.

### Watch InterfacesAdded/Removed for device lifecycle

```python
bus.add_signal_receiver(on_iface_added,
    signal_name="InterfacesAdded",
    dbus_interface="org.freedesktop.DBus.ObjectManager")
bus.add_signal_receiver(on_iface_removed,
    signal_name="InterfacesRemoved",
    dbus_interface="org.freedesktop.DBus.ObjectManager")
```

This is the only reliable way to detect new devices during discovery and device removal.

---

## Discovery

### Always stop discovery when done

```python
try:
    adapter.StartDiscovery()
    # ... find your device ...
finally:
    adapter.StopDiscovery()
```

Discovery is reference-counted across clients. Leaked sessions keep the radio scanning, draining power. If your process crashes without calling StopDiscovery, bluetoothd cleans up when your D-Bus connection drops — but explicit cleanup is better.

### Use SetDiscoveryFilter before StartDiscovery

```python
adapter.SetDiscoveryFilter({
    "UUIDs": ["0000180d-0000-1000-8000-00805f9b34fb"],  # Heart Rate
    "Transport": "le",
    "DuplicateData": dbus.Boolean(False),
})
adapter.StartDiscovery()
```

- Reduces noise from irrelevant devices
- `Transport` avoids unnecessary BR/EDR inquiry or LE scan
- `DuplicateData: false` suppresses repeated ManufacturerData/ServiceData signals (unless you need continuous beacon data)
- `Pattern` prefix-matches address or name — useful when you know the target

### Filters are OR-merged across clients

If another client has no filter, your filter is effectively ignored — all devices pass. Always verify Device properties match your criteria in your InterfacesAdded handler.

---

## Connection & Pairing

### Wait for ServicesResolved before accessing GATT

```python
# ✅ After Connect(), wait for ServicesResolved == true
def on_props_changed(interface, changed, invalidated, path):
    if interface == "org.bluez.Device1":
        if changed.get("ServicesResolved"):
            # NOW safe to enumerate services/characteristics
```

Accessing GATT objects before ServicesResolved is true will find nothing or stale data.

### Handle connection failures gracefully

Connect() can fail with NotReady, Failed, InProgress, AlreadyConnected. Always handle:
- **InProgress** — a connect is already running, don't retry immediately
- **AlreadyConnected** — not an error, proceed normally
- **Failed after timeout** — retry with exponential backoff

### Register a pairing Agent for headless systems

For IoT/headless devices, register an Agent1 with `NoInputNoOutput` capability and call `RequestDefaultAgent()`. This enables Just Works pairing automatically.

```python
agent_mgr.RegisterAgent(agent_path, "NoInputNoOutput")
agent_mgr.RequestDefaultAgent(agent_path)
```

Without a registered agent, Pair() will fail.

### Trust devices to allow auto-reconnection

```python
props.Set("org.bluez.Device1", "Trusted", dbus.Boolean(True))
```

Non-trusted LE devices won't have incoming connections re-enabled after Disconnect(). For peripherals you want to reconnect, always set Trusted.

---

## GATT

### Prefer AcquireNotify/AcquireWrite over StartNotify/ReadValue for throughput

```python
# ✅ High-throughput: use file descriptor
fd, mtu = char.AcquireNotify({})
# Read from fd directly — bypasses D-Bus overhead per notification
```

`StartNotify` + PropertiesChanged works but routes every notification through D-Bus, which adds latency and CPU overhead. AcquireNotify gives a raw socket fd. Same for AcquireWrite vs repeated WriteValue with type="command".

**Caveat**: AcquireWrite only works with `write-without-response` flag. AcquireNotify only when no other client has called StartNotify.

### Check characteristic Flags before operating

```python
flags = props.Get("org.bluez.GattCharacteristic1", "Flags")
if "notify" in flags:
    char.StartNotify()
elif "indicate" in flags:
    char.StartNotify()  # same call, BlueZ handles indicate vs notify
```

Calling WriteValue on a read-only characteristic returns NotPermitted.

### Use WriteValue type option appropriately

```python
# Fire-and-forget (fastest, no response)
char.WriteValue(data, {"type": "command"})

# Acknowledged write
char.WriteValue(data, {"type": "request"})

# Long/reliable write (>MTU or atomicity needed)
char.WriteValue(data, {"type": "reliable"})
```

Default type is "request" if the characteristic supports "write", "command" if it only supports "write-without-response".

### GATT Server: use ObjectManager correctly

All service/characteristic/descriptor objects **must** be under a single ObjectManager root. BlueZ calls GetManagedObjects() once at RegisterApplication time. After registration:
- **InterfacesRemoved** → BlueZ immediately unregisters the entire application
- **InterfacesAdded** → ignored

Design your service tree completely before registering.

---

## LE Advertising

### Use LEAdvertisement1 Type correctly

- `"peripheral"` — connectable advertising (most common for GATT servers)
- `"broadcast"` — non-connectable (beacons, sensor broadcasts)

Don't set `Discoverable` when Type is `"broadcast"`.

### Respect SupportedInstances

```python
props = dbus.Interface(
    bus.get_object("org.bluez", "/org/bluez/hci0"),
    "org.freedesktop.DBus.Properties")
max_advs = props.Get("org.bluez.LEAdvertisingManager1", "SupportedInstances")
```

Exceeding this returns NotPermitted. Most controllers support 1–5 instances.

### Keep advertising data under 31 bytes

Even with extended advertising, classic LE advertising PDUs are 31 bytes. If your ServiceUUIDs + ManufacturerData + ServiceData exceed this, registration fails with InvalidLength. Use 16-bit UUIDs when possible, and put overflow data in scan response (set Includes or add a LocalName).

---

## Media / Audio

### Understand transport state machine: idle → pending → active

- **idle**: stream configured but not started
- **pending**: remote side started streaming, you should Acquire()
- **active**: fd acquired, audio flowing

Use `TryAcquire()` to only grab the fd when the transport is in "pending" state. `Acquire()` will wait/force the transition.

### Always Release() transport fds

Leaked transport fds block future audio connections. Release in a finally block or signal handler.

### Register endpoints for custom codecs only

For standard A2DP (SBC), BlueZ handles endpoint registration internally. Only register MediaEndpoint1 if you need a custom codec (AAC, LDAC, aptX) or want to control codec negotiation.

---

## Custom Profiles (RFCOMM/L2CAP)

### Use ProfileManager1 instead of raw sockets

```python
profile_mgr.RegisterProfile(path, uuid, {
    "Channel": dbus.UInt16(0),        # auto-assign
    "AutoConnect": dbus.Boolean(True),
    "RequireAuthentication": dbus.Boolean(True),
})
```

ProfileManager handles SDP registration, channel allocation, and authorization. Raw RFCOMM sockets require manual SDP and don't integrate with BlueZ's security model.

### Handle NewConnection fd lifecycle

The fd passed to `NewConnection()` is yours to manage. BlueZ won't close it. You must:
1. Read/write on the fd for your protocol
2. Close it when done or on RequestDisconnection
3. Handle the remote closing the fd (poll for HUP)

---

## Error Handling

### Catch specific D-Bus errors

```python
try:
    device.Connect()
except dbus.exceptions.DBusException as e:
    if e.get_dbus_name() == "org.bluez.Error.InProgress":
        pass  # connect already running
    elif e.get_dbus_name() == "org.bluez.Error.AlreadyConnected":
        pass  # fine
    elif e.get_dbus_name() == "org.bluez.Error.Failed":
        # retry with backoff
```

### NotReady usually means adapter not powered

Check `Powered` property. Also check `rfkill list bluetooth` for soft/hard blocks.

---

## Power & Resource Management

### Remove devices you don't need

```python
adapter.RemoveDevice(device_path)
```

BlueZ keeps Device objects in memory and on disk for every device ever seen. Over time this grows. Remove devices you won't reconnect to.

### Disable discovery features you don't use

If you only need LE, set Transport filter to "le". If you don't need name resolution, it saves round-trips during discovery.

### Use Add Device for background scanning (mgmt)

For long-running services that need to auto-connect to known devices, use the mgmt Add Device command (Action=2 for auto-connect) instead of keeping discovery running. This uses passive scanning which is much lower power.

---

## Debugging

### btmon is your best friend

```bash
sudo btmon &          # run alongside your application
sudo btmon -w log.btsnoop  # save for later analysis
```

Every HCI command, event, and data packet is captured. When filing bugs or debugging, always include a btmon trace.

### Enable bluetoothd debug logging

```bash
# Edit /lib/systemd/system/bluetooth.service
ExecStart=/usr/libexec/bluetooth/bluetoothd -d

sudo systemctl daemon-reload
sudo systemctl restart bluetooth
journalctl -u bluetooth -f
```

### Check D-Bus traffic with dbus-monitor

```bash
sudo dbus-monitor --system "sender='org.bluez'"
```

---

## Common Pitfalls

| Pitfall | Solution |
|---------|----------|
| GATT objects missing after Connect | Wait for `ServicesResolved == true` |
| Discovery stops unexpectedly | Another client called StopDiscovery (shared sessions) |
| Adapter path changed after reboot | Use ObjectManager, don't hardcode hci0 |
| Pairing fails silently | No agent registered — register one with RequestDefaultAgent |
| LE device won't reconnect | Set `Trusted = true` before disconnecting |
| WriteValue fails on notify-only char | Check Flags, use StartNotify instead |
| Audio fd produces silence | Check transport State is "active", not "pending" |
| RegisterApplication fails | Ensure ObjectManager is on the root path, all objects implement Properties |
| Advertising registration rejected | LE not enabled, or exceeded SupportedInstances |
| Powered resets to false on reboot | Powered is not persistent — set it on startup or use `AutoEnable=true` in `/etc/bluetooth/main.conf` |
