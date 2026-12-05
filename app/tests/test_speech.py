from agent_orbs.speech import REST_LINE, clean_for_speech, fallback_text, sentences

REPLY = r"""## Done

I updated [orbs.md](docs/orbs.md) and pushed **3 commits** to `main` (see https://github.com/x/y/pull/4).

| a | b |
|---|---|
| 1 | 2 |

```powershell
git push
```

- The file `C:\Users\me\x.py` changed.
- Next: run the tests, commit 3f1dd17.
"""


def test_clean_drops_code_links_paths_and_ids():
    text = clean_for_speech(REPLY)
    assert "```" not in text and "git push" not in text
    assert "http" not in text and "docs/" not in text and "3f1dd17" not in text
    assert "C:\\" not in text and "|" not in text and "**" not in text
    assert text.startswith("Done. I updated orbs.md and pushed 3 commits to main")


def test_fallback_cuts_at_a_sentence_near_780():
    reply = " ".join(f"This is sentence number {i} of a long reply, and it goes on." for i in range(40))
    text = fallback_text(reply)
    assert text.endswith(REST_LINE)
    head = text[: -len(REST_LINE)].strip()
    assert head.endswith(".") and 500 < len(head) <= 780


def test_short_reply_is_kept_whole():
    assert fallback_text("All done.") == "All done."


def test_sentences_split():
    assert sentences("Done, sir. The three prompts are open. Shall I draft it?") == [
        "Done, sir.",
        "The three prompts are open.",
        "Shall I draft it?",
    ]
