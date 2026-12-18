#!/usr/bin/env python3
"""
Teilen BLE Nearby Companion for Linux (BlueZ via D-Bus).
Implements Phase 1 BLE Nearby Discovery, Advertising, GATT Server, and Scanning.
"""

import os
import sys
import json
import time
import socket
import hashlib
import secrets
import string
import subprocess
import argparse
import threading
import urllib.request
import urllib.error
from http.server import ThreadingHTTPServer, BaseHTTPRequestHandler

import gi
from gi.repository import Gio, GLib

TEILEN_SERVICE_UUID = "7e11e001-8a4c-4b92-9f31-000000000001"
PAIR_REQUEST_UUID = "7e11e002-8a4c-4b92-9f31-000000000001"
PAIR_RESPONSE_UUID = "7e11e003-8a4c-4b92-9f31-000000000001"

PROTOCOL_VERSION = 0x01
PLATFORM_LINUX = 0x02

APP_PATH = "/com/teilen/ble"
SRV_PATH = "/com/teilen/ble/service0"
REQ_CHAR_PATH = "/com/teilen/ble/service0/char_req"
RES_CHAR_PATH = "/com/teilen/ble/service0/char_res"
ADV_PATH = "/com/teilen/ble/adv0"

# ---------------------------------------------------------------------- D-Bus XML
OM_XML = """
<node>
    <interface name="org.freedesktop.DBus.ObjectManager">
        <method name="GetManagedObjects">
            <arg type="a{oa{sa{sv}}}" direction="out" />
        </method>
    </interface>
</node>
"""

SRV_XML = """
<node>
    <interface name="org.bluez.GattService1">
        <property name="UUID" type="s" access="read" />
        <property name="Primary" type="b" access="read" />
    </interface>
    <interface name="org.freedesktop.DBus.Properties">
        <method name="Get"><arg type="s" direction="in"/><arg type="s" direction="in"/><arg type="v" direction="out"/></method>
        <method name="GetAll"><arg type="s" direction="in"/><arg type="a{sv}" direction="out"/></method>
    </interface>
</node>
"""

CHAR_XML = """
<node>
    <interface name="org.bluez.GattCharacteristic1">
        <property name="UUID" type="s" access="read" />
        <property name="Service" type="o" access="read" />
        <property name="Flags" type="as" access="read" />
        <method name="ReadValue"><arg type="a{sv}" direction="in"/><arg type="ay" direction="out"/></method>
        <method name="WriteValue"><arg type="ay" direction="in"/><arg type="a{sv}" direction="in"/></method>
        <method name="StartNotify"/>
        <method name="StopNotify"/>
    </interface>
    <interface name="org.freedesktop.DBus.Properties">
        <method name="Get"><arg type="s" direction="in"/><arg type="s" direction="in"/><arg type="v" direction="out"/></method>
        <method name="GetAll"><arg type="s" direction="in"/><arg type="a{sv}" direction="out"/></method>
        <signal name="PropertiesChanged">
            <arg type="s" name="interface_name"/>
            <arg type="a{sv}" name="changed_properties"/>
            <arg type="as" name="invalidated_properties"/>
        </signal>
    </interface>
</node>
"""

ADV_XML = """
<node>
    <interface name="org.bluez.LEAdvertisement1">
        <method name="Release" />
        <property name="Type" type="s" access="read" />
        <property name="ServiceUUIDs" type="as" access="read" />
        <property name="LocalName" type="s" access="read" />
        <property name="Includes" type="as" access="read" />
    </interface>
    <interface name="org.freedesktop.DBus.Properties">
        <method name="Get"><arg type="s" direction="in"/><arg type="s" direction="in"/><arg type="v" direction="out"/></method>
        <method name="GetAll"><arg type="s" direction="in"/><arg type="a{sv}" direction="out"/></method>
    </interface>
</node>
"""

