# Agent orb look — reference spec

How the orbs are drawn, precisely enough to rebuild them. Companion to [design.md](design.md). φ is the time in seconds, R the orb radius, pt = points (logical pixels).

## The idea

Each orb is a small sphere of living sky. Inside, soft sunlit clouds drift and curl slowly over a gradient from a deep, saturated colour through a pale tint to near white. It's brightest at the upper left and slightly domed, so it reads as a ball, not a disc. The edge is not a perfect circle: it wobbles gently, like a drop of water floating in zero gravity, and the whole orb breathes. A soft halo of its own colour surrounds it, with a faint tinted shadow below. No border, no icon, no text. Each orb keeps its own rhythm, so a row of them never moves in step. Calm, clean and alive, never flashy.

## What makes it look good

1. **Low-resolution texture, smoothly enlarged.** The cloud image is only 72 × 72 pixels, recomputed every frame and drawn with high-quality interpolation into an orb of 56 to 92 pt. The enlargement removes every hard detail and gives the soft, out-of-focus look; a sharp, full-resolution texture looks cheaper.
2. **Domain-warped noise.** The clouds are noise read through a second noise that bends the coordinates, so the shapes curl and fold like real cumulus instead of round blobs.
3. **Sunlight, not random brightness.** Cloud density is biased toward the upper left, and that light direction sways very slowly. With a four-step colour ramp (deep, mid, light, near-white cloud) this gives depth: a lit side and a rich, saturated shadow side.
4. **A fake dome.** The texture is sampled tighter at the centre than at the rim, so it seems to curve around a ball.
5. **An organic outline.** The edge is the sum of three slow waves with unrelated speeds, so the shape never repeats in an obvious way. The wobble is at most about 5% of the radius at rest.
6. **Everything in the orb's own hue.** The glow is the orb's mid colour; the shadow is its deep colour darkened, never plain black or white.
7. **A seed per orb.** Every motion (clouds, outline, breath, glow, spinner) is offset by a constant drawn from the session id, so two orbs are never in sync.
8. **Nothing else.** No border, rim, highlight dot, letters or icon.

## Window and sizes

- One borderless, transparent, non-activating window per orb, no system shadow, above normal windows and over full-screen apps, out of window switching (on Windows: the current virtual desktop, not over exclusive full-screen games; on macOS: every Space). Visible in screen sharing by default; private mode hides it.
- Diameter 56, 72, 92 or 116 pt, per orb, from the right-click menu. The window is a square of diameter + 2 × max(28, 0.48 × diameter) (112, 141, 180 and 227 pt), so the glow and ripples have room. Only clicks inside radius + 5 pt act on the orb.
- Animation at 45 frames per second.

## Colours

Twelve palettes of four stops. A new orb takes its colour from a hash of its session id, or a free colour if another visible orb already has it; the choice is saved, so an orb keeps its colour after a restart.

| Palette | Deep | Mid | Light | Cloud |
| --- | --- | --- | --- | --- |
| Blue | #0D7DFF | #47B8FF | #BDEDFF | #FAFCFA |
| Teal | #0DA88A | #40D9B2 | #BDF7E6 | #F7FFFA |
| Orange | #F07529 | #FFB057 | #FFE6BD | #FFFCF5 |
| Indigo | #5C54F0 | #948CFF | #D6D6FF | #FAFAFF |
| Pink | #E6457A | #FF85AD | #FFD1E3 | #FFFAFC |
| Cyan | #0A94C7 | #38CFEB | #B8F5FC | #F7FFFF |
| Gold | #DBA305 | #FFD438 | #FFF2AD | #FFFCED |
| Lime | #61AD0F | #99DE42 | #DEFAAD | #FAFFF0 |
| Purple | #9E38D6 | #CC7AFF | #EDD1FF | #FCF7FF |
| Emerald | #1A9E38 | #4CD166 | #C2F5C7 | #F5FFF5 |
| Magenta | #CC29B2 | #F06BDD | #FCCCF5 | #FFF7FC |
| Red | #D6241F | #FA6152 | #FFC7BD | #FFF7F5 |

