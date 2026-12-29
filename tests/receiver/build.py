#!/usr/bin/env python3
"""Build an isolated, test-only Android receiver. Does not install or contact a device."""

from __future__ import annotations

import argparse
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import tempfile
import zipfile


def tools_dir(sdk: Path) -> Path:
    needed = ("aapt2", "d8", "zipalign", "apksigner")
    candidates = sorted(
        (
            path for path in (sdk / "build-tools").iterdir()
            if re.fullmatch(r"\d+\.\d+\.\d+", path.name)
            and all((path / tool).is_file() for tool in needed)
        ),
        key=lambda path: tuple(int(n) for n in path.name.split(".")),
        reverse=True,
    )
    preferred = sdk / "build-tools" / "35.0.0"
    if preferred in candidates:
        return preferred
    if not candidates:
        raise RuntimeError("The Android SDK requires aapt2, d8, zipalign and apksigner.")
    return candidates[0]


def build(output: Path, *, view: bool = False, attachment: bool = False) -> None:
    if view and attachment:
        raise ValueError("Choose exactly one receiver fixture.")
    output = output.resolve()
    if output.exists():
        raise FileExistsError("Refusing to replace an existing receiver APK.")
    sdk_base = os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME")
    if not sdk_base:
        raise RuntimeError("Set ANDROID_HOME or ANDROID_SDK_ROOT.")
    sdk = Path(sdk_base)
    android = sdk / "platforms" / "android-35" / "android.jar"
    if not android.is_file():
        raise RuntimeError("Android 35 platform is required.")
    tools = tools_dir(sdk)
    source = Path(__file__).resolve().parent
    if view:
        source = source / "view"
        sources = (source / "ViewActivity.java", source / "ViewPolicy.java")
    elif attachment:
        source = source / "attachment"
        sources = (source / "AttachmentActivity.java", source / "AttachmentPolicy.java")
    else:
        sources = (source / "ReceiptActivity.java", source / "PairGrant.java")
    with tempfile.TemporaryDirectory(prefix="wf-receiver-") as temp:
        work = Path(temp)
        classes = work / "classes"
        dex = work / "dex"
        classes.mkdir()
        dex.mkdir()

        def run(*args: str | Path, secret: bool = False) -> None:
            env = {k: v for k, v in os.environ.items() if not k.startswith("WF_")}
            if secret:
                env["WF_RECEIPT_PASS"] = password
            subprocess.run([str(arg) for arg in args], cwd=work, check=True, env=env)

        run(
            "javac", "--release", "8", "-encoding", "UTF-8", "-classpath", android,
            "-d", classes, *sources,
        )
        run("jar", "--create", "--file", "classes.jar", "-C", classes, ".")
        run(tools / "d8", "--min-api", "31", "--lib", android, "--output", dex, "classes.jar")
        run(
            tools / "aapt2", "link", "-I", android, "--manifest", source / "AndroidManifest.xml",
            "--version-code", "1", "--version-name", "0.0-test", "-o", "unsigned.apk",
        )
        with zipfile.ZipFile(work / "unsigned.apk", mode="a") as archive:
            archive.write(dex / "classes.dex", "classes.dex", compress_type=zipfile.ZIP_STORED)
        run(tools / "zipalign", "-f", "4", "unsigned.apk", "aligned.apk")
        # A fresh temporary certificate belongs to the fixture only. Never use WangFind signing inputs.
        password = secrets.token_urlsafe(32)
        run(
            "keytool", "-genkeypair", "-alias", "receipt", "-keyalg", "RSA", "-keysize", "2048",
            "-validity", "1", "-dname", "CN=WangFind Receipt Fixture", "-storetype", "PKCS12",
            "-keystore", "receiver.p12", "-storepass:env", "WF_RECEIPT_PASS",
            "-keypass:env", "WF_RECEIPT_PASS", secret=True,
        )
        run(
            tools / "apksigner", "sign", "--ks", "receiver.p12", "--ks-key-alias", "receipt",
            "--ks-pass", "env:WF_RECEIPT_PASS", "--key-pass", "env:WF_RECEIPT_PASS",
            "--out", "receipt.apk", "aligned.apk", secret=True,
        )
        run(tools / "apksigner", "verify", "receipt.apk")
        output.parent.mkdir(parents=True, exist_ok=True)
        with (work / "receipt.apk").open("rb") as built, output.open("xb") as out:
            shutil.copyfileobj(built, out)
        print("Receiver built and verified. No credentials exported.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", required=True, type=Path)
    parser.add_argument("--attachment", action="store_true", required=True, help="Build the disposable attachment client")
    args = parser.parse_args()
    build(args.out, attachment=args.attachment)
