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


API_ROOT = "https://api.github.com"
REPOSITORY = "darel919/net2share"
APPLICATION_ID = "com.github.darel919.net2share"
EXPECTED_ASSET_COUNT = 5
TRUSTED_HOSTS = {
    "api.github.com",
    "github.com",
    "objects.githubusercontent.com",
    "release-assets.githubusercontent.com",
    "uploads.github.com",
}


class NoRedirectHandler(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, request, file_pointer, code, message, headers, new_url):
        return None


NO_REDIRECT_OPENER = urllib.request.build_opener(NoRedirectHandler())


class GitHubApi:
    def __init__(self, token):
        self.token = token

    def request(self, method, path, body=None, accept="application/vnd.github+json"):
        url = path if path.startswith("https://") else f"{API_ROOT}{path}"
        data = None
        if body is not None:
            data = json.dumps(body, separators=(",", ":")).encode("utf-8")
        for redirect_count in range(5):
            parsed = urllib.parse.urlparse(url)
            if (
                parsed.scheme != "https"
                or parsed.hostname not in TRUSTED_HOSTS
                or parsed.username is not None
                or parsed.password is not None
                or parsed.fragment is not None
                or parsed.port not in (None, 443)
            ):
                raise RuntimeError("A GitHub API response used an untrusted host.")
            headers = {
                "Accept": accept,
                "User-Agent": "net2share-release-workflow",
                "X-GitHub-Api-Version": "2022-11-28",
            }
            if parsed.hostname in {"api.github.com", "uploads.github.com"}:
                headers["Authorization"] = f"Bearer {self.token}"
            if body is not None:
                headers["Content-Type"] = "application/json"
            request = urllib.request.Request(url, data=data, headers=headers, method=method)
            try:
                with NO_REDIRECT_OPENER.open(request, timeout=60) as response:
                    return response.status, response.read()
            except urllib.error.HTTPError as failure:
                if failure.code == 404:
                    return failure.code, None
                if method == "GET" and failure.code in (301, 302, 303, 307, 308):
                    location = failure.headers.get("Location")
                    if location is None or redirect_count == 4:
                        raise RuntimeError("A GitHub release asset redirected too many times.") from failure
                    url = urllib.parse.urljoin(url, location)
                    continue
                details = failure.read(4096).decode("utf-8", errors="replace")
                raise RuntimeError(f"GitHub API {method} {path} failed with HTTP {failure.code}: {details}") from failure
        raise RuntimeError("A GitHub release asset could not be downloaded.")

    def json(self, method, path, body=None):
        status, payload = self.request(method, path, body)
        if payload is None:
            return None
        return json.loads(payload)

    def release_asset_bytes(self, release, name):
        matches = [asset for asset in release.get("assets", []) if asset.get("name") == name]
        if len(matches) != 1:
            raise RuntimeError(f"Release {release.get('tag_name')} has no unique {name} asset.")
        asset = matches[0]
        _, payload = self.request("GET", asset["url"], accept="application/octet-stream")
        if payload is None or len(payload) != asset.get("size"):
            raise RuntimeError(f"Release asset {name} has an unexpected size.")
        return payload

    def upload_asset(self, release, path):
        upload_url = release["upload_url"].split("{", 1)[0]
        url = f"{upload_url}?{urllib.parse.urlencode({'name': path.name})}"
        parsed = urllib.parse.urlparse(url)
        if (
            parsed.scheme != "https"
            or parsed.hostname not in TRUSTED_HOSTS
            or parsed.username is not None
            or parsed.password is not None
            or parsed.fragment is not None
            or parsed.port not in (None, 443)
        ):
            raise RuntimeError("GitHub returned an untrusted release upload URL.")
        headers = {
            "Accept": "application/vnd.github+json",
            "Authorization": f"Bearer {self.token}",
            "Content-Type": "application/octet-stream",
            "User-Agent": "net2share-release-workflow",
            "X-GitHub-Api-Version": "2022-11-28",
        }
        request = urllib.request.Request(url, data=path.read_bytes(), headers=headers, method="POST")
        try:
            with NO_REDIRECT_OPENER.open(request, timeout=120) as response:
                return json.loads(response.read())
        except urllib.error.HTTPError as failure:
            details = failure.read(4096).decode("utf-8", errors="replace")
            raise RuntimeError(f"Uploading {path.name} failed with HTTP {failure.code}: {details}") from failure


