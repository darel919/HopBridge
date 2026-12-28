import base64
import http.client
import ipaddress
import json
import os
import re
import shlex
import socket
import ssl
import subprocess
import sys
import time
import uuid
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import parse_qsl, urlencode, urlsplit


TEST_PACKAGE = "com.github.darel919.net2share.test"
TEST_RUNNER = f"{TEST_PACKAGE}/androidx.test.runner.AndroidJUnitRunner"
TEST_CLASS = "com.github.darel919.net2share.hotspot.DedicatedLabAcceptanceTest"
FIXTURE_NAMES = (
    "net2share-lab-session.json",
    "net2share-lab-metrics.json",
    "net2share-lab-cycles.json",
)
MAX_PROBE_BYTES = 16 * 1024


def run(command, check=True):
    result = subprocess.run(command, capture_output=True, text=True, check=False)
    if check and result.returncode != 0:
        raise RuntimeError(f"{Path(command[0]).name} exited with status {result.returncode}.")
    return result


def adb(serial, *arguments, check=True):
    return run(["adb", "-s", serial, *arguments], check=check)


def require_environment():
    expected = (
        "ANDROID_SERIAL",
        "NET2SHARE_LAB_EXPECTED_MODEL",
        "NET2SHARE_LAB_CLIENT_INTERFACE",
        "NET2SHARE_LAB_PROBE_URL",
        "NET2SHARE_LAB_EVIDENCE",
    )
    missing = [name for name in expected if not os.environ.get(name)]
    if missing:
        raise RuntimeError(f"Missing dedicated lab configuration: {', '.join(missing)}.")
    return {name: os.environ[name] for name in expected}


def verify_device(serial, expected_model):
    run(["adb", "start-server"])
    output = run(["adb", "devices", "-l"]).stdout.splitlines()[1:]
    devices = [line.split() for line in output if line.strip()]
    if len(devices) != 1 or len(devices[0]) < 2 or devices[0][1] != "device" or devices[0][0] != serial:
        raise RuntimeError("The owned lab must have exactly one authorized Android device attached.")
    model = adb(serial, "shell", "getprop", "ro.product.model").stdout.strip()
    if model != expected_model:
        raise RuntimeError("The attached Android model does not match the explicitly provisioned lab model.")
    return {
        "model": model,
        "apiLevel": adb(serial, "shell", "getprop", "ro.build.version.sdk").stdout.strip(),
        "androidRelease": adb(serial, "shell", "getprop", "ro.build.version.release").stdout.strip(),
        "buildFingerprint": adb(serial, "shell", "getprop", "ro.build.fingerprint").stdout.strip(),
    }


def run_instrumentation(serial, method, probe_url=None):
    class_name = f"{TEST_CLASS}#{method}"
    arguments = ["am", "instrument", "-w", "-e", "class", class_name]
    if probe_url:
        arguments.extend(["-e", "net2shareLabProbeUrl", probe_url])
    command = shlex.join(arguments + [TEST_RUNNER])
    result = adb(serial, "shell", command, check=False)
    if result.returncode != 0 or "FAILURES!!!" in result.stdout:
        raise RuntimeError(f"Physical instrumentation method {method} failed.")
    if "OK (1 test)" not in result.stdout:
        raise RuntimeError(f"Physical instrumentation method {method} did not report one passing test.")


def read_private_json(serial, name):
    result = adb(serial, "exec-out", "run-as", TEST_PACKAGE, "cat", f"cache/{name}")
    return json.loads(result.stdout)


def remove_private_fixtures(serial):
    paths = " ".join(f"cache/{name}" for name in FIXTURE_NAMES)
    conditions = " && ".join(f"test ! -e cache/{shlex.quote(name)}" for name in FIXTURE_NAMES)
    command = shlex.join(["run-as", TEST_PACKAGE, "sh", "-c", f"rm -f {paths} && {conditions}"])
    adb(serial, "shell", command)