class BleCompanion:
    def __init__(self, backend_port=45890, control_port=45892):
        self.backend_port = backend_port
        self.control_port = control_port
        self.bus = None
        self.adapter_path = None
        self.adapter_name = socket.gethostname() or "ahmed (Linux)"
        self.is_advertising = False
        self.is_scanning = False
        self.is_gatt_registered = False
        self.is_adv_registered = False

        self.last_res_bytes = bytes()
        self.notifying = False

        self.discovered_peers = {}
        self.lock = threading.Lock()
        self.hotspot_state = {
            "active": False,
            "ssid": None,
            "passphrase": None,
            "lanIp": None,
            "ifname": None,
            "conName": None,
            "previousWifiCon": None
        }

        # Connect D-Bus
        try:
            self.bus = Gio.bus_get_sync(Gio.BusType.SYSTEM, None)
            self._find_adapter()
        except Exception as e:
            print(f"[BleCompanion] D-Bus connection error: {e}", file=sys.stderr)

    def _find_adapter(self):
        if not self.bus:
            return None
        try:
            obj = self.bus.call_sync(
                "org.bluez", "/", "org.freedesktop.DBus.ObjectManager", "GetManagedObjects",
                None, GLib.VariantType("(a{oa{sa{sv}}})"), Gio.DBusCallFlags.NONE, 2000, None
            )
            managed = obj.unpack()[0]
            for path, ifaces in managed.items():
                if "org.bluez.Adapter1" in ifaces:
                    props = ifaces["org.bluez.Adapter1"]
                    alias = props.get("Alias") or props.get("Name")
                    if alias:
                        self.adapter_name = str(alias)
                    self.adapter_path = path
                    print(f"[BleCompanion] Found adapter: {path} ({self.adapter_name})")
                    return path
        except Exception as e:
            print(f"[BleCompanion] Could not query BlueZ adapters: {e}", file=sys.stderr)
        return None

    def is_available(self):
        if not self.bus or not self.adapter_path:
            self._find_adapter()
        return self.bus is not None and self.adapter_path is not None

    # ------------------------------------------------------------------ GATT Server
    def register_gatt_app(self):
        if self.is_gatt_registered or not self.is_available():
            return True
        try:
            om_node = Gio.DBusNodeInfo.new_for_xml(OM_XML)
            srv_node = Gio.DBusNodeInfo.new_for_xml(SRV_XML)
            char_node = Gio.DBusNodeInfo.new_for_xml(CHAR_XML)

            self.bus.register_object(APP_PATH, om_node.lookup_interface("org.freedesktop.DBus.ObjectManager"), self._handle_om_call, None, None)
            self.bus.register_object(SRV_PATH, srv_node.lookup_interface("org.bluez.GattService1"), self._handle_srv_call, None, None)
            self.bus.register_object(SRV_PATH, srv_node.lookup_interface("org.freedesktop.DBus.Properties"), self._handle_srv_call, None, None)
            self.bus.register_object(REQ_CHAR_PATH, char_node.lookup_interface("org.bluez.GattCharacteristic1"), self._handle_req_call, None, None)
            self.bus.register_object(REQ_CHAR_PATH, char_node.lookup_interface("org.freedesktop.DBus.Properties"), self._handle_req_call, None, None)
            self.bus.register_object(RES_CHAR_PATH, char_node.lookup_interface("org.bluez.GattCharacteristic1"), self._handle_res_call, None, None)
            self.bus.register_object(RES_CHAR_PATH, char_node.lookup_interface("org.freedesktop.DBus.Properties"), self._handle_res_call, None, None)

            self.bus.call_sync(
                "org.bluez", self.adapter_path, "org.bluez.GattManager1", "RegisterApplication",
                GLib.Variant("(oa{sv})", (APP_PATH, {})), None, Gio.DBusCallFlags.NONE, 5000, None
            )
            self.is_gatt_registered = True
            print("[BleCompanion] GATT application registered successfully")
            return True
        except Exception as e:
            print(f"[BleCompanion] Failed to register GATT application: {e}", file=sys.stderr)
            return False

    def _handle_om_call(self, conn, sender, path, iface, method, params, invocation):
        if method == "GetManagedObjects":
            srv_props = {
                "UUID": GLib.Variant("s", TEILEN_SERVICE_UUID),
                "Primary": GLib.Variant("b", True)
            }
            req_props = {
                "UUID": GLib.Variant("s", PAIR_REQUEST_UUID),
                "Service": GLib.Variant("o", SRV_PATH),
                "Flags": GLib.Variant("as", ["write", "write-without-response"])
            }
            res_props = {
                "UUID": GLib.Variant("s", PAIR_RESPONSE_UUID),
                "Service": GLib.Variant("o", SRV_PATH),
                "Flags": GLib.Variant("as", ["notify", "indicate"])
            }
            managed = {
                SRV_PATH: {"org.bluez.GattService1": srv_props},
                REQ_CHAR_PATH: {"org.bluez.GattCharacteristic1": req_props},
                RES_CHAR_PATH: {"org.bluez.GattCharacteristic1": res_props}
            }
            invocation.return_value(GLib.Variant("(a{oa{sa{sv}}})", (managed,)))

    def _handle_srv_call(self, conn, sender, path, iface, method, params, invocation):
        if method == "GetAll":
            props = {
                "UUID": GLib.Variant("s", TEILEN_SERVICE_UUID),
                "Primary": GLib.Variant("b", True)
            }
            invocation.return_value(GLib.Variant("(a{sv})", (props,)))

    def _handle_req_call(self, conn, sender, path, iface, method, params, invocation):
        if method == "GetAll":
            props = {
                "UUID": GLib.Variant("s", PAIR_REQUEST_UUID),
                "Service": GLib.Variant("o", SRV_PATH),
                "Flags": GLib.Variant("as", ["write", "write-without-response"])
            }
            invocation.return_value(GLib.Variant("(a{sv})", (props,)))
        elif method == "WriteValue":
            val, opts = params.unpack()
            invocation.return_value(None)
            raw_str = bytes(val).decode("utf-8", "ignore")
            print(f"[BleCompanion] Received write on PAIR_REQUEST: {raw_str}")
            threading.Thread(target=self._process_incoming_pair_request, args=(raw_str,), daemon=True).start()

    def _handle_res_call(self, conn, sender, path, iface, method, params, invocation):
        if method == "GetAll":
            props = {
                "UUID": GLib.Variant("s", PAIR_RESPONSE_UUID),
                "Service": GLib.Variant("o", SRV_PATH),
                "Flags": GLib.Variant("as", ["notify", "indicate"])
            }
            invocation.return_value(GLib.Variant("(a{sv})", (props,)))
        elif method == "ReadValue":
            invocation.return_value(GLib.Variant("(ay)", (self.last_res_bytes,)))
        elif method == "StartNotify":
            self.notifying = True
            invocation.return_value(None)
        elif method == "StopNotify":
            self.notifying = False
            invocation.return_value(None)

    def _process_incoming_pair_request(self, raw_json):
        try:
            req_data = json.loads(raw_json)
        except Exception as e:
            print(f"[BleCompanion] Invalid JSON on PAIR_REQUEST: {e}", file=sys.stderr)
            return

        request_id = req_data.get("requestId")
        # Forward to Spring Boot backend
        url = f"http://127.0.0.1:{self.backend_port}/api/ble/incoming-pair-request"
        headers = {"Content-Type": "application/json"}
        req = urllib.request.Request(url, data=json.dumps(req_data).encode("utf-8"), headers=headers, method="POST")

        decision_data = {"status": "rejected"}
        try:
            with urllib.request.urlopen(req, timeout=50) as res:
                if res.status == 200:
                    resp_json = json.loads(res.read().decode("utf-8"))
                    decision_data = resp_json
        except Exception as e:
            print(f"[BleCompanion] Failed to post to backend: {e}", file=sys.stderr)
            decision_data = {"requestId": request_id, "status": "rejected"}

        # Send PAIR_RESPONSE notification
        self._notify_pair_response(decision_data)

    def _notify_pair_response(self, data):
        data_bytes = json.dumps(data).encode("utf-8")
        self.last_res_bytes = data_bytes
        try:
            changed_props = {"Value": GLib.Variant("ay", data_bytes)}
            self.bus.emit_signal(
                None,
                RES_CHAR_PATH,
                "org.freedesktop.DBus.Properties",
                "PropertiesChanged",
                GLib.Variant("(sa{sv}as)", ("org.bluez.GattCharacteristic1", changed_props, []))
            )
            print(f"[BleCompanion] Emitted PAIR_RESPONSE notification: {data.get('status')}")
        except Exception as e:
            print(f"[BleCompanion] Error notifying PAIR_RESPONSE: {e}", file=sys.stderr)

    # ------------------------------------------------------------------ Advertising
    def start_advertising(self):
        if self.is_advertising or not self.is_available():
            return True

        self.register_gatt_app()

        if not self.is_adv_registered:
            try:
                adv_node = Gio.DBusNodeInfo.new_for_xml(ADV_XML)
                self.bus.register_object(ADV_PATH, adv_node.lookup_interface("org.bluez.LEAdvertisement1"), self._handle_adv_call, None, None)
                self.bus.register_object(ADV_PATH, adv_node.lookup_interface("org.freedesktop.DBus.Properties"), self._handle_adv_call, None, None)
                self.is_adv_registered = True
            except Exception as e:
                print(f"[BleCompanion] Notice: D-Bus advertisement object already registered or error: {e}", file=sys.stderr)
                self.is_adv_registered = True

        try:
            self.bus.call_sync(
                "org.bluez", self.adapter_path, "org.bluez.LEAdvertisingManager1", "RegisterAdvertisement",
                GLib.Variant("(oa{sv})", (ADV_PATH, {})), None, Gio.DBusCallFlags.NONE, 5000, None
            )
            self.is_advertising = True
            print(f"[BleCompanion] Advertising started on {self.adapter_path}")
            return True
        except Exception as e:
            err_msg = str(e)
            if "AlreadyExists" in err_msg or "already registered" in err_msg.lower():
                self.is_advertising = True
                return True
            print(f"[BleCompanion] Failed to start advertising: {e}", file=sys.stderr)
            return False

    def stop_advertising(self):
        if not self.is_advertising or not self.is_available():
            return True
        try:
            self.bus.call_sync(
                "org.bluez", self.adapter_path, "org.bluez.LEAdvertisingManager1", "UnregisterAdvertisement",
                GLib.Variant("(o)", (ADV_PATH,)), None, Gio.DBusCallFlags.NONE, 5000, None
            )
            self.is_advertising = False
            print("[BleCompanion] Advertising stopped")
            return True
        except Exception as e:
            print(f"[BleCompanion] Failed to stop advertising: {e}", file=sys.stderr)
            self.is_advertising = False
            return False

    def _handle_adv_call(self, conn, sender, path, iface, method, params, invocation):
        if method == "GetAll":
            props = {
                "Type": GLib.Variant("s", "peripheral"),
                "ServiceUUIDs": GLib.Variant("as", [TEILEN_SERVICE_UUID]),
                "LocalName": GLib.Variant("s", self.adapter_name[:16]),
                "Includes": GLib.Variant("as", ["tx-power"])
            }
            invocation.return_value(GLib.Variant("(a{sv})", (props,)))
        elif method == "Release":
            invocation.return_value(None)

    # ------------------------------------------------------------------ Scanning
    def start_scanning(self):
        if self.is_scanning or not self.is_available():
            return True
        try:
            filter_dict = {
                "UUIDs": GLib.Variant("as", [TEILEN_SERVICE_UUID]),
                "Transport": GLib.Variant("s", "le")
            }
            self.bus.call_sync(
                "org.bluez", self.adapter_path, "org.bluez.Adapter1", "SetDiscoveryFilter",
                GLib.Variant("(a{sv})", (filter_dict,)), None, Gio.DBusCallFlags.NONE, 3000, None
            )
            self.bus.call_sync(
                "org.bluez", self.adapter_path, "org.bluez.Adapter1", "StartDiscovery",
                None, None, Gio.DBusCallFlags.NONE, 3000, None
            )
            self.is_scanning = True
            print("[BleCompanion] BLE Discovery started")
            return True
        except Exception as e:
            print(f"[BleCompanion] Failed to start discovery: {e}", file=sys.stderr)
            return False

    def stop_scanning(self):
        if not self.is_scanning or not self.is_available():
            return True
        try:
            self.bus.call_sync(
                "org.bluez", self.adapter_path, "org.bluez.Adapter1", "StopDiscovery",
                None, None, Gio.DBusCallFlags.NONE, 3000, None
            )
            self.is_scanning = False
            print("[BleCompanion] BLE Discovery stopped")
            return True
        except Exception as e:
            print(f"[BleCompanion] Failed to stop discovery: {e}", file=sys.stderr)
            self.is_scanning = False
            return False

    def get_discovered_peers(self):
        if not self.is_available():
            return []
        peers = []
        try:
            obj = self.bus.call_sync(
                "org.bluez", "/", "org.freedesktop.DBus.ObjectManager", "GetManagedObjects",
                None, GLib.VariantType("(a{oa{sa{sv}}})"), Gio.DBusCallFlags.NONE, 2000, None
            )
            managed = obj.unpack()[0]
            now = time.time()
            for path, ifaces in managed.items():
                if "org.bluez.Device1" in ifaces:
                    dev = ifaces["org.bluez.Device1"]
                    uuids = dev.get("UUIDs", [])
                    sdata = dev.get("ServiceData", {})
                    # Check if device advertises Teilen service UUID
                    has_service = TEILEN_SERVICE_UUID in uuids or TEILEN_SERVICE_UUID in sdata
                    if has_service:
                        addr = dev.get("Address", "")
                        name = dev.get("Alias") or dev.get("Name") or "Nearby Device"
                        rssi = dev.get("RSSI", -60)
                        platform = "Android"

                        # Parse platform from ServiceData if present
                        if TEILEN_SERVICE_UUID in sdata:
                            bytes_data = bytes(sdata[TEILEN_SERVICE_UUID])
                            if len(bytes_data) >= 2:
                                p_byte = bytes_data[1]
                                if p_byte == 0x01:
                                    platform = "Android"
                                elif p_byte == 0x02:
                                    platform = "Linux"
                                elif p_byte == 0x03:
                                    platform = "Web/Desktop"
                                if len(bytes_data) > 2:
                                    try:
                                        name = bytes_data[2:].decode("utf-8").strip() or name
                                    except _:
                                        pass

                        peers.append({
                            "address": addr,
                            "name": name,
                            "platform": platform,
                            "rssi": rssi,
                            "path": path,
                            "lastSeen": int(now * 1000)
                        })
        except Exception as e:
            print(f"[BleCompanion] Error reading discovered devices: {e}", file=sys.stderr)
        return peers

    def initiate_pairing(self, device_address_or_path, req_data, timeout_secs=45):
        if not self.is_available():
            return {"error": "Bluetooth unavailable"}

        dev_path = device_address_or_path
        if not dev_path.startswith("/"):
            # Resolve address to path
            obj = self.bus.call_sync(
                "org.bluez", "/", "org.freedesktop.DBus.ObjectManager", "GetManagedObjects",
                None, GLib.VariantType("(a{oa{sa{sv}}})"), Gio.DBusCallFlags.NONE, 2000, None
            )
            managed = obj.unpack()[0]
            for p, ifaces in managed.items():
                if "org.bluez.Device1" in ifaces:
                    dev = ifaces["org.bluez.Device1"]
                    if dev.get("Address", "").upper() == device_address_or_path.upper():
                        dev_path = p
                        break

        print(f"[BleCompanion] Initiating BLE pairing to {dev_path}...")
        try:
            # 1. Connect
            self.bus.call_sync("org.bluez", dev_path, "org.bluez.Device1", "Connect",
                               None, None, Gio.DBusCallFlags.NONE, 15000, None)
        except Exception as e:
            print(f"[BleCompanion] Connect failed: {e}", file=sys.stderr)
            return {"error": f"Connect failed: {e}"}

        # 2. Wait for ServicesResolved
        resolved = False
        for _ in range(30):
            try:
                res = self.bus.call_sync(
                    "org.bluez", dev_path, "org.freedesktop.DBus.Properties", "Get",
                    GLib.Variant("(ss)", ("org.bluez.Device1", "ServicesResolved")),
                    GLib.VariantType("(v)"), Gio.DBusCallFlags.NONE, 1000, None
                )
                if res.unpack()[0]:
                    resolved = True
                    break
            except Exception:
                pass
            time.sleep(0.3)

        if not resolved:
            try:
                self.bus.call_sync("org.bluez", dev_path, "org.bluez.Device1", "Disconnect", None, None, Gio.DBusCallFlags.NONE, 2000, None)
            except Exception:
                pass
            return {"error": "Services could not be resolved"}

        # 3. Find characteristics
        obj = self.bus.call_sync(
            "org.bluez", "/", "org.freedesktop.DBus.ObjectManager", "GetManagedObjects",
            None, GLib.VariantType("(a{oa{sa{sv}}})"), Gio.DBusCallFlags.NONE, 2000, None
        )
        managed = obj.unpack()[0]
        req_char_path = None
        res_char_path = None
        for p, ifaces in managed.items():
            if p.startswith(dev_path) and "org.bluez.GattCharacteristic1" in ifaces:
                char_props = ifaces["org.bluez.GattCharacteristic1"]
                uuid = char_props.get("UUID")
                if uuid == PAIR_REQUEST_UUID:
                    req_char_path = p
                elif uuid == PAIR_RESPONSE_UUID:
                    res_char_path = p

        if not req_char_path or not res_char_path:
            try:
                self.bus.call_sync("org.bluez", dev_path, "org.bluez.Device1", "Disconnect", None, None, Gio.DBusCallFlags.NONE, 2000, None)
            except Exception:
                pass
            return {"error": "Teilen GATT characteristics not found on peer"}

        response_event = threading.Event()
        response_holder = {}

        def on_properties_changed(conn, sender, path, iface, signal, params):
            if path == res_char_path:
                iface_name, changed, invalidated = params.unpack()
                if "Value" in changed:
                    val_bytes = bytes(changed["Value"])
                    try:
                        resp_json = json.loads(val_bytes.decode("utf-8"))
                        response_holder["data"] = resp_json
                        response_event.set()
                    except Exception as e:
                        print(f"[BleCompanion] Failed to parse response bytes: {e}", file=sys.stderr)

        sub_id = self.bus.signal_subscribe(
            "org.bluez", "org.freedesktop.DBus.Properties", "PropertiesChanged",
            res_char_path, None, Gio.DBusSignalFlags.NONE, on_properties_changed, None
        )

        try:
            # 4. StartNotify on PAIR_RESPONSE
            self.bus.call_sync("org.bluez", res_char_path, "org.bluez.GattCharacteristic1", "StartNotify", None, None, Gio.DBusCallFlags.NONE, 3000, None)

            # 5. Write to PAIR_REQUEST
            payload_bytes = json.dumps(req_data).encode("utf-8")
            self.bus.call_sync(
                "org.bluez", req_char_path, "org.bluez.GattCharacteristic1", "WriteValue",
                GLib.Variant("(aya{sv})", (payload_bytes, {})), None, Gio.DBusCallFlags.NONE, 5000, None
            )
            print(f"[BleCompanion] Sent PAIR_REQUEST to {dev_path}")

            # 6. Wait for response
            got_response = response_event.wait(timeout=timeout_secs)
            if got_response and "data" in response_holder:
                return response_holder["data"]
            else:
                return {"status": "rejected", "error": "Timed out waiting for approval on peer"}
        except Exception as e:
            print(f"[BleCompanion] Error during pairing: {e}", file=sys.stderr)
            return {"status": "rejected", "error": str(e)}
        finally:
            try:
                self.bus.signal_unsubscribe(sub_id)
                self.bus.call_sync("org.bluez", res_char_path, "org.bluez.GattCharacteristic1", "StopNotify", None, None, Gio.DBusCallFlags.NONE, 2000, None)
            except Exception:
                pass
            try:
                self.bus.call_sync("org.bluez", dev_path, "org.bluez.Device1", "Disconnect", None, None, Gio.DBusCallFlags.NONE, 2000, None)
            except Exception:
                pass

    # ------------------------------------------------------------------ Network & Hotspot (nmcli)
    def _run_nmcli(self, args, timeout=15):
        return subprocess.run(
            ["nmcli"] + args,
            capture_output=True,
            text=True,
            timeout=timeout,
            check=False
        )

    def _find_wifi_interface(self):
        try:
            res = self._run_nmcli(["-t", "-f", "DEVICE,TYPE,STATE", "device", "status"], timeout=5)
            for line in res.stdout.splitlines():
                parts = line.split(":")
                if len(parts) >= 2 and parts[1].strip() == "wifi":
                    return parts[0].strip()
        except Exception as e:
            print(f"[BleCompanion] Could not inspect nmcli devices: {e}", file=sys.stderr)
        return None

    def _get_interface_ipv4(self, ifname):
        if not ifname:
            return None
        try:
            res = self._run_nmcli(["-t", "-f", "IP4.ADDRESS", "device", "show", ifname], timeout=5)
            for line in res.stdout.splitlines():
                if ":" in line:
                    cidr = line.split(":", 1)[1].strip()
                    ip = cidr.split("/")[0].strip()
                    if ip and not ip.startswith("127."):
                        return ip
        except Exception:
            pass
        return None

    def get_wifi_network_info(self):
        info = {
            "ifname": None,
            "ssid": None,
            "bssid": None,
            "wifiBssidHash": "",
            "lanIp": None,
            "hotspotActive": self.hotspot_state.get("active", False)
        }
        try:
            ifname = self._find_wifi_interface()
            info["ifname"] = ifname
            if ifname:
                info["lanIp"] = self._get_interface_ipv4(ifname)
            res = self._run_nmcli(["-t", "-f", "ACTIVE,SSID,BSSID,DEVICE", "dev", "wifi", "list", "--rescan", "no"], timeout=5)
            for line in res.stdout.splitlines():
                # nmcli -t escapes ':' inside BSSID as '\:'
                # Replace '\:' temporarily to split fields cleanly
                safe = line.replace("\\:", "__COLON__")
                parts = safe.split(":")
                if len(parts) >= 4 and parts[0] == "yes":
                    ssid = parts[1].replace("__COLON__", ":").strip()
                    bssid = parts[2].replace("__COLON__", ":").strip().upper()
                    dev = parts[3].strip()
                    info["ssid"] = ssid
                    info["bssid"] = bssid
                    if dev:
                        info["ifname"] = dev
                        info["lanIp"] = self._get_interface_ipv4(dev) or info["lanIp"]
                    if bssid:
                        info["wifiBssidHash"] = hashlib.sha256(bssid.encode("utf-8")).hexdigest()[:16]
                    break
        except Exception as e:
            print(f"[BleCompanion] get_wifi_network_info error: {e}", file=sys.stderr)
        return info

    def start_hotspot(self, ssid=None, passphrase=None):
        if self.hotspot_state.get("active"):
            return {"ok": True, **self.hotspot_state}

        ifname = self._find_wifi_interface()
        if not ifname:
            return {"ok": False, "error": "No Wi-Fi adapter found for AP mode"}

        # Remember active Wi-Fi connection so we can restore it when hotspot stops
        prev_con = None
        try:
            active_res = self._run_nmcli(["-t", "-f", "NAME,TYPE,DEVICE", "connection", "show", "--active"], timeout=5)
            for line in active_res.stdout.splitlines():
                parts = line.split(":")
                if len(parts) >= 3 and parts[1] == "802-11-wireless" and parts[2] == ifname:
                    prev_con = parts[0]
                    break
        except Exception:
            pass

        suffix = secrets.token_hex(2).upper()
        final_ssid = ssid or f"Teilen-{suffix}"
        alphabet = string.ascii_letters + string.digits
        final_pass = passphrase or "".join(secrets.choice(alphabet) for _ in range(12))
        con_name = f"TeilenHotspot-{suffix}"

        try:
            res = self._run_nmcli([
                "dev", "wifi", "hotspot",
                "ifname", ifname,
                "con-name", con_name,
                "ssid", final_ssid,
                "password", final_pass
            ], timeout=20)
            if res.returncode != 0:
                err = (res.stderr or res.stdout or "nmcli hotspot failed").strip()
                return {"ok": False, "error": err}

            lan_ip = None
            for _ in range(15):
                lan_ip = self._get_interface_ipv4(ifname)
                if lan_ip:
                    break
                time.sleep(0.25)
            if not lan_ip:
                lan_ip = "10.42.0.1"

            self.hotspot_state = {
                "active": True,
                "ssid": final_ssid,
                "passphrase": final_pass,
                "lanIp": lan_ip,
                "ifname": ifname,
                "conName": con_name,
                "previousWifiCon": prev_con
            }
            print(f"[BleCompanion] Started AP hotspot {final_ssid} on {ifname} ({lan_ip})")
            return {"ok": True, **self.hotspot_state}
        except Exception as e:
            return {"ok": False, "error": str(e)}

    def stop_hotspot(self):
        con_name = self.hotspot_state.get("conName")
        prev_con = self.hotspot_state.get("previousWifiCon")
        self.hotspot_state = {
            "active": False,
            "ssid": None,
            "passphrase": None,
            "lanIp": None,
            "ifname": None,
            "conName": None,
            "previousWifiCon": None
        }
        if con_name:
            try:
                self._run_nmcli(["connection", "down", con_name], timeout=10)
                self._run_nmcli(["connection", "delete", con_name], timeout=10)
            except Exception as e:
                print(f"[BleCompanion] Error tearing down hotspot {con_name}: {e}", file=sys.stderr)
        if prev_con:
            try:
                self._run_nmcli(["connection", "up", prev_con], timeout=15)
            except Exception as e:
                print(f"[BleCompanion] Could not restore previous Wi-Fi {prev_con}: {e}", file=sys.stderr)
        return {"ok": True}

    def connect_hotspot(self, ssid, passphrase):
        if not ssid:
            return {"ok": False, "error": "ssid is required"}
        ifname = self._find_wifi_interface()
        if not ifname:
            return {"ok": False, "error": "No Wi-Fi adapter available"}
        try:
            args = ["dev", "wifi", "connect", ssid, "ifname", ifname]
            if passphrase:
                args += ["password", passphrase]
            res = self._run_nmcli(args, timeout=25)
            if res.returncode != 0:
                return {"ok": False, "error": (res.stderr or res.stdout or "connect failed").strip()}
            ip = None
            for _ in range(15):
                ip = self._get_interface_ipv4(ifname)
                if ip:
                    break
                time.sleep(0.25)
            return {"ok": True, "ifname": ifname, "lanIp": ip}
        except Exception as e:
            return {"ok": False, "error": str(e)}