def read_manifest(manifest_bytes, signature_text, public_key_bytes):
    with tempfile.TemporaryDirectory() as temporary_path:
        temporary_directory = pathlib.Path(temporary_path)
        public_der = temporary_directory / "public-key.der"
        public_pem = temporary_directory / "public-key.pem"
        manifest_path = temporary_directory / "update.json"
        signature_path = temporary_directory / "update.json.sig.der"
        public_der.write_bytes(public_key_bytes)
        manifest_path.write_bytes(manifest_bytes)
        signature_path.write_bytes(base64.b64decode(signature_text, validate=True))
        subprocess.run(
            ["openssl", "pkey", "-pubin", "-inform", "DER", "-in", str(public_der), "-out", str(public_pem)],
            check=True,
            stdout=subprocess.DEVNULL,
        )
        subprocess.run(
            ["openssl", "dgst", "-sha256", "-verify", str(public_pem), "-signature", str(signature_path), str(manifest_path)],
            check=True,
            stdout=subprocess.DEVNULL,
        )
    manifest = json.loads(manifest_bytes)
    if manifest.get("applicationId") != APPLICATION_ID:
        raise RuntimeError("The signed manifest targets a different application.")
    version_name = manifest.get("versionName", "")
    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", version_name):
        raise RuntimeError("The signed manifest has an invalid version name.")
    if manifest.get("assetName") != f"net2share-{version_name}.apk":
        raise RuntimeError("The signed manifest has an invalid APK asset name.")
    if not re.fullmatch(r"[0-9a-f]{40}", manifest.get("commitSha", "")):
        raise RuntimeError("The signed manifest has an invalid commit SHA.")
    if not re.fullmatch(r"[0-9a-f]{64}", manifest.get("sha256", "")):
        raise RuntimeError("The signed manifest has an invalid APK checksum.")
    return manifest


def checksum_lines(assets):
    rows = []
    for name in sorted(name for name in assets if name != "SHA256SUMS"):
        rows.append(f"{hashlib.sha256(assets[name]).hexdigest()}  {name}")
    return ("\n".join(rows) + "\n").encode("ascii")


def verify_asset_bytes(assets, tag_name, expected_commit, public_key_bytes):
    required_names = {
        f"net2share-{tag_name[1:]}.apk",
        "SHA256SUMS",
        "update.json",
        "update.json.sig",
        f"net2share-{tag_name[1:]}-source.tar.gz",
    }
    if set(assets) != required_names or len(assets) != EXPECTED_ASSET_COUNT:
        raise RuntimeError("The release does not contain exactly the five required assets.")
    if assets["SHA256SUMS"] != checksum_lines(assets):
        raise RuntimeError("SHA256SUMS does not match the release assets.")
    manifest = read_manifest(assets["update.json"], assets["update.json.sig"].decode("ascii"), public_key_bytes)
    if manifest.get("versionName") != tag_name[1:] or manifest.get("commitSha") != expected_commit:
        raise RuntimeError("The signed release manifest does not match the immutable tag and event commit.")
    apk = assets[manifest["assetName"]]
    if len(apk) != manifest.get("size") or hashlib.sha256(apk).hexdigest() != manifest.get("sha256"):
        raise RuntimeError("The signed release manifest does not match the published APK bytes.")
    if manifest.get("minSdk") != 31 or manifest.get("versionCode", 0) <= 0:
        raise RuntimeError("The signed release manifest has invalid Android version metadata.")
    return manifest


def local_assets(directory, tag_name, expected_commit, public_key_bytes):
    names = [
        f"net2share-{tag_name[1:]}.apk",
        "SHA256SUMS",
        "update.json",
        "update.json.sig",
        f"net2share-{tag_name[1:]}-source.tar.gz",
    ]
    assets = {name: (directory / name).read_bytes() for name in names}
    manifest = verify_asset_bytes(assets, tag_name, expected_commit, public_key_bytes)
    return assets, manifest


def fetch_release_assets(api, release, tag_name, expected_commit, public_key_bytes):
    asset_names = {asset.get("name") for asset in release.get("assets", [])}
    required_names = {
        f"net2share-{tag_name[1:]}.apk",
        "SHA256SUMS",
        "update.json",
        "update.json.sig",
        f"net2share-{tag_name[1:]}-source.tar.gz",
    }
    if asset_names != required_names:
        raise RuntimeError("The published release has missing or unexpected assets.")
    assets = {name: api.release_asset_bytes(release, name) for name in sorted(required_names)}
    return verify_asset_bytes(assets, tag_name, expected_commit, public_key_bytes)