def remove_private_fixture(serial, name):
    path = f"cache/{shlex.quote(name)}"
    command = shlex.join(["run-as", TEST_PACKAGE, "sh", "-c", f"rm -f {path} && test ! -e {path}"])
    adb(serial, "shell", command)


def validate_probe_url(value):
    parsed = urlsplit(value)
    if parsed.scheme != "https" or not parsed.hostname or parsed.port not in (None, 443):
        raise RuntimeError("The controlled probe must be an HTTPS URL on port 443.")
    if parsed.username or parsed.password or parsed.fragment:
        raise RuntimeError("The controlled probe URL cannot contain credentials or a fragment.")
    if len(value) > 3072 or any(ord(character) < 32 for character in value):
        raise RuntimeError("The controlled probe URL contains unsupported characters.")
    if any(key == "net2share_request_id" for key, _ in parse_qsl(parsed.query, keep_blank_values=True)):
        raise RuntimeError("The controlled probe URL must not already define net2share_request_id.")
    return parsed


def check_wifi_client(interface):
    result = run(["nmcli", "-g", "GENERAL.TYPE,GENERAL.STATE", "device", "show", interface])
    fields = [line.strip().lower() for line in result.stdout.splitlines()]
    if len(fields) < 2 or fields[0] != "wifi" or "disconnected" not in fields[1]:
        raise RuntimeError("The dedicated Wi-Fi client interface must be disconnected before the lab run.")


def create_client_connection(interface, fixture, run_id):
    profile = f"net2share-lab-{run_id}-{uuid.uuid4().hex[:8]}"
    try:
        run(
            [
                "nmcli",
                "connection",
                "add",
                "type",
                "wifi",
                "ifname",
                interface,
                "con-name",
                profile,
                "ssid",
                fixture["ssid"],
                "wifi-sec.key-mgmt",
                "wpa-psk",
                "wifi-sec.psk",
                fixture["wifiPassword"],
                "connection.autoconnect",
                "no",
                "ipv4.method",
                "auto",
                "ipv6.method",
                "auto",
            ]
        )
        run(["nmcli", "connection", "up", profile, "ifname", interface])
        verify_proxy_route(interface, fixture["proxyHost"])
    except Exception:
        remove_client_connection(profile)
        raise
    return profile


def verify_proxy_route(interface, proxy_host):
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        result = run(["ip", "route", "get", proxy_host], check=False)
        device = re.search(r"\bdev\s+(\S+)", result.stdout)
        if result.returncode == 0 and device and device.group(1) == interface:
            return
        time.sleep(1)
    raise RuntimeError("The proxy address did not route through the dedicated Wi-Fi client interface.")


def remove_client_connection(profile):
    run(["nmcli", "connection", "down", profile], check=False)
    existing = run(["nmcli", "-g", "NAME", "connection", "show"]).stdout.splitlines()
    if profile in existing:
        run(["nmcli", "connection", "delete", profile])
    existing = run(["nmcli", "-g", "NAME", "connection", "show"]).stdout.splitlines()
    if profile in existing:
        raise RuntimeError("The temporary dedicated lab Wi-Fi profile could not be removed.")


def send_connect(fixture, destination, expected_status):
    host, port = fixture["proxyHost"], int(fixture["proxyPort"])
    username = fixture["proxyUsername"]
    password = fixture["proxyPassword"]
    credential = base64.b64encode(f"{username}:{password}".encode()).decode("ascii")
    destination_authority = f"[{destination}]:443" if ":" in destination else f"{destination}:443"
    connection = socket.create_connection((host, port), timeout=15)
    try:
        request = (
            f"CONNECT {destination_authority} HTTP/1.1\r\n"
            f"Host: {destination_authority}\r\n"
            f"Proxy-Authorization: Basic {credential}\r\n"
            "Proxy-Connection: close\r\n\r\n"
        )
        connection.sendall(request.encode("ascii"))
        response = http.client.HTTPResponse(connection)
        response.begin()
        status = response.status
        response.close()
        if status != expected_status:
            raise RuntimeError(f"The physical proxy returned HTTP {status}; expected HTTP {expected_status}.")
    finally:
        connection.close()


