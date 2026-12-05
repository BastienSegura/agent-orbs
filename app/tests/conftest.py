import os
import tempfile

# Before agent_orbs.paths is imported: a throwaway home, and no real windows.
os.environ["AGENT_ORBS_HOME"] = tempfile.mkdtemp(prefix="agent-orbs-test-")
os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
