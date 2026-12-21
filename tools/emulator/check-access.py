"""Check the exact installed artifacts against this run's private fixture."""
from base64 import b64encode
from hashlib import sha256
from pathlib import Path
import ssl
import subprocess
import sys
import zipfile


class AuditFailure(ValueError):
    """An observed leak or trust override, distinct from an incomplete fixture."""


def reject_if(found, reason):
    if found:
        raise AuditFailure(reason)


def require(clean, reason):
    if not clean:
        raise ValueError(reason)


def audit(servers, output, aapt):
    password = (servers / "http.pass").read_bytes().strip()
    require(len(password) == 20, "missing password")
    sensitive = [password, b64encode(password), b64encode(b"gate:" + password)]
    for name in ("tls/ca.key", "tls/other-ca.key"):
        require(not (servers / name).exists(), "leftover certificate signing key")
    for name in ("pp_ed25519", "sshd/host_ed25519", "tls/server.key"):
        key = (servers / name).read_bytes()
        require(b"PRIVATE KEY-----" in key, "missing fixture key")
        sensitive.extend([key.strip(), b64encode(key)])
    certificates = []
    for name in ("ca.pem", "other-ca.pem"):
        pem = (servers / "tls" / name).read_text()
        der = ssl.PEM_cert_to_DER_cert(pem)
        certificates.extend([pem.strip().encode(), der, b64encode(der)])

    def clean(data):
        reject_if(any(secret in data for secret in sensitive), "credential in artifact or report")

    # The tester is a positive control for the trust override. Check the actual
    # platform method reference as well as a marker that survives minification.
    markers = (b"gate-ca", b"setDefaultSSLSocketFactory")
    app = output / "apks" / "app-scenario.apk"
    tester = output / "apks" / "devicetest-debug.apk"
    for artifact in (app, tester, output / "apks" / "devicetest-debug-androidTest.apk"):
        found = set()
        with zipfile.ZipFile(artifact) as apk:
            for entry in apk.infolist():
                data = apk.read(entry)
                clean(data)
                if artifact == app:
                    reject_if(any(cert in data for cert in certificates), "fixture certificate in app")
                if entry.filename.endswith(".dex"):
                    found.update(marker for marker in markers if marker in data)
        if artifact == tester:
            require(found == set(markers), "missing tester trust control")
        if artifact == app:
            reject_if(found, "test trust override in app")

    manifest = subprocess.check_output(
        [aapt, "dump", "xmltree", "--file", "AndroidManifest.xml", app], timeout=15
    )
    require(b"E: application" in manifest, "missing application")
    reject_if(b"networkSecurityConfig" in manifest, "custom network security configuration")
    for report in (*output.glob("*-scenario-*.txt"), servers / "http.log", servers / "sshd/sshd.log"):
        data = report.read_bytes()
        clean(data)
        reject_if(b"PRIVATE KEY-----" in data or b"b3BlbnNzaC1rZXktdjE" in data, "private key in report")
    return sha256(app.read_bytes()).hexdigest()


if __name__ == "__main__":
    try:
        print("verified", audit(*map(Path, sys.argv[1:])))
    except AuditFailure as failure:
        print(failure)
        sys.exit(1)
    except ValueError as failure:
        print(failure, file=sys.stderr)
        sys.exit(2)
