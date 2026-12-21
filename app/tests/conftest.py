import atexit
import os
import shutil
import tempfile

# Before agent_orbs.paths is imported: a throwaway home, and no real windows.
os.environ["AGENT_ORBS_HOME"] = tempfile.mkdtemp(prefix="agent-orbs-test-")
atexit.register(shutil.rmtree, os.environ["AGENT_ORBS_HOME"], True)  # gone after the run
os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")


import pytest  # noqa: E402


class _NoController:
    def __init__(self):
        raise OSError("tests never read a real controller")


@pytest.fixture(autouse=True)
def no_real_controller(monkeypatch):
    from agent_orbs import pad

    monkeypatch.setattr(pad, "XInput", _NoController)


@pytest.fixture(autouse=True)
def no_real_windows(monkeypatch):
    """A wake must not open, look at or minimize the real Claude app's window."""
    from agent_orbs import wake

    monkeypatch.setattr(wake, "open_thread", lambda local: None)
    monkeypatch.setattr(wake, "_claude_in_front", lambda: False)
    monkeypatch.setattr(wake, "_minimize_claude", lambda: False)


@pytest.fixture(autouse=True)
def no_real_speech_model(monkeypatch):
    """Some tests pretend the speech model is installed; loading it for real
    would download it from the internet into the throwaway home."""
    from agent_orbs import stt

    monkeypatch.setattr(stt.Transcriber, "load", lambda self: None)
