from agent_orbs.speech import pick_engine

GEORGE = {"voice": "george", "lang": "en-gb", "speed": 1.0}
LIGHT = {"voice": "bm_george", "lang": "en-gb", "speed": 1.0}
FALLBACK = {"voice": "am_puck", "lang": "en-us", "speed": 1.1}
PUCK = {"voice": "am_puck", "lang": "en-us", "speed": 1.1}


def test_george_on_a_free_gpu():
    assert pick_engine(GEORGE, True, True, False, LIGHT, FALLBACK) == ("ming", GEORGE)


def test_light_voice_while_the_gpu_is_busy():
    assert pick_engine(GEORGE, True, True, True, LIGHT, FALLBACK) == ("kokoro", LIGHT)


def test_fallback_without_ming():
    assert pick_engine(GEORGE, True, False, False, LIGHT, FALLBACK) == ("kokoro", FALLBACK)


def test_a_kokoro_voice_stays_itself():
    assert pick_engine(PUCK, False, True, True, LIGHT, FALLBACK) == ("kokoro", PUCK)


def test_a_cloned_voice_without_its_clip_uses_the_fallback():
    assert pick_engine(GEORGE, False, False, False, LIGHT, FALLBACK) == ("kokoro", FALLBACK)