def tag_commit_sha(api, tag_name):
    reference = api.json("GET", f"/repos/{REPOSITORY}/git/ref/tags/{urllib.parse.quote(tag_name, safe='')}")
    if reference is None:
        return None
    target = reference["object"]
    for _ in range(4):
        if target["type"] == "commit":
            return target["sha"]
        if target["type"] != "tag":
            return None
        annotated = api.json("GET", f"/repos/{REPOSITORY}/git/tags/{target['sha']}")
        if annotated is None:
            return None
        target = annotated["object"]
    raise RuntimeError("The release tag has too many nested tag objects.")


def get_latest_manifest(api, public_key_bytes):
    release = api.json("GET", f"/repos/{REPOSITORY}/releases/latest")
    if release is None:
        return None, None
    manifest_bytes = api.release_asset_bytes(release, "update.json")
    signature = api.release_asset_bytes(release, "update.json.sig").decode("ascii")
    manifest = read_manifest(manifest_bytes, signature, public_key_bytes)
    if release.get("tag_name") != f"v{manifest['versionName']}":
        raise RuntimeError("The current latest release tag does not match its signed manifest.")
    return release, manifest


def generate_notes(api, tag_name, commit_sha, run_url):
    generated = api.json(
        "POST",
        f"/repos/{REPOSITORY}/releases/generate-notes",
        {"tag_name": tag_name, "target_commitish": commit_sha},
    )
    body = generated.get("body", "") if generated else ""
    return f"{body.rstrip()}\n\nCI run: {run_url}".strip()


def create_draft(api, tag_name, version_name, commit_sha, run_url):
    notes = generate_notes(api, tag_name, commit_sha, run_url)
    return api.json(
        "POST",
        f"/repos/{REPOSITORY}/releases",
        {
            "tag_name": tag_name,
            "target_commitish": commit_sha,
            "name": f"net2share v{version_name}",
            "body": notes,
            "draft": True,
            "prerelease": False,
            "make_latest": "false",
        },
    )


def ensure_draft_assets(api, release, expected_assets):
    existing = {asset["name"]: asset for asset in release.get("assets", [])}
    for name, asset in existing.items():
        if name not in expected_assets:
            api.request("DELETE", asset["url"])
    existing = {asset["name"]: asset for asset in release.get("assets", []) if asset["name"] in expected_assets}
    for name, content in expected_assets.items():
        asset = existing.get(name)
        if asset is not None:
            remote = api.release_asset_bytes(release, name)
            if remote == content:
                continue
            api.request("DELETE", asset["url"])
        temporary_path = pathlib.Path(tempfile.gettempdir()) / f"net2share-upload-{os.getpid()}-{name}"
        temporary_path.write_bytes(content)
        try:
            api.upload_asset(release, temporary_path)
        finally:
            temporary_path.unlink(missing_ok=True)
        release = api.json("GET", f"/repos/{REPOSITORY}/releases/{release['id']}")
    return api.json("GET", f"/repos/{REPOSITORY}/releases/{release['id']}")


