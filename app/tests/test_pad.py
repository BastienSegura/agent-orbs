"""The Xbox button with a fake controller: press, hold, rumble."""

from agent_orbs.pad import HOLD_S, PATTERNS, STRENGTH, Gesture, Pad


class FakeXInput:
    def __init__(self, slots=(0,)):
        self.down = {slot: False for slot in slots}
        self.motors = []  # (slot, low, high)
        self.reads = 0

    def guide(self, slot):
        self.reads += 1
        return self.down.get(slot)

    def rumble(self, slot, low, high):
        self.motors.append((slot, low, high))


def test_a_short_press_counts_on_release():
    g = Gesture()
    assert g.update(True, 0.0) is None
    assert g.update(True, 0.1) is None
    assert g.update(False, 0.12) == "press"
    assert g.update(False, 0.2) is None


def test_a_hold_fires_once_while_still_down_and_the_release_is_silent():
    g = Gesture()
    g.update(True, 0.0)
    assert g.update(True, HOLD_S - 0.01) is None
    assert g.update(True, HOLD_S) == "hold"
    assert g.update(True, HOLD_S + 2) is None
    assert g.update(False, HOLD_S + 3) is None


def test_pad_reports_presses_and_holds_per_controller():
    x = FakeXInput(slots=(0, 2))
    pad = Pad(backend=x)
    assert pad.poll(0.0) == [] and pad.connected
    x.down[2] = True
    pad.poll(0.1)
    x.down[2] = False
    assert pad.poll(0.2) == [("press", 2)]
    x.down[0] = True
    pad.poll(0.3)
    assert pad.poll(0.3 + HOLD_S) == [("hold", 0)]


def test_empty_slots_are_only_checked_now_and_then():
    x = FakeXInput(slots=(0,))
    pad = Pad(backend=x)
    pad.poll(0.0)  # a scan of the four slots, then the connected one
    reads = x.reads
    for i in range(1, 10):
        pad.poll(i * 0.02)
    assert x.reads - reads == 9  # only slot 0 between scans


def test_a_disconnected_controller_is_dropped():
    x = FakeXInput(slots=(0,))
    pad = Pad(backend=x)
    pad.poll(0.0)
    del x.down[0]
    assert pad.poll(0.1) == [] and not pad.connected


def test_rumble_patterns_run_on_time_and_end_with_the_motors_off():
    x = FakeXInput()
    pad = Pad(backend=x)
    pad.poll(0.0)
    pad.rumble(0, "sent", 10.0)
    assert x.motors == [(0, *STRENGTH)]
    pad.poll(10.13)
    pad.poll(10.25)
    pad.poll(10.40)
    on_off = [low > 0 for _, low, _ in x.motors]
    assert on_off == [on for _, on in PATTERNS["sent"]] and not on_off[-1]


def test_no_controller_means_no_events():
    pad = Pad()  # the tests block the real XInput
    assert pad.poll(0.0) == [] and not pad.connected
    pad.rumble(0, "sent", 0.0)
    pad.stop()