**Executive palettes** (Palette menu → Executive): twelve muted, darker tones, each paired with a classic colour at the same place in the list (blue ↔ midnight navy, and so on), so switching sets keeps every orb distinct. **Shuffle colours** gives every visible orb a new colour at once, all different.

| Executive | Deep | Mid | Light | Cloud |
| --- | --- | --- | --- | --- |
| Midnight Navy | #0E1A33 | #22365F | #5D78A8 | #CBD7EC |
| Deep Teal | #0B2A2A | #1B4B4A | #5A8D8A | #CFE4E1 |
| Bronze | #3B2710 | #6B4A22 | #A98252 | #EADCC3 |
| Dusk | #1D1A3A | #38336B | #7570A9 | #D8D5EC |
| Mulberry | #38102A | #5E2145 | #9A5B7E | #EBD0DE |
| Slate Blue | #1C2836 | #394B61 | #7B8FA7 | #D6DFE9 |
| Cognac | #3A1F0D | #6A3B1C | #A8724A | #EED9C5 |
| Olive | #2A2C12 | #4B4E25 | #8B8D5D | #E1E1CA |
| Aubergine | #29112F | #492352 | #83608B | #E0D0E4 |
| Forest Green | #0E2A1B | #1F4A33 | #5E8B6D | #CFE1D3 |
| Charcoal | #1D1F22 | #3A3D42 | #7A7F88 | #DADDE1 |
| Oxblood | #3A0D12 | #5E1A22 | #9B4B53 | #E9CBCE |

