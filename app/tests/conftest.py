import os
import tempfile

# Before agent_orbs.paths is imported: a throwaway home, and no real windows.
os.environ["AGENT_ORBS_HOME"] = tempfile.mkdtemp(prefix="agent-orbs-test-")
os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")


import pytest  # noqa: E402


class _NoController:
    def __init__(self):
        raise OSError("tests never read a real controller")


@pytest.fixture(autouse=True)
def no_real_controller(monkeypatch):
    from agent_orbs import pad

    monkeypatch.setattr(pad, "XInput", _NoController)