def fetch_controlled_probe(fixture, probe):
    request_id = str(uuid.uuid4())
    query = parse_qsl(probe.query, keep_blank_values=True)
    query.append(("net2share_request_id", request_id))
    target = probe.path or "/"
    if query:
        target = f"{target}?{urlencode(query)}"
    tcp = socket.create_connection((fixture["proxyHost"], int(fixture["proxyPort"])), timeout=15)
    credential = base64.b64encode(f"{fixture['proxyUsername']}:{fixture['proxyPassword']}".encode()).decode("ascii")
    host_header = f"[{probe.hostname}]" if ":" in probe.hostname else probe.hostname
    authority = f"{host_header}:443"
    try:
        tcp.sendall(
            (
                f"CONNECT {authority} HTTP/1.1\r\nHost: {authority}\r\n"
                f"Proxy-Authorization: Basic {credential}\r\nProxy-Connection: keep-alive\r\n\r\n"
            ).encode("ascii")
        )
        tunnel = http.client.HTTPResponse(tcp)
        tunnel.begin()
        status = tunnel.status
        tunnel.close()
        if status != 200:
            raise RuntimeError(f"The authorized client CONNECT returned HTTP {status}.")
        tls = ssl.create_default_context().wrap_socket(tcp, server_hostname=probe.hostname)
        try:
            tls.sendall(
                (
                    f"GET {target} HTTP/1.1\r\nHost: {host_header}\r\nAccept: application/json\r\n"
                    "Cache-Control: no-store\r\nConnection: close\r\n\r\n"
                ).encode("ascii")
            )
            response = http.client.HTTPResponse(tls)
            response.begin()
            body = response.read(MAX_PROBE_BYTES + 1)
            if response.status != 200 or len(body) > MAX_PROBE_BYTES:
                raise RuntimeError("The controlled HTTPS origin returned an invalid response.")
        finally:
            tls.close()
    finally:
        tcp.close()
    payload = json.loads(body)
    if payload.get("requestId") != request_id:
        raise RuntimeError("The controlled HTTPS response did not echo the fresh request ID.")
    try:
        observed = ipaddress.ip_address(payload.get("sourceAddress", ""))
    except (TypeError, ValueError) as failure:
        raise RuntimeError("The controlled HTTPS response source address was invalid.") from failure
    family = "IPv4" if observed.version == 4 else "IPv6"
    if not observed.is_global or payload.get("addressFamily") != family:
        raise RuntimeError("The controlled HTTPS response did not return a valid public source address and family.")
    timestamp = payload.get("timestampMillis")
    if not isinstance(timestamp, int) or abs(int(time.time() * 1000) - timestamp) > 5 * 60 * 1000:
        raise RuntimeError("The controlled HTTPS response timestamp was stale or invalid.")
    return {"requestId": request_id, "probeAddressFamily": family}


def write_evidence(path, evidence):
    destination = Path(path)
    destination.parent.mkdir(parents=True, exist_ok=True)
    destination.write_text(json.dumps(evidence, indent=2, sort_keys=True) + "\n", encoding="utf-8")