While listening, each stop is mixed 78% toward a coral palette (#EB3D6B, #FF758F, #FFCCD6, #FFF7FA); the glow becomes #FF708A and the shadow is based on #E03861.

## Themes: clouds, spiral or space

The Theme menu chooses the look of every orb: **clouds** (below), **spiral**, **space**, or **random per orb**. Random rolls twice, both fixed by the session id: first the pack (clouds, spiral or space, each as likely), then, for space, one of its worlds (each as likely). The spiral is the clouds wound into a slow vortex: two or three logarithmic arms (per orb, as are their tightness and direction), roughened by the clouds' noise and carrying a finer cloud grain wound the same way, pour into a bright eye that wanders slowly a little off centre and high. On a logarithmic spiral turning and flowing inward are one motion, so a single phase drives it, at a speed set by the orb's state: 0.30 rad/s at rest, 0.45 with a new answer, 0.75 while working, 1.05 while speaking, 1.15 while listening (eased like every other state change). Same 72 × 72 texture, sunlight and four-stop colouring as the clouds.

**Space** makes each orb a little world, drawn with numpy (on the phone, in Java) with its body 72 pixels across and enlarged, so it keeps the same soft grain. It ignores the palette: each world has its own colours and a quiet halo in its own colour (the mocks' halo at 60 %, half as wide), and is drawn 10 % larger than a cloud orb of the same size (the room its halo gave up; not the eclipse, whose corona is its aura), stronger with the state as the glow is, turning coral while listening. Wherever an orb's colour stands for it away from the orb itself (the phone's answer waves, its notifications, the full answer screen, the pad's menu), a world gives its own accent instead of the palette's, four stops chosen from its colours: a sun orange, a grey moon grey, a blood moon red, the Earth blue. A world is a rigid ball: no wobble, no droplet; ripples, the working arc and the drop effects go round its body. Coronas and rings reach past it, unclipped. The 24 worlds kept from the mocks (December 2026):

| Design | Variants |
|---|---|
| Sun | sunset, red giant, dusk, red sunset |
| Moon | crescent, blood moon (partly in shadow), blood crescent, half moon |
| Eclipse | total, diamond ring, red corona (the moon's dark disc is the orb, the corona its aura) |
| Black hole | accretion disk (seen edge-on, its far side bent over the shadow), from above |
| Saturn | night side, half lit, day side (the planet 0.78 R, the rings drawn nearer than they are) |
| Jupiter | storms, crescent, stormy crescent, half-lit storms |
| Earth | blue marble, night lights, sunrise, twilight |

Each frame samples maps made once from 3D value noise on the sphere (the sun's cells, the moon's craters and maria, the gas giants' bands and the great red spot, the Earth's land, ice, city lights and clouds) or in angle × radius (the corona's streamers, the disc's streaks). The laptop makes them in a worker thread on first use and keeps them in `space-maps/` in the data folder, showing a plain ball in the world's colour meanwhile; the phone reads the same maps, halved, from its assets (`android/space_maps.py` exports them). The theme string the phone receives is `space:<design>/<variant>`, e.g. `space:moon/blood-crescent`.

## Layers, back to front

The whole orb is drawn inside one transform: shifted by the ready vibration, then scaled around its centre by breath × hover.

1. **Glow:** a radial gradient in the mid colour from 0.62 R to the glow radius, stops at 46% (full glow alpha), 78% (26% of it) and 100% (transparent). Glow alpha capped at 0.88.
2. **Ripples** (ready state only), below.
3. **Base:** the droplet outline filled with the mid colour, with a soft drop shadow 2.5 pt down, blur 9, in the deep colour mixed 65% toward black at 24% opacity.
4. **Clouds:** the 72 × 72 texture drawn into a square 8% of R larger than the orb, clipped to the droplet outline.
5. **Spinner** (working, transcribing or audio rendering), below.

## Droplet outline and breath

An 80-segment closed polygon:

```
r(θ) = R · (1 + w · 0.5 · ( sin(2θ + 0.42φ + seed)
                          + 0.60 sin(3θ − 0.30φ + 1.7 seed)
                          + 0.28 cos(4θ + 0.22φ − 0.9 seed) ))
w     = wobble · swell(φ)
scale = breath(φ) · (1 + 0.075 · hover)
```

## Per-state motion

p = 0.5 + 0.5 sin(1.1φ + seed), or 1.5φ while playing. s is the ready surge (below). Every sine also gets + seed.

| State | Cloud drift | Warp | Wobble | Swell | Breath | Glow alpha | Glow radius |
| --- | --- | --- | --- | --- | --- | --- | --- |
| Idle | 0.24 | 1.25 | 0.048 | 0.70 + 0.30 sin(0.85φ) | 1 + 0.028 sin(0.70φ) | 0.30 + 0.12p | 1.46 R |
| Working, transcribing | 0.30 | 1.32 | 0.052 | 0.72 + 0.28 sin(1.05φ) | 1 + 0.030 sin(0.85φ) | 0.34 + 0.14p | 1.48 R |
| Ready | 0.26 | 1.28 | 0.050 | 0.72 + 0.28 sin(0.95φ) | 1 + 0.028 sin(0.80φ) + 0.042s | 0.28 + 0.10p + 0.42s | (1.44 + 0.30s) R |
| Playing | 0.38 | 1.42 | 0.068 | 0.76 + 0.24 sin(1.45φ) | 1 + 0.042 sin(1.30φ) | 0.48 + 0.20p | 1.60 R |
| Listening | 0.34 | 1.38 | 0.060 | 0.74 + 0.26 sin(1.80φ) | 1.06 + 0.040 sin(1.70φ) | 0.56 + 0.22p | 1.66 R |

Playing and listening are livelier, brighter and larger; idle is the slowest and calmest.

## Cloud texture

Computed on the CPU for each orb every frame, on a 72 × 72 grid, x and y from −1 to 1, y pointing up. Most orbs (19 in 20, rolled once per session) use the detailed style:

```
t     = φ · drift[state]
D     = (0.85 t + seed, −0.55 t + 0.7 seed)                 # slow diagonal drift
z     = sqrt(max(0, 1 − min(x² + y², 0.99)))
s     = (x, y) · (1.25 − 0.35 z)                            # dome: tighter at the centre
w     = ( fbm4(1.15 s + D) − 0.5,
          fbm4(1.15 s + (−0.8 D.y + 5.2, 0.6 D.x + 1.9)) − 0.5 )
n     = fbm4(1.45 s + warp[state] · w + (0.45 D.x, −0.35 D.y))
a     = 0.25 t + seed
L     = (−0.42 cos(0.35 a) + 0.12 sin(0.35 a), 0.72)        # light from the upper left, slowly swaying
sun   = clamp(0.50 + 0.48 · dot((x, y), L))
v     = smoothstep(0.12, 0.88, clamp(0.64 sun + 0.72 n − 0.16))
v     = clamp(v + (hash(px, py) − 0.5) · 0.018)             # fixed, very light grain
color = v < 0.34 ? mix(deep, mid, v / 0.34)
      : v < 0.68 ? mix(mid, light, (v − 0.34) / 0.34)
      :            mix(light, cloud, (v − 0.68) / 0.32)
```

The broad style (1 orb in 20) has larger, softer cloud masses:

```
w   = fbm3 at 0.65 s (same offsets)
n   = fbm3(0.78 s + warp · w + (0.40 D.x, −0.30 D.y))
L   = (−0.38 + 0.14 sin(0.4 a), 0.78)
sun = clamp(0.48 + 0.52 · dot((x, y), L))
v   = smoothstep(0.16, 0.86, clamp(0.72 sun + 0.58 n − 0.14))
```

Noise building blocks:

```
hash(ix, iy)   n = ix·374761393 + iy·668265263 (32-bit wrap); n = (n ^ n>>13)·1274126177;
               n ^= n>>16; return (n & 0xFFFFFF) / 0xFFFFFF
valueNoise(p)  hash at the four lattice corners, quintic fade 6u⁵ − 15u⁴ + 10u³, bilinear mix
fbm4(p)        4 octaves, amplitude 0.52 then halved; each octave p → (1.68x − 1.12y + 11.3, 1.12x + 1.68y + 7.1)
fbm3(p)        3 octaves, amplitude 0.62 then × 0.38; each octave p → (1.62x − 1.05y + 9.3, 1.05x + 1.62y + 5.7)
seed           djb2 hash of the session id, mod 997, × 0.13
```

The octave step is a rotation of about 34 degrees with a scale of about 2, which avoids grid-aligned artefacts.

## Working spinner

- A thin arc just outside the orb: radius R + 3 pt, 2.2 pt wide, round caps, mid colour at 88% opacity, with a glow (blur 4, 50%). It spans about 100 degrees and turns clockwise.
- Each orb has its own speed (0.48 to 0.88 radians per second, one lap every 7 to 13 s) and its own starting angle, both from the session id.
- Every 14 to 30 s (the first time after 12 to 26 s), a 1.35-second flourish: a raised-cosine speed boost, (2π / 1.35)(1 − cos 2πu), adds exactly one extra lap, while the arc stretches to about 190 degrees and back (sin πu).
- The spinner shows while the agent works, while dictated speech is transcribed and while the spoken answer renders.
- **Grey while working** (on by default, the menu's "Grey while working"): while its agent works, the orb is drained of its colour (each stop eased toward its own Rec. 709 lightness over about 0.6 s; a world's image the same, its transparency kept) and only the arc keeps the orb's colour. A coloured orb is then one with something for you: an answer, a question, or nothing new. Waiting on you and voicing the answer are not working, so the orb is already in colour then; listening turns it coral as usual.

## Name tags and the bar

- **Show names** (the menu, off by default) keeps each orb's name under it: the name you gave it, else its session's title. A white pill like the card (99% white at 95%, 1 pt hairline in black at 9%, a small soft shadow), 11.5 pt semibold near black, padded 9 by 3.5 pt, at most 180 pt wide and truncated at the end. It sits 6 pt under the orb's body (a world's too, rings aside); near the screen's bottom edge it tucks up over the orb's rim, and goes above the orb only when it would cover more than its lowest part. It follows the orb as it moves.
- It fades with the orb's transparency and fades out with the orb.
- **The bar** grows out of the same place: a white pill 118 by 34 pt (30% shorter than the 168 before, 27/12/2026) (corners half its height), the same size whether it offers play, plays or listens, so nothing jumps when play starts, its contents 4 pt from its ends, round buttons 22 pt across: light grey #EEEFF2 with a near-black icon, or filled with the orb's colour and a white icon (its deepest stop, darkened by a quarter when too light to read on white; a world's deepest accent). Hover: play, the name (12 pt semibold, centred, shortened with an ellipsis to fit), microphone. Playing: pause, then the answer's live waves in the orb's colour (each bar a 50 ms block of what is being heard, against the loudest of the answer, at 45% while paused), then the microphone. Waves are 2.4 pt bars 1.7 pt apart, round-ended, at most 16 pt tall, the newest on the right, fading toward the oldest on the left. Talking: cancel, the live waves in grey #5F6368 (each bar a 50 ms block against the loudest of the last three seconds, fading toward the oldest on the left), queue (a light grey button with a list and a plus, 4 pt from send), and send, a grey #5F6368 button with a white arrow. Size changes ease over about 0.2 s and the contents fade in after 0.18 s; under the cursor a button darkens by 8% and the pointer becomes a hand.

## Ready: an answer is waiting

- **On arrival, a double shiver lasting 1.3 s:** two beats of 0.56 s, the second starting at 0.70 s. Offset x = 5.5 sin(36t) e^(−5.2t) pt and y = 2.4 cos(27t) e^(−5.2t) pt.
- **A 2.1-second burst at the same moment.** Envelope s = sin(π · progress)^0.85: breath grows by 4.2% × s, glow alpha by 0.42 × s and glow radius by 0.30 R × s.
- **Two ripple rings during the burst, in the mid colour:** ring A runs from 0 to 82% of the burst and grows by up to 18 pt × (R / 28), peak opacity 0.76; ring B runs from 20% to 100% and grows by up to 15 pt × (R / 28), peak opacity 0.48. Both grow with an ease-out (1 − (1 − l)^2.2), fade in over the first 14% of their run, then out as (1 − l)^1.35. The line thins from 1.9 to 1.2 pt, with a glow (blur 5).
- Then a pause of 3.2 to 6.8 s (random) and the burst again, until the answer is heard. The chime plays only on arrival.

## Hover and card

- **Hover zone and swell:** hover is detected geometrically every frame within R + 4 pt of the centre. The hover level eases toward its target at a rate of 16 per second (about 0.2 s), and the orb swells by 7.5%.
- **The card box:** a white rounded card (99% white at 97% opacity) with a 1 pt hairline border in black at 9% and a soft shadow (blur 18, 5 pt down, black at 18%). Corners 11 pt, or 14 when the card is expanded. It sits 14 pt above the orb and at least 12 pt from screen edges, and moves below the orb when there's no room above. It fades with the hover level and rises 5 pt as it appears.
- **Title:** system font, 12.5 pt semibold, near black, truncated at the end: the orb's name alone (`cardFolder` adds " · <folder>"). The card is 72 to 300 pt wide (at least 140 with a status line).
- **Expanded card:** 336 pt wide. Size changes animate over 0.24 s with a cubic ease-out, and the body text fades in after 15% of the resize.
- **Status line:** a 6.5 pt dot plus 11.5 pt medium text in coral #E03861, or grey #737885 when the drag would cancel the dictation. While you talk it is gone by default: the coral orb and its bar say it already (`listenStatus` brings "Listening · Click to send" back); "Release to cancel" still shows.
- **Live transcript box:** a rounded box (8 pt corners) filled with coral at 8%, nothing on its side (a coral bar on the left was dropped: "eyelashes", 27/12/2026). Text 12.5 pt medium italic, as a transcription is, with 2.8 pt of line spacing. A light microphone (11 pt, coral at 45%) sits at its bottom right, the words wrapping clear of it. Only the newest lines, three by default (`liveLines`, 0 to hide them, or all that fit in 320 pt); when older ones are cut, the first line shown is at 45%.
- **Spoken text:** under a hairline divider (black at 8%), 12.5 pt regular with 3.2 pt of line spacing. At most 240 pt tall; the last visible line is truncated.
