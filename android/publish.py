"""Build the Android app and put it where the orb app serves it.

    python android/publish.py

Builds the debug app, copies it to the orb data folder as orbs.apk and writes
orbs-version.json beside it, so the phones see "a new version is ready" and
can update from inside the app. Raise versionCode in app/build.gradle first:
the app only offers a version higher than its own.
"""

from __future__ import annotations

import json
import os
import re
import shutil
import subprocess
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent


def data_root() -> Path:  # the orb app's own rule (app/agent_orbs/paths.py)
    if os.environ.get("AGENT_ORBS_HOME"):
        return Path(os.environ["AGENT_ORBS_HOME"])
    if sys.platform == "win32":
        return Path(os.environ.get("LOCALAPPDATA") or Path.home() / "AppData" / "Local") / "AgentOrbs"
    if sys.platform == "darwin":
        return Path.home() / "Library" / "Application Support" / "AgentOrbs"
    return Path(os.environ.get("XDG_DATA_HOME") or Path.home() / ".local" / "share") / "agent-orbs"


def java_home() -> str | None:
    if os.environ.get("JAVA_HOME"):
        return os.environ["JAVA_HOME"]
    for studio in (Path(r"C:\Program Files\Android\Android Studio\jbr"),
                   Path("/Applications/Android Studio.app/Contents/jbr/Contents/Home")):
        if studio.exists():
            return str(studio)
    return None


def main() -> None:
    gradle = HERE / ("gradlew.bat" if sys.platform == "win32" else "gradlew")
    env = dict(os.environ)
    if java_home():
        env["JAVA_HOME"] = java_home()
    subprocess.run([str(gradle), "assembleDebug", "--console=plain", "-q"], cwd=HERE, env=env, check=True)
    text = (HERE / "app" / "build.gradle").read_text(encoding="utf-8")
    version = int(re.search(r"versionCode\s+(\d+)", text).group(1))
    name = re.search(r"versionName\s+'([^']*)'", text).group(1)
    root = data_root()
    shutil.copyfile(HERE / "app" / "build" / "outputs" / "apk" / "debug" / "app-debug.apk", root / "orbs.apk")
    (root / "orbs-version.json").write_text(json.dumps({"version": version, "name": name}), encoding="utf-8")
    print(f"published Orbs {name} (version {version}) to {root / 'orbs.apk'}")


if __name__ == "__main__":
    main()
