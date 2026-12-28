import argparse
import base64
import hashlib
import json
import os
import pathlib
import shutil
import subprocess
import tempfile


APPLICATION_ID = "com.github.darel919.net2share"
PRIVATE_KEY_ENV = "UPDATE_SIGNING_PRIVATE_KEY_FILE"
PUBLIC_KEY_ENV = "UPDATE_MANIFEST_PUBLIC_KEY_X509_B64"


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def verify_signing_keys(private_key, public_key_bytes, temporary_directory):
    configured_public_key = temporary_directory / "configured-public-key.der"
    configured_public_key.write_bytes(public_key_bytes)
    derived_public_key = subprocess.check_output(
        ["openssl", "pkey", "-in", str(private_key), "-pubout", "-outform", "DER"],
    )
    if derived_public_key != configured_public_key.read_bytes():
        raise SystemExit("The manifest signing key does not match the configured public key.")


def sign_manifest(manifest_path, private_key, public_key_bytes, output_directory):
    with tempfile.TemporaryDirectory() as temporary_path:
        temporary_directory = pathlib.Path(temporary_path)
        verify_signing_keys(private_key, public_key_bytes, temporary_directory)
        signature_path = output_directory / "update.json.der"
        subprocess.run(
            ["openssl", "dgst", "-sha256", "-sign", str(private_key), "-out", str(signature_path), str(manifest_path)],
            check=True,
        )
        public_key_der = temporary_directory / "public-key.der"
        public_key_pem = temporary_directory / "public-key.pem"
        public_key_der.write_bytes(public_key_bytes)
        subprocess.run(
            ["openssl", "pkey", "-pubin", "-inform", "DER", "-in", str(public_key_der), "-out", str(public_key_pem)],
            check=True,
        )
        subprocess.run(
            ["openssl", "dgst", "-sha256", "-verify", str(public_key_pem), "-signature", str(signature_path), str(manifest_path)],
            check=True,
            stdout=subprocess.DEVNULL,
        )
        (output_directory / "update.json.sig").write_text(base64.b64encode(signature_path.read_bytes()).decode("ascii"), encoding="ascii")
        signature_path.unlink()


def write_source_archive(commit_sha, version_name, output_directory):
    destination = output_directory / f"net2share-{version_name}-source.tar.gz"
    with destination.open("wb") as target:
        subprocess.run(
            ["git", "archive", "--format=tar.gz", "--prefix=net2share/", commit_sha],
            check=True,
            stdout=target,
        )


def write_checksums(output_directory):
    asset_paths = sorted(path for path in output_directory.iterdir() if path.is_file() and path.name != "SHA256SUMS")
    lines = [f"{sha256(path)}  {path.name}" for path in asset_paths]
    (output_directory / "SHA256SUMS").write_text("\n".join(lines) + "\n", encoding="ascii")


def prepare_assets(apk_path, output_directory):
    version_code = int(os.environ["RELEASE_VERSION_CODE"])
    version_name = os.environ["RELEASE_VERSION_NAME"]
    commit_sha = os.environ["GITHUB_SHA"]
    private_key_value = os.environ.get(PRIVATE_KEY_ENV, "")
    public_key_value = os.environ.get(PUBLIC_KEY_ENV, "")
    if not version_code or not version_name or len(commit_sha) != 40:
        raise SystemExit("Release version or event commit metadata is invalid.")
    if not private_key_value or not public_key_value:
        raise SystemExit("Manifest signing keys are missing from the protected release environment.")
    private_key = pathlib.Path(private_key_value)
    if not private_key.is_file():
        raise SystemExit("The manifest signing key file was not created.")
    public_key_bytes = base64.b64decode(public_key_value, validate=True)
    output_directory.mkdir(parents=True, exist_ok=True)
    asset_name = f"net2share-{version_name}.apk"
    apk_asset = output_directory / asset_name
    shutil.copyfile(apk_path, apk_asset)
    manifest = {
        "applicationId": APPLICATION_ID,
        "assetName": asset_name,
        "commitSha": commit_sha,
        "minSdk": 31,
        "sha256": sha256(apk_asset),
        "size": apk_asset.stat().st_size,
        "versionCode": version_code,
        "versionName": version_name,
    }
    manifest_path = output_directory / "update.json"
    manifest_path.write_bytes(json.dumps(manifest, sort_keys=True, separators=(",", ":")).encode("utf-8"))
    sign_manifest(manifest_path, private_key, public_key_bytes, output_directory)
    write_source_archive(commit_sha, version_name, output_directory)
    write_checksums(output_directory)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--apk", required=True, type=pathlib.Path)
    parser.add_argument("--output", required=True, type=pathlib.Path)
    arguments = parser.parse_args()
    prepare_assets(arguments.apk, arguments.output)


if __name__ == "__main__":
    main()