def run_connected_probe(settings, probe, evidence, state):
    serial = settings["ANDROID_SERIAL"]
    interface = settings["NET2SHARE_LAB_CLIENT_INTERFACE"]
    evidence["device"] = verify_device(serial, settings["NET2SHARE_LAB_EXPECTED_MODEL"])
    check_wifi_client(interface)
    run_instrumentation(serial, "startsRealHotspotAndWaitsForControlledSourceProbe", settings["NET2SHARE_LAB_PROBE_URL"])
    state["sessionStarted"] = True
    fixture = read_private_json(serial, "net2share-lab-session.json")
    remove_private_fixture(serial, "net2share-lab-session.json")
    evidence["tabletProbeAddressFamily"] = fixture.get("probeAddressFamily")
    evidence["checks"]["realHotspotAndTabletProbe"] = "passed"
    run_id = re.sub(r"[^A-Za-z0-9_-]", "", os.environ.get("GITHUB_RUN_ID", "local"))[:24] or "local"
    state["profile"] = create_client_connection(interface, fixture, run_id)
    evidence["checks"]["ownedClientJoinedHotspot"] = "passed"
    send_connect(fixture, probe.hostname, 503)
    run_instrumentation(serial, "approvesOnlyTheClientThatReachedTheRealHotspotProxy")
    evidence["checks"]["ownerApprovedConnectedClient"] = "passed"
    evidence.update(fetch_controlled_probe(fixture, probe))
    run_instrumentation(serial, "recordsSuccessfulControlledHttpsRelay")
    metrics = read_private_json(serial, "net2share-lab-metrics.json")
    evidence["sessionBytesToInternet"] = metrics.get("bytesToInternet")
    evidence["sessionBytesFromInternet"] = metrics.get("bytesFromInternet")
    evidence["checks"]["authorizedClientControlledHttpsRelay"] = "passed"
    run_instrumentation(serial, "stopsTheOwnedLabHotspotSession")
    remove_client_connection(state["profile"])
    state["profile"] = None


def run_cycle_acceptance(serial, evidence):
    run_instrumentation(serial, "completesTenRealHotspotStartStopCycles")
    cycle_metrics = read_private_json(serial, "net2share-lab-cycles.json")
    evidence["startStopCycleDurationsMillis"] = cycle_metrics.get("durationsMillis")
    evidence["checks"]["A02StartStopCyclePortion"] = "passed"


def cleanup_lab(settings, state):
    failures = []
    profile = state.get("profile")
    if profile:
        try:
            remove_client_connection(profile)
        except Exception as failure:
            failures.append(str(failure))
    serial = settings["ANDROID_SERIAL"]
    if state.get("sessionStarted"):
        try:
            run_instrumentation(serial, "stopsTheOwnedLabHotspotSession")
        except Exception as failure:
            failures.append(str(failure))
    try:
        remove_private_fixtures(serial)
    except Exception as failure:
        failures.append(str(failure))
    return failures


def main():
    settings = require_environment()
    probe = validate_probe_url(settings["NET2SHARE_LAB_PROBE_URL"])
    evidence = {"startedAtUtc": datetime.now(timezone.utc).isoformat(), "testedSha": os.environ.get("GITHUB_SHA"), "result": "incomplete", "checks": {}}
    state = {"profile": None, "sessionStarted": False}
    return_code = 1
    try:
        run_connected_probe(settings, probe, evidence, state)
        run_cycle_acceptance(settings["ANDROID_SERIAL"], evidence)
        evidence["result"] = "real-device-slice-passed"
        return_code = 0
    except Exception as failure:
        evidence["result"] = "failed"
        evidence["failure"] = str(failure)
    finally:
        cleanup_failures = cleanup_lab(settings, state)
        if cleanup_failures:
            evidence["cleanupFailures"] = cleanup_failures
            evidence["result"] = "failed"
            evidence.setdefault("failure", "The physical lab session cleanup did not complete.")
            return_code = 1
        evidence["finishedAtUtc"] = datetime.now(timezone.utc).isoformat()
        write_evidence(settings["NET2SHARE_LAB_EVIDENCE"], evidence)
    if return_code != 0:
        raise RuntimeError(evidence["failure"])
    print(f"Physical acceptance slice result: {evidence['result']}")
    print(f"Sanitized evidence: {settings['NET2SHARE_LAB_EVIDENCE']}")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception as error:
        print(str(error), file=sys.stderr)
        sys.exit(1)