# ---------------------------------------------------------------------- HTTP Control Server
class ControlHandler(BaseHTTPRequestHandler):
    companion: BleCompanion = None

    def _set_headers(self, status=200, content_type="application/json"):
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        self.send_header("Access-Control-Allow-Headers", "Content-Type")
        self.end_headers()

    def do_OPTIONS(self):
        self._set_headers(204)

    def _read_json_body(self):
        content_length = int(self.headers.get("Content-Length", 0))
        if content_length <= 0:
            return {}
        post_data = self.rfile.read(content_length)
        try:
            return json.loads(post_data.decode("utf-8"))
        except Exception:
            return {}

    def do_GET(self):
        if self.path == "/status":
            avail = self.companion.is_available()
            resp = {
                "available": avail,
                "adapter": self.companion.adapter_path,
                "deviceName": self.companion.adapter_name,
                "advertising": self.companion.is_advertising,
                "scanning": self.companion.is_scanning,
                "hotspot": self.companion.hotspot_state
            }
            self._set_headers(200)
            self.wfile.write(json.dumps(resp).encode("utf-8"))
        elif self.path == "/peers":
            peers = self.companion.get_discovered_peers()
            self._set_headers(200)
            self.wfile.write(json.dumps(peers).encode("utf-8"))
        elif self.path == "/network-info":
            info = self.companion.get_wifi_network_info()
            self._set_headers(200)
            self.wfile.write(json.dumps(info).encode("utf-8"))
        elif self.path == "/hotspot/status":
            self._set_headers(200)
            self.wfile.write(json.dumps(self.companion.hotspot_state).encode("utf-8"))
        else:
            self._set_headers(404)
            self.wfile.write(b'{"error": "Not found"}')

    def do_POST(self):
        try:
            if self.path == "/start":
                adv_ok = self.companion.start_advertising()
                scan_ok = self.companion.start_scanning()
                self._set_headers(200)
                self.wfile.write(json.dumps({"ok": adv_ok and scan_ok, "advertising": self.companion.is_advertising, "scanning": self.companion.is_scanning}).encode("utf-8"))
            elif self.path == "/stop":
                self.companion.stop_advertising()
                self.companion.stop_scanning()
                self._set_headers(200)
                self.wfile.write(b'{"ok": true}')
            elif self.path == "/pair":
                body = self._read_json_body()
                addr = body.get("address") or body.get("path")
                payload = body.get("payload", {})
                timeout = body.get("timeout", 45)
                res = self.companion.initiate_pairing(addr, payload, timeout_secs=timeout)
                self._set_headers(200)
                self.wfile.write(json.dumps(res).encode("utf-8"))
            elif self.path == "/hotspot/start":
                body = self._read_json_body()
                res = self.companion.start_hotspot(ssid=body.get("ssid"), passphrase=body.get("passphrase"))
                self._set_headers(200)
                self.wfile.write(json.dumps(res).encode("utf-8"))
            elif self.path == "/hotspot/stop":
                res = self.companion.stop_hotspot()
                self._set_headers(200)
                self.wfile.write(json.dumps(res).encode("utf-8"))
            elif self.path == "/hotspot/connect":
                body = self._read_json_body()
                res = self.companion.connect_hotspot(body.get("ssid"), body.get("passphrase"))
                self._set_headers(200)
                self.wfile.write(json.dumps(res).encode("utf-8"))
            else:
                self._set_headers(404)
                self.wfile.write(b'{"error": "Not found"}')
        except Exception as e:
            print(f"[BleCompanion] Error in do_POST {self.path}: {e}", file=sys.stderr)
            self._set_headers(500)
            self.wfile.write(json.dumps({"ok": False, "error": str(e)}).encode("utf-8"))

    def log_message(self, format, *args):
        # Silent logging for health checks
        pass


def main():
    parser = argparse.ArgumentParser(description="Teilen BLE Companion for Linux")
    parser.add_argument("--backend-port", type=int, default=45890, help="Spring Boot backend port (default: 45890)")
    parser.add_argument("--control-port", type=int, default=45892, help="Companion HTTP control port (default: 45892)")
    args = parser.parse_args()

    # Start GLib main loop in a background thread
    loop = GLib.MainLoop()
    loop_thread = threading.Thread(target=loop.run, daemon=True)
    loop_thread.start()

    companion = BleCompanion(backend_port=args.backend_port, control_port=args.control_port)

    ControlHandler.companion = companion
    server = ThreadingHTTPServer(("127.0.0.1", args.control_port), ControlHandler)
    print(f"[BleCompanion] Control server listening on http://127.0.0.1:{args.control_port}")

    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("[BleCompanion] Shutting down...")
        companion.stop_advertising()
        companion.stop_scanning()
        companion.stop_hotspot()
        server.server_close()


if __name__ == "__main__":
    main()
