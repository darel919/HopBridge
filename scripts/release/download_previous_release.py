import argparse
import base64
import hashlib
import json
import os
import pathlib
import re
import subprocess
import tempfile
import urllib.error
import urllib.parse
import urllib.request


API_URL = "https://api.github.com/repos/darel919/net2share/releases?per_page=100"
APPLICATION_ID = "com.github.darel919.net2share"
TRUSTED_HOSTS = {
    "api.github.com",
    "github.com",
    "objects.githubusercontent.com",
    "release-assets.githubusercontent.com",
}


class NoRedirectHandler(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, request, file_pointer, code, message, headers, new_url):
        return None


NO_REDIRECT_OPENER = urllib.request.build_opener(NoRedirectHandler())


def request_bytes(url, maximum_bytes, token=None):
    next_url = url
    for redirect_count in range(5):
        parsed = urllib.parse.urlparse(next_url)
        if (
            parsed.scheme != "https"
            or parsed.hostname not in TRUSTED_HOSTS
            or parsed.username is not None
            or parsed.password is not None
            or parsed.fragment is not None
            or parsed.port not in (None, 443)
        ):
            raise SystemExit("A release asset used an untrusted download host.")
        headers = {"Accept": "application/vnd.github+json", "User-Agent": "net2share-release-ci"}
        if token:
            headers["Authorization"] = f"Bearer {token}"
        request = urllib.request.Request(next_url, headers=headers)
        try:
            with NO_REDIRECT_OPENER.open(request, timeout=30) as response:
                data = response.read(maximum_bytes + 1)
                if len(data) > maximum_bytes:
                    raise SystemExit("A release asset exceeded the allowed size.")
                return data
        except urllib.error.HTTPError as failure:
            if failure.code in (301, 302, 303, 307, 308):
                location = failure.headers.get("Location")
                if not location or redirect_count == 4:
                    raise SystemExit("A release asset redirected too many times.")
                next_url = urllib.parse.urljoin(next_url, location)
                token = None
                continue
            if failure.code == 404:
                return None
            raise SystemExit(f"GitHub Releases returned HTTP {failure.code}.")
    raise SystemExit("A release asset could not be downloaded.")


def find_asset(release, name):
    assets = [asset for asset in release.get("assets", []) if asset.get("name") == name]
    return assets[0] if len(assets) == 1 else None


def verify_manifest(manifest_bytes, signature_text, public_key_bytes):
    with tempfile.TemporaryDirectory() as temporary_path:
        temporary_directory = pathlib.Path(temporary_path)
        public_key_der = temporary_directory / "public-key.der"
        public_key_pem = temporary_directory / "public-key.pem"
        manifest_path = temporary_directory / "update.json"
        signature_path = temporary_directory / "update.json.sig.der"
        public_key_der.write_bytes(public_key_bytes)
        manifest_path.write_bytes(manifest_bytes)
        signature_path.write_bytes(base64.b64decode(signature_text, validate=True))
        subprocess.run(
            ["openssl", "pkey", "-pubin", "-inform", "DER", "-in", str(public_key_der), "-out", str(public_key_pem)],
            check=True,
            stdout=subprocess.DEVNULL,
        )
        subprocess.run(
            ["openssl", "dgst", "-sha256", "-verify", str(public_key_pem), "-signature", str(signature_path), str(manifest_path)],
            check=True,
            stdout=subprocess.DEVNULL,
        )
    manifest = json.loads(manifest_bytes)
    if manifest.get("applicationId") != APPLICATION_ID:
        raise SystemExit("A previous release targets a different application.")
    if manifest.get("assetName") != f"net2share-{manifest.get('versionName')}.apk":
        raise SystemExit("A previous release has an invalid APK name.")
    if not re.fullmatch(r"[0-9a-f]{40}", manifest.get("commitSha", "")):
        raise SystemExit("A previous release has an invalid commit SHA.")
    if not re.fullmatch(r"[0-9a-f]{64}", manifest.get("sha256", "")):
        raise SystemExit("A previous release has an invalid APK checksum.")
    if manifest.get("size", 0) <= 0:
        raise SystemExit("A previous release has an invalid APK size.")
    return manifest


def download_previous_release(output_path, version_code, latest_stable):
    token = os.environ.get("GITHUB_TOKEN")
    response = request_bytes(API_URL, 8 * 1024 * 1024, token)
    if response is None:
        write_output("has_previous", "false")
        return
    releases = json.loads(response)
    public_key = base64.b64decode(os.environ["UPDATE_MANIFEST_PUBLIC_KEY_X509_B64"], validate=True)
    releases_with_manifests = []
    for release in releases:
        if release.get("draft") or release.get("prerelease"):
            continue
        manifest_asset = find_asset(release, "update.json")
        signature_asset = find_asset(release, "update.json.sig")
        if manifest_asset is None and signature_asset is None:
            continue
        if manifest_asset is None or signature_asset is None:
            raise SystemExit("A published stable release is missing its signed update manifest.")
        manifest_bytes = request_bytes(manifest_asset["browser_download_url"], 64 * 1024)
        signature_bytes = request_bytes(signature_asset["browser_download_url"], 4 * 1024)
        if manifest_bytes is None or signature_bytes is None:
            raise SystemExit("A published stable release is missing its signed update assets.")
        manifest = verify_manifest(manifest_bytes, signature_bytes.decode("utf-8"), public_key)
        if release.get("tag_name") != f"v{manifest['versionName']}":
            raise SystemExit("A published stable release tag does not match its signed version.")
        apk_asset = find_asset(release, manifest["assetName"])
        if apk_asset is None or apk_asset["size"] != manifest["size"]:
            raise SystemExit("A previous stable release is missing its signed APK asset.")
        releases_with_manifests.append((manifest["versionCode"], manifest, apk_asset))
    if latest_stable and releases_with_manifests:
        target = max(releases_with_manifests, key=lambda candidate: candidate[0])
        version_code = target[0]
        write_output("target_version_code", str(target[0]))
        write_output("target_version_name", target[1]["versionName"])
    candidates = [candidate for candidate in releases_with_manifests if candidate[0] < version_code]
    if not candidates:
        write_output("has_previous", "false")
        return
    _, manifest, apk_asset = max(candidates, key=lambda candidate: candidate[0])
    apk_bytes = request_bytes(apk_asset["browser_download_url"], manifest["size"])
    if apk_bytes is None or len(apk_bytes) != manifest["size"]:
        raise SystemExit("The previous stable APK could not be downloaded completely.")
    if hashlib.sha256(apk_bytes).hexdigest() != manifest["sha256"]:
        raise SystemExit("The previous stable APK checksum does not match its signed manifest.")
    output_path.parent.mkdir(parents=True, exist_ok=True)
    output_path.write_bytes(apk_bytes)
    write_output("has_previous", "true")


def write_output(name, value):
    output_file = os.environ.get("GITHUB_OUTPUT")
    if output_file:
        with pathlib.Path(output_file).open("a", encoding="utf-8") as output:
            output.write(f"{name}={value}\n")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--output", required=True, type=pathlib.Path)
    parser.add_argument("--version-code", type=int, default=0)
    parser.add_argument("--latest-stable", action="store_true")
    arguments = parser.parse_args()
    download_previous_release(arguments.output, arguments.version_code, arguments.latest_stable)


if __name__ == "__main__":
    main()
