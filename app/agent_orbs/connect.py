"""Connects an agent to the orbs, or disconnects it (--remove).

    python -m agent_orbs.connect claude-code   hooks in ~/.claude/settings.json + the orb_say MCP server
    python -m agent_orbs.connect codex         hooks and the MCP server in ~/.codex/config.toml
    python -m agent_orbs.connect opencode      the plugin in ~/.config/opencode/plugins/

Each file changed is backed up once (<file>.agent-orbs.bak). Run setup first.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import subprocess
import sys
from pathlib import Path

from . import paths

MARK = "agent_orbs.bridge.hook"
TOML_BEGIN = "# >>> agent-orbs (managed by python -m agent_orbs.connect)"
TOML_END = "# <<< agent-orbs"

CLAUDE_EVENTS = {  # event: matcher ("" = every tool or kind)
    "SessionStart": "",
    "UserPromptSubmit": "",
    "PreToolUse": "AskUserQuestion|ExitPlanMode",
    "PermissionRequest": "",
    "PostToolUse": "",
    "Notification": "",
    "Stop": "",
    "PreCompact": "",
    "SessionEnd": "",
}
CODEX_EVENTS = ["SessionStart", "UserPromptSubmit", "PermissionRequest", "PostToolUse", "Stop", "Interrupt",
                "PostCompact", "SessionEnd"]


def app_python() -> str:
    """The app's Python, as setup recorded it."""
    try:
        return str(json.loads(paths.LAUNCH.read_text(encoding="utf-8"))["hook"][0])
    except (OSError, ValueError, KeyError, IndexError):
        raise SystemExit("Run setup first: uv run python -m agent_orbs.setup")


def shell_python(posix: bool = False) -> str:
    """The app's Python, written for a command line any shell runs: without
    spaces when possible (Windows short names), else quoted."""
    exe = app_python()
    if " " in exe and sys.platform == "win32":
        import ctypes

        buf = ctypes.create_unicode_buffer(1024)
        if ctypes.windll.kernel32.GetShortPathNameW(exe, buf, 1024):
            exe = buf.value
    if " " in exe:
        exe = f'"{exe}"'
    return Path(exe).as_posix() if posix and not exe.startswith('"') else exe


def backup(path: Path) -> None:
    copy = path.with_name(path.name + ".agent-orbs.bak")
    if path.exists() and not copy.exists():
        shutil.copy2(path, copy)


# ------------------------------------------------------------ Claude Code


def claude_dir() -> Path:
    return Path(os.environ.get("CLAUDE_CONFIG_DIR") or Path.home() / ".claude")


def connect_claude(remove: bool) -> None:
    settings_path = claude_dir() / "settings.json"
    settings = json.loads(settings_path.read_text(encoding="utf-8")) if settings_path.exists() else {}
    hooks = settings.setdefault("hooks", {})
    for event in list(hooks):  # drop our earlier entries, keep everything else
        groups = [g for g in hooks[event] if not any(MARK in str(h.get("command", "")) for h in g.get("hooks", []))]
        if groups:
            hooks[event] = groups
        else:
            del hooks[event]
    if not remove:
        command = f"{shell_python(posix=True)} -m {MARK} claude-code"
        for event, matcher in CLAUDE_EVENTS.items():
            group = {"hooks": [{"type": "command", "command": command, "timeout": 15}]}
            if matcher:
                group = {"matcher": matcher, **group}
            hooks.setdefault(event, []).append(group)
    if not hooks:
        settings.pop("hooks")
    backup(settings_path)
    settings_path.parent.mkdir(parents=True, exist_ok=True)
    settings_path.write_text(json.dumps(settings, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"  {'removed from' if remove else 'hooks added to'} {settings_path}")

    claude = shutil.which("claude")
    mcp = [app_python(), "-m", "agent_orbs.bridge.mcp"]
    if claude:
        subprocess.run([claude, "mcp", "remove", "--scope", "user", "agent-orbs"], capture_output=True)
        if not remove:
            done = subprocess.run([claude, "mcp", "add", "--scope", "user", "agent-orbs", "--", *mcp])
            print("  MCP server agent-orbs added" if done.returncode == 0 else "  could not add the MCP server")
    elif not remove:
        print("  The claude command isn't on PATH; add the MCP server yourself:")
        print(f"  claude mcp add --scope user agent-orbs -- {' '.join(mcp)}")
    if not remove:
        print("  Don't also load the Claude Code mod (bridges/claude-code-mod): one bridge per agent.")


# ------------------------------------------------------------ Codex


def codex_dir() -> Path:
    return Path(os.environ.get("CODEX_HOME") or Path.home() / ".codex")


def connect_codex(remove: bool) -> None:
    config = codex_dir() / "config.toml"
    text = config.read_text(encoding="utf-8") if config.exists() else ""
    text = re.sub(rf"\n?{re.escape(TOML_BEGIN)}.*?{re.escape(TOML_END)}\n?", "\n", text, flags=re.DOTALL).rstrip()
    if not remove:
        exe = shell_python()
        lines = [TOML_BEGIN, "[mcp_servers.agent-orbs]", f"command = '{app_python()}'",
                 'args = ["-m", "agent_orbs.bridge.mcp"]', ""]
        for event in CODEX_EVENTS:
            lines += [f"[[hooks.{event}]]", f"[[hooks.{event}.hooks]]", 'type = "command"',
                      f"command = '{exe} -m {MARK} codex'", "timeout = 15", ""]
        lines.append(TOML_END)
        text = (text + "\n\n" if text else "") + "\n".join(lines)
    backup(config)
    config.parent.mkdir(parents=True, exist_ok=True)
    config.write_text(text.strip() + "\n", encoding="utf-8")
    print(f"  {'removed from' if remove else 'hooks and MCP server added to'} {config}")
    if not remove:
        print("  Codex asks you to review and trust new hooks: accept the agent-orbs ones.")


# ------------------------------------------------------------ OpenCode


def opencode_plugins() -> Path:
    base = Path(os.environ.get("XDG_CONFIG_HOME") or Path.home() / ".config")
    return base / "opencode" / "plugins"


def connect_opencode(remove: bool) -> None:
    target = opencode_plugins() / "agent-orbs.ts"
    if remove:
        target.unlink(missing_ok=True)
        print(f"  removed {target}")
        return
    target.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(paths.REPO / "bridges" / "opencode" / "agent-orbs.ts", target)
    print(f"  plugin copied to {target} (run connect again after updating the repo)")


def main() -> int:
    parser = argparse.ArgumentParser(description="Connect an agent to the orbs.")
    parser.add_argument("agent", choices=["claude-code", "codex", "opencode"])
    parser.add_argument("--remove", action="store_true", help="disconnect it")
    args = parser.parse_args()
    print(f"{'Disconnecting' if args.remove else 'Connecting'} {args.agent}")
    {"claude-code": connect_claude, "codex": connect_codex, "opencode": connect_opencode}[args.agent](args.remove)
    if not args.remove:
        print("Restart the agent, then type $orb in a session.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
