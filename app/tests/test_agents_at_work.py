"""Subagents still at work once the turn has ended (Bastien, 27/12/2026): "when a sub agent is running I don't
see the orbs working". The orb works, grey, until they are done; an answer to hear still comes first."""

from test_dictation import flush, manager  # noqa: F401  (the fixture: a fake microphone)
from test_manager import write_session


def test_agents_at_work_keep_the_orb_working(manager):
    write_session("a1", working=False, agents=1)
    manager._poll()
    orb = manager.orbs["a1"]
    assert orb.mode == "working" and orb.busy
    assert next(o for o in manager.phone_orbs() if o["id"] == "a1")["state"] == "working"
    write_session("a1", working=False, agents=0)
    manager._poll()
    assert orb.mode == "idle" and not orb.busy


def test_an_answer_to_hear_comes_before_the_agents(manager):
    write_session("a2", working=False, agents=2, replyId="t1", spoken={"turnId": "t1", "text": "Agents started."})
    manager._poll()
    flush()
    orb = manager.orbs["a2"]
    assert orb.mode == "ready" and not orb.busy  # in colour: something for me
    manager.state.set("a2", heard="t1")
    manager._refresh("a2")
    assert orb.mode == "working" and orb.busy  # heard: it is back at work


def test_the_microphone_cuts_an_answer_at_once(manager):
    write_session("a3", working=False, replyId="t1", spoken={"turnId": "t1", "text": "Done, sir."})
    manager._poll()
    flush()
    manager.bar_action("a3", "play")
    seconds = []
    manager.player.fade_out = lambda voice, s=0.5: seconds.append(s)
    manager.bar_action("a3", "mic")
    assert seconds and max(seconds) <= 0.02  # no fade for the microphone to catch
    manager.cancel_dictation()