def publish_release(assets_directory, tag_name, version_name, version_code, commit_sha, run_url):
    token = os.environ.get("GITHUB_TOKEN", "")
    public_key_value = os.environ.get("UPDATE_MANIFEST_PUBLIC_KEY_X509_B64", "")
    if not token or not public_key_value:
        raise RuntimeError("The publishing job is missing its GitHub token or public verification key.")
    public_key_bytes = base64.b64decode(public_key_value, validate=True)
    api = GitHubApi(token)
    expected_assets, candidate_manifest = local_assets(assets_directory, tag_name, commit_sha, public_key_bytes)
    if candidate_manifest["versionName"] != version_name or candidate_manifest["versionCode"] != version_code:
        raise RuntimeError("The staged manifest does not match the release workflow version.")
    tag_commit = tag_commit_sha(api, tag_name)
    release = api.json("GET", f"/repos/{REPOSITORY}/releases/tags/{urllib.parse.quote(tag_name, safe='')}")
    if tag_commit is None and release is not None:
        raise RuntimeError("The release exists but its immutable tag is missing.")
    if tag_commit is None:
        api.json("POST", f"/repos/{REPOSITORY}/git/refs", {"ref": f"refs/tags/{tag_name}", "sha": commit_sha})
        tag_commit = tag_commit_sha(api, tag_name)
    if tag_commit != commit_sha:
        raise RuntimeError("The release tag already points at a different commit. Public tags are immutable.")
    if release is not None and not release.get("draft"):
        fetch_release_assets(api, release, tag_name, commit_sha, public_key_bytes)
        verify_latest_order(api, public_key_bytes, version_code, tag_name)
        return
    if release is None:
        release = create_draft(api, tag_name, version_name, commit_sha, run_url)
        if release is None:
            raise RuntimeError("GitHub did not create the private draft release.")
    if not release.get("draft") or release.get("tag_name") != tag_name:
        raise RuntimeError("The existing release is not a reusable draft for this tag.")
    ensure_tag_matches(api, tag_name, commit_sha)
    release = ensure_draft_assets(api, release, expected_assets)
    fetched_manifest = fetch_release_assets(api, release, tag_name, commit_sha, public_key_bytes)
    if fetched_manifest["versionCode"] != version_code:
        raise RuntimeError("The validated draft has a different release version code.")
    _, latest_manifest = get_latest_manifest(api, public_key_bytes)
    latest_code = latest_manifest["versionCode"] if latest_manifest is not None else 0
    make_latest = version_code > latest_code
    published = api.json(
        "PATCH",
        f"/repos/{REPOSITORY}/releases/{release['id']}",
        {"draft": False, "prerelease": False, "make_latest": "true" if make_latest else "false"},
    )
    if published is None or published.get("draft") or published.get("prerelease"):
        raise RuntimeError("GitHub did not publish the validated stable release.")
    public_release = api.json("GET", f"/repos/{REPOSITORY}/releases/tags/{urllib.parse.quote(tag_name, safe='')}")
    if public_release is None or public_release.get("draft") or public_release.get("prerelease"):
        raise RuntimeError("The release is not visible as a stable public GitHub Release.")
    fetch_release_assets(api, public_release, tag_name, commit_sha, public_key_bytes)
    verify_latest_order(api, public_key_bytes, version_code, tag_name)


def validate_local_candidate(assets_directory, tag_name, version_name, version_code, commit_sha):
    expected_names = {
        f"net2share-{version_name}.apk",
        f"net2share-{version_name}-source.tar.gz",
        "SHA256SUMS",
        "update.json",
        "update.json.sig",
    }
    if {path.name for path in assets_directory.iterdir()} != expected_names:
        raise RuntimeError("The staged candidate does not contain exactly the five required release assets.")
    public_key_value = os.environ.get("UPDATE_MANIFEST_PUBLIC_KEY_X509_B64", "")
    if not public_key_value:
        raise RuntimeError("The local release validation is missing the public verification key.")
    public_key_bytes = base64.b64decode(public_key_value, validate=True)
    _, manifest = local_assets(assets_directory, tag_name, commit_sha, public_key_bytes)
    if manifest["versionName"] != version_name or manifest["versionCode"] != version_code:
        raise RuntimeError("The staged manifest does not match the release workflow version.")


def ensure_tag_matches(api, tag_name, commit_sha):
    actual = tag_commit_sha(api, tag_name)
    if actual != commit_sha:
        raise RuntimeError("The release tag does not point to the pushed event SHA.")


def verify_latest_order(api, public_key_bytes, version_code, tag_name):
    latest_release, latest_manifest = get_latest_manifest(api, public_key_bytes)
    if latest_manifest is None:
        raise RuntimeError("The public latest-release endpoint did not return a stable release.")
    if latest_manifest["versionCode"] < version_code:
        raise RuntimeError("The public latest-release endpoint is older than the release just published.")
    if latest_manifest["versionCode"] == version_code and latest_release.get("tag_name") != tag_name:
        raise RuntimeError("A different public release already uses this version code.")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--assets", required=True, type=pathlib.Path)
    parser.add_argument("--tag", required=True)
    parser.add_argument("--version-name", required=True)
    parser.add_argument("--version-code", required=True, type=int)
    parser.add_argument("--commit", required=True)
    parser.add_argument("--run-url", required=True)
    parser.add_argument("--validate-only", action="store_true")
    arguments = parser.parse_args()
    try:
        if arguments.validate_only:
            validate_local_candidate(
                arguments.assets,
                arguments.tag,
                arguments.version_name,
                arguments.version_code,
                arguments.commit,
            )
        else:
            publish_release(
                arguments.assets,
                arguments.tag,
                arguments.version_name,
                arguments.version_code,
                arguments.commit,
                arguments.run_url,
            )
    except Exception as failure:
        print(f"::error::{failure}")
        raise


if __name__ == "__main__":
    main()
