<p align="center">
  <img src="src/main/resources/assets/vframegen/icon.png" alt="VFrameGen icon" width="96">
</p>

<h1 align="center">VFrameGen</h1>

<p align="center">
  <a href="https://github.com/JMLambo/vframegen/actions/workflows/build.yml"><img src="https://github.com/JMLambo/vframegen/actions/workflows/build.yml/badge.svg" alt="Build"></a>
  <a href="https://github.com/JMLambo/vframegen/releases"><img src="https://img.shields.io/github/v/release/JMLambo/vframegen?include_prereleases&label=release" alt="Release"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MPL%202.0-blue.svg" alt="License: MPL-2.0"></a>
</p>

Frame generation for Minecraft **26.4** and **26.3** (Fabric) that works on the **Vulkan** renderer, as well as
OpenGL, including with **Iris shader packs**, **Vitrail shader packs**, **Sodium** and **Distant
Horizons**. It also has
**render scale** upscaling (spatial or temporal), **dynamic render scale** and **anti-aliasing**,
so a weaker PC can play smoothly at a decent resolution.

Other frame-generation mods call OpenGL directly. VFrameGen draws through Mojang's own renderer
abstraction (`com.mojang.renderpearl`): textures, render pipelines with GLSL shaders the game
compiles itself, and the window surface. On Vulkan it adds a few low-level hooks for exact frame
pacing.

VFrameGen doesn't rely on any proprietary hardware features. Every GPU gets the same features, even if
they work a bit differently on each one. For example, optical flow uses the dedicated hardware on NVIDIA RTX
cards and a shader version on other GPUs (see [How it works](#how-it-works)).

> **Status: beta** (current version: 1.0.0-beta.17.1). All planned features are in and it works well on the setups it was tested on
> (see [Tested with](#tested-with)). Expect rough edges on other hardware and mod combinations, and
> please [report them](https://github.com/JMLambo/vframegen/issues/new/choose).

> **Integrated graphics:** recommended to use only **upscaling and anti-aliasing** (render scale
> below 100%, an upscaler, and FXAA or SMAA) when playing on integrated graphics, with frame
> generation off. (If your PC doesn't have a dedicated graphics card, this applies to you.) There,
> a generated frame costs almost as much as a real one, so frame generation trades real frames for
> generated ones: the picture looks a little smoother, but the game responds worse.

## Installing

1. Install [Fabric Loader](https://fabricmc.net/use/) for Minecraft 26.4 (or 26.3) and
   [Fabric API](https://modrinth.com/mod/fabric-api).
2. Download the jar for your Minecraft version (`+mc26.4` or `+mc26.3` in the name) from
   [Releases](https://github.com/JMLambo/vframegen/releases) and put it in your `mods` folder.
3. Optional: [Sodium](https://modrinth.com/mod/sodium) (VFrameGen adds a page to its video
   settings), [Mod Menu](https://modrinth.com/mod/modmenu) (a button to open the settings screen from
   the mod list), and
   [Controlify](https://modrinth.com/mod/controlify) (version 4 or newer) for controller bindings.
4. In game, open **Video Settings → Graphics Backend**. Vulkan is the default on Minecraft 26.4;
   select it yourself on 26.3. It gives the best experience (the most exact frame pacing, and everything works). **OpenGL** works too: use it if
   you run an Iris shader pack (Iris before 1.12.3 only supports OpenGL) or if Vulkan doesn't work on your
   PC. On OpenGL the pacing is less exact (on a GPU with no time to spare, motion can judder; see
   [Known issues](#known-issues)), and without Sodium optical flow is not available
   (see [Compatibility](#compatibility)).
5. Turn **VSync off**, and press **F9** to toggle frame generation.

On the first launch, VFrameGen measures your PC for a few seconds in the first world you join and
picks a [preset](#presets) and a target frame rate (your display's refresh rate). A message says
what it picked; change it any time in the settings.

Requires Java 25, which Minecraft 26.4 and 26.3 already use.

## Tested with

| | |
|---|---|
| Minecraft | 26.4 and 26.3, Fabric Loader 0.20.1+ (26.4) / 0.19.5+ (26.3) |
| Backend | Vulkan (present thread) and OpenGL, both with and without shader packs |
| GPU / OS | NVIDIA RTX 4050 Laptop and AMD Radeon 660M (integrated, RADV), Linux (Fedora, KDE Wayland); NVIDIA GTX 1060 3 GB with an i7-7700 and 8 GB RAM, Windows (vanilla renderer, Vulkan) |
| Mods | Sodium 0.9.3 (26.3) and the official Sodium 0.9.4 (26.4), Iris 1.12.3 (Vulkan shader packs), Vitrail 0.13.0-beta (with Sodium 0.9.2), Aetherium 0.1.3 (with Sodium 0.9.2), Distant Horizons 3.4, Entity Model Features / Entity Texture Features with Fresh Animations, Controlify 4, Reflex 1.1.6. Also tested without Sodium, Iris and Distant Horizons (vanilla renderer) on both backends. |
| Shader packs | Complementary Unbound r5.10 + Euphoria Patches 1.11.2 (RTX 4050), Complementary Reimagined r5.10 with Vitrail and with Aetherium on Vulkan (RTX 4050), Mellow 3.5 (Radeon 660M: about 30 real fps on its Fancy preset) |

On integrated graphics a generated frame at 1080p costs about as much as a real one (on the 660M:
about 4 ms for VFrameGen's passes plus the copies and presenting), so use only upscaling and
anti-aliasing there (see the note at the top). Distant Horizons is also a big cost, so set its CPU
and Quality presets low.

Reports from other GPUs (Intel, desktop AMD) and other shader packs are very welcome.

## How it works

**Interpolated mode** (default, 2x to 6x). Each real frame is held back by one frame. The frames
between the one on screen (A) and the held one (B) are built from both, then B is shown:

1. While a real frame renders, VFrameGen copies the world colour and depth (taken just before the
   held item is drawn), a mask of the held item, and the final image with the GUI.
2. When the next real frame is finished, it warps A and B to cameras **between** them. This is a
   depth-aware reprojection: a fixed-point search per pixel, and rotation only for the sky. One of
   the two frames, the one nearer in time, builds the picture. The other only fills what that one
   could not see.
3. The camera between two frames blends position, rotation, projection and the view matrix's
   offset, so view bobbing stays smooth.
4. **Moving entities** (mobs, players, boats, minecarts) move with their own motion between the
   two frames, not just the camera's. VFrameGen tracks the 32 nearest by their position and
   bounding box, never their model, so it works the same with model mods such as Entity Model
   Features and Fresh Animations.
5. The held item and the GUI are not warped. They come from the frame nearer in time.
6. **Optical flow** (beta, on by default) measures how the picture actually moved between the two
   frames. Where it differs from what depth predicted (mob limbs, fire, particles, water, animated
   textures), generated frames follow it too, wherever the forward and backward measurements
   agree. NVIDIA RTX cards on Vulkan use their optical flow hardware; other GPUs use a shader
   version (experimental).

**Adaptive frame generation** (off by default). Instead of a fixed multiplier, VFrameGen picks
how many frames to show per real frame (1 to 8, two more than a fixed multiplier) so that real and generated frames together reach a
target frame rate. When the real frame rate drops, more frames are generated; when the real frames
reach the target alone, none are. Real frames are capped at the target. When generated frames get
dropped (drawn, but no swapchain image was free when due), it asks for fewer for a few seconds,
so that GPU time goes back to the real frames.

**Low-latency mode.** Nothing is held. The last real frame is warped toward the camera of the
frame about to render. This has less delay but is less accurate.

### Pacing

- **Vulkan, present thread** (default). The render thread renders everything and hands the final
  `vkQueuePresentKHR` calls to a dedicated thread. That thread presents each real frame as soon as
  it is ready. It then waits on the frame's GPU timeline semaphore to learn when that frame is
  really on screen, and presents each generated frame at its exact share of the measured interval.
  The queue and swapchain are shared under one lock. Generated frames are rendered right after the
  real frame, never during world rendering, so shader packs are not disturbed.
- **OpenGL, or present thread off.** Generated frames go out in Minecraft's frame-limiter sleep,
  timed from a GPU fence, or else at the very start of the next loop. That needs idle time, so the
  auto frame cap adapts real FPS until they fit.

**Auto frame cap.** With Max Framerate on Unlimited, real FPS is capped at display refresh ÷
multiplier, so no frame is produced that the screen cannot show. Some virtual displays (for example
Sunshine streaming) report 60 Hz while running at 120. In that case set **Display refresh rate** by
hand.

## What to expect

Frame generation makes motion smoother; it does not make the game itself run faster.

- **Real frame rate drops a little.** Every generated frame takes GPU time, so the game renders
  slightly fewer real frames with frame generation on (typically 10–20%, more at high multipliers
  with a heavy shader pack). For example, 41 real fps with it off became 37 real + 37 generated
  (75 shown) at 2x in one test with Complementary and Distant Horizons.
- **Adaptive mode may not reach its target.** When the GPU is already maxed out, more generated
  frames would only lower the real frame rate further, so adaptive mode settles below the target
  instead (and asks for fewer whenever generated frames are being dropped). A lower target, or
  lighter shader settings, gets closer to it.
- **Input delay is a bit higher in interpolated mode.** Each real frame is held back until the next
  one is ready, so the frames in between can be built from both; that adds about one real frame of
  delay (less noticeable at higher real frame rates). Low-latency mode does not hold frames back, at
  some cost in accuracy, and Reflex helps either way.
- **On integrated graphics, use upscaling and anti-aliasing instead.** (If your PC doesn't have a
  dedicated graphics card, this means you.) Integrated graphics share the computer's memory and
  have far less GPU power, and a generated frame needs nearly the same work as a real one to put on
  screen: reprojecting every pixel, copying the image, and presenting it. On a Radeon 660M at
  1080p, each generated frame cost about as much time as a real one, so 50 real fps with frame
  generation off became about 40 real + 20 generated: a little smoother, but the game itself
  responded worse. A render scale below 100% with an upscaler and FXAA or SMAA makes the real
  frames cheaper instead, which raises the real frame rate outright, with no artifacts. Adaptive
  mode keeps generated frames to a share of the GPU's time, so leaving frame generation on can't
  drag the real frame rate down far, but at 1080p it gains little. (It does better at lower
  window resolutions, where each generated frame costs less.)
- **With a shader pack, use upscaling too.** A render scale of about 75–85% (edge-adaptive, which
  is what Temporal falls back to with a pack) frees the most GPU time where it is scarcest: a
  higher real frame rate means less input delay, fewer artifacts, and generated frames that have
  less to guess. Much lower and shader packs get visibly grainy.
- **Optical flow follows more motion (beta).** Generated frames also follow what depth alone
  can't: mob limbs, fire, particles, water and animated textures. NVIDIA RTX cards (20 series and
  newer, Vulkan) measure it with their optical flow hardware. Other GPUs (AMD, Intel, or NVIDIA on
  OpenGL) measure it with shaders, which is experimental: less precise, and it costs some GPU time
  (it measures at a lower resolution on slower GPUs). If generated frames look wrong, turn off
  **Optical flow** and please report it.
- **Fast turns can show artifacts at low real frame rates.** The lower the real frame rate, the
  further each generated frame has to guess between two real ones. Above about 40 real fps it is
  hard to notice.

## Compatibility

- **Sodium**: works (tested with 0.9.2 and 0.9.3 on 26.3, and the official 0.9.4 on 26.4).
- **Iris**: works with shader packs on both Vulkan and OpenGL (tested with Complementary + Euphoria
  Patches and Mellow). Iris 1.12.3 officially added shader packs on
  Vulkan. Older Iris releases only support OpenGL, so use 1.12.3 or newer to run shader packs on
  Vulkan (They get translated from GLSL, OpenGL's shader language, to SPIR-V, which is Vulkan's shader language. A new shader pipeline is currently in development, codename Aperture, which allows shader packs to be written natively for Vulkan. As far as I know, this new pipeline will become part of Iris in a later release, and VFrameGen will adapt around its new features). Depth reprojection works with packs. The held item is masked by depth, because packs draw
  it themselves. With shaders off, any Iris release runs fine on both.
- **Aetherium**: works with shader packs on Vulkan (tested with 0.1.3, Sodium 0.9.2 and
  Complementary Reimagined r5.10). It cannot be installed together with Iris or Vitrail.
- **Vitrail**: works with shader packs on Vulkan (tested with 0.13.0-beta, Sodium 0.9.2 and
  Complementary Reimagined r5.10 on an RTX 4050). The held item is masked by depth and blocks behind
  water and moving mobs reproject correctly. Vitrail 0.13.0-beta needs Sodium 0.9.2; it does not
  apply against 0.9.3. Do not run Iris and Vitrail together in this instance: Sodium refuses to
  start with both registering the same option.
- **Sulkan**: frames are generated (a short test of 0.6.0 with Sodium 0.9.2 and its built-in pack on
  Vulkan; other Sulkan packs are untested).
- **VulkanFlow**: frames are generated without Sodium (a short test of 1.1.2). With Sodium 0.9.2
  installed the game crashes while compiling Sodium's terrain shader, also without VFrameGen.
- **Distant Horizons**: works. LOD terrain reprojects with its depth (tested with 3.3.4, the
  official release, and 3.4.0 RC2). A few things to know:
  - On **Vulkan**, Distant Horizons works with or without Sodium, but not together with
    Iris before 1.12.3: Distant Horizons switches itself to OpenGL to work with Iris, then refuses to
    run on Vulkan. Use OpenGL, or Iris 1.12.3 or newer.
- **Voxy**: works on OpenGL with shaders off (tested with Voxy 0.2.20-beta, with Voxy Extra and
  Voxygen, at 100% and 67% render scale). With a shader pack on, Voxy 0.2.20-beta itself crashes
  with the official Iris 1.11.7 (inside Voxy's own Iris support), which VFrameGen can't change.
  Voxy only supports OpenGL.
- **Xaero's Minimap** (tested with 26.6.2): with the rotating minimap, generated frames turn the map with
  the camera, so it moves as smoothly as the world. There is a setting for it (**Quality → Turn Xaero's
  minimap smoothly**, shown only with Xaero's Minimap installed). A few things to know:
  - Only the map picture turns. Its frame stays put, and icons and letters on the map turn with it.
  - It does nothing with the north-locked or enlarged map, and it is left still while debug text (the F3
    screen, or the fps line) is over the map, so that text does not turn with it.
  - **HUD mods that redraw the HUD only every few frames** (**Gnetum**, which OneClient bundles) keep the
    map picture older than the camera, and a map turned from an old picture would turn the wrong way. VFrameGen
    notices that the picture is not changing every frame and leaves the map still. So with Gnetum's
    defaults the map moves only when Gnetum redraws it. For a smooth map, Gnetum's `xaerohud:hud`
    entry must be **OFF**. VFrameGen turns it off for you at startup when Gnetum and Xaero's Minimap are both
    installed (only that one entry in `config/gnetum.json`; restart the game once if it changed it).
  - **Polydium**'s `xaeroMinimapHudCache` can stay on: it did not stop the map from turning in tests.
  - **Waypoint labels in the world** (icon, name, distance) move with the camera in generated frames too (**Quality → Move Xaero waypoint labels smoothly**). The box around a label is approximate, so a nearby HUD element can move with it. Gnetum's `xaerohud:hud` entry affects them the same way: leave it off for smooth labels.
- **HDR Mod** (by rrtt217): works on Vulkan. Generated frames get the same HDR colour conversion as
  the real ones, so they show the right colours on an HDR screen and are paced just as smoothly as on
  a normal screen. Very bright spots (the sun, lava, lights) keep their full brightness. The HDR mod
  also uses **F9** by default, so rebind one of the two under Controls.
- **Controlify**: optional. It adds controller bindings for the toggle and the debug capture. Needs
  Controlify 4 or newer: with an older Controlify the game asks you to update it.
- **Reflex**: works with the present thread, and recommended: it noticeably cuts input lag with
  frame generation on.
- **Polydium** (installed with OneClient): keep VFrameGen's present thread on. With VSync off on
  Vulkan, Polydium acquires the screen image only right before the blit and shows frames from a
  present thread of its own, so with VFrameGen's present thread off nothing is generated.

## Presets

**General → Preset** (also on the Sodium page) sets frame generation, render scale, upscaling and
anti-aliasing together. Changing any of them by hand shows **Custom**.

| Preset | Frame generation | Render scale | Upscaler | Anti-aliasing | Optical flow |
|---|---|---|---|---|---|
| Low-end | adaptive | dynamic | bicubic | FXAA | off |
| Balanced | adaptive | dynamic | edge-adaptive (FSR 1) | SMAA | left as set |
| Quality | adaptive | 100% | temporal (TAA) | from the temporal upscaler | on |

## Render scale

**Upscaling → Render scale** (50–100%). The world and the shader pack render at a fraction of the
window size. The image is then upscaled, and the GUI stays at full resolution. Three upscalers:

- **Bicubic** (default): Catmull-Rom, clamped so edges don't ring, then contrast-adaptive
  sharpening. The fastest.
- **Edge-adaptive (FSR 1)**: a port of AMD FidelityFX Super Resolution 1.0's EASU and RCAS. It
  estimates each edge's direction and filters along it, so edges stay sharp without jaggies, then
  sharpens without halos. A little more GPU time.
- **Temporal (TAAU)**: the world renders with a sub-pixel offset that changes every frame, and a
  full-resolution history gathers the samples (reprojected with depth; anything that changed is
  rejected so it doesn't ghost). Cleaner edges than the others, and it anti-aliases on its own,
  also at 100% render scale, where it is plain TAA. Shaders off only for now: with a shader pack it
  uses edge-adaptive.

**Dynamic render scale** lowers the render scale (down to 50%) when real frames are too slow for
the target frame rate, and raises it again when there is room. It aims for half the target in real
frames while frame generation is on (frame generation makes up the rest).

## Anti-aliasing

**Quality → Anti-aliasing**: **FXAA** (cheapest) or **SMAA** (the reference implementation by
Jorge Jimenez et al.; cleaner edges, sharper textures), with a quality setting from Low to Ultra.
It runs on the world before the GUI, so the HUD stays sharp. Not needed with the temporal upscaler.
Most shader packs have their own anti-aliasing.

## Settings

In game: **Video Settings → VFrameGen** (with Sodium) for the main options, and VFrameGen's own
settings screen for all of them: open it with the **All VFrameGen settings** button on that Sodium page or from
**Mod Menu → VFrameGen**. No other config mod is needed. The screen uses the plain Minecraft look by
default; the **Style** button switches to a modern dark look. Settings are saved in
`config/vframegen.properties`.
Toggle key: **F9** (rebind under Controls → VFrameGen).

- **General**: preset, on/off, mode, multiplier (2–6x), adaptive frame generation and the target
  frame rate, depth mode, pacing, present thread (Vulkan, needs a restart), auto frame cap,
  display refresh rate.
- **Upscaling**: dynamic render scale, render scale, upscaler (bicubic, edge-adaptive or temporal)
  and sharpening.
- **Limits**: when not to generate frames (camera jumps, fast turns, very slow real frames).
- **Quality**: sharpening of generated frames, anti-aliasing and its quality, motion blur, optical
  flow (beta; its tooltip says whether your GPU uses hardware or the experimental shader version),
  following mobs turning (on by default: generated frames redraw nearby moving mobs piece by piece,
  so their legs, heads and bodies move the way they really do; works with shader packs and with model
  mods such as Entity Model Features), GUI detection threshold.
- **Move any mod's world labels** (on by default; switch it off here if you prefer). Mods that draw names, lyrics or markers
  on the screen at a place in the world normally only update them on real frames. With this on, generated
  frames find such labels by themselves (no support needed from the mod) and move them with the camera while you turn. It costs a little extra GPU time while the camera
  moves. It can misjudge other HUD (a message fading in during a fast turn can smear briefly), wide text near the edge of the screen or with repeated letters can come out slightly garbled in generated frames, and it
  does nothing for labels that change every frame, faint glows over bright scenes, or HUD inside some shader
  packs' effects: those move on real frames like before.
- **Debug** (all off by default): a magenta tint on generated frames, F8 captures (images and
  validation frames go to `vframegen-debug/`; with the frame log on too, F8 also saves the next 24
  frames in a row), a rolling log of the last ~10 s of presented frames, and stats, pacing and
  stall lines in the game log.

The F3 screen shows `VFrameGen: N real + M generated`, and the FPS counter includes generated
frames.

## Smooth motion for other mods

When VFrameGen first finds Kangetsu Lyrics, Xaero's Minimap, or another HUD mod that uses the overlay API, it turns on
that mod's smooth-motion setting for you and shows one small message. It does this once per mod: if you switch a
setting off later, it stays off. Existing setups are left as they are. To choose everything yourself, turn off
**Turn on smooth motion for supported mods** (`autoCompat`); then nothing is turned on for you, including the
Gnetum fix below.

## Overlay API

Mods that draw text or icons at a place in the world (labels, lyrics, markers) can ask VFrameGen to keep them
moving with the camera in generated frames. Register a provider with `VFrameGenOverlays.register`, or name a
class under the `vframegen` entrypoint in `fabric.mod.json`:

```java
VFrameGenOverlays.register(sink -> {
    // key (unique per overlay), world x/y/z of its centre, half width and half height in blocks
    sink.add(myId, x, y, z, 1.0f, 0.3f);
});
```

Players can switch it off with the `overlayApiMotion` setting (shown only when a mod uses the API). Kangetsu Lyrics and
Xaero's Minimap keep their own switches. At most 8 overlays are handled per frame, each box at most 6 blocks wide and 3 high.

## Tips

- **Leave VSync off.** The present thread does the pacing, and VSync makes generated frames stutter
  (they get shown twice or dropped). With frame generation on, VFrameGen turns VSync off at startup,
  and if you turn it back on it asks whether to keep it.
- Leave **Max Framerate** on Unlimited and let the auto cap pick the real frame rate.
- Install [Reflex AntiLag](https://www.curseforge.com/minecraft/mc-mods/reflex-antilag) to cut input lag. Interpolation still adds about
  one real frame, so a lower multiplier (higher real frame rate) also feels more responsive.
- Hitches from Minecraft itself are amplified visually: with smooth frames on either side, a
  40 ms stall looks like a jump. This happens while exploring new terrain (chunk meshes, Distant
  Horizons LODs, shadow geometry). Pre-generating the world, lowering shadow distance or Distant
  Horizons' CPU load, and a low-pause collector (`-XX:+UseZGC`) all help.

## Known issues

- **OpenGL (or the present thread off) on a GPU with no time to spare: uneven frame timing.**
  Without the Vulkan present thread, generated frames can only be shown at the right moment when the
  GPU has some idle time between frames (see [Pacing](#pacing)). When it has none, which is typical
  on integrated graphics, each generated frame goes out late, just before the next real frame.
  Motion then judders: moving mobs can look torn apart, and the whole screen can flicker in
  brightness. The generated frames themselves are fine (checked frame by frame on a Radeon 660M);
  only their timing is off. On Vulkan with the present thread on (the default), generated frames
  are shown from their own thread at the right moment, and the same setup is smooth. VFrameGen
  notes it in the game log when it happens. Use Vulkan with the present thread on, or on integrated
  graphics use upscaling and anti-aliasing without frame generation.

- **OpenGL without Sodium: no optical flow, and render-scale frame generation draws at full
  resolution.** The game's own OpenGL renderer lets a draw read only 12 textures (Sodium raises
  that to 128). Optical flow needs 14 and drawing generated frames at the render scale needs 13, so
  VFrameGen checks the limit and leaves them off by itself (the setting is greyed out with a
  tooltip). Releases up to beta.5 failed on the first generated frame on this setup and could
  crash the game.

- Interpolation adds about one real frame of latency.
- Hitches from Minecraft itself (chunk loading, shader-pack shadow rebuilds, Distant Horizons LOD
  building) look worse with frame generation on: smooth motion, a pause, then a jump. They also
  happen with it off. See [Tips](#tips).
- Disocclusions (what was hidden behind something) are filled from neighbouring pixels, so fast
  sideways motion can smear edges a little. Things that move on their own without moving as a
  whole (waving leaves, water, swinging limbs) are only as smooth as the real frames, unless
  optical flow is on; the shader version (GPUs without optical flow hardware) is less precise.
- Entity motion only works in interpolated mode (low-latency mode has no next frame to take it
  from).
- The temporal upscaler is for shaders off (it uses edge-adaptive with a shader pack), and fast
  mobs can leave a faint trail with it.
- Transparent HUD parts show the world behind them as of the nearer real frame.
- Intel and desktop AMD GPUs have not been tested yet, and Windows only on one older PC.

## Building

JDK 25, then `./gradlew build`. The jar is in `build/libs/`. `./gradlew runClient` starts a dev
client and uses ZGC. On the `26.3` branch it runs in `run/` and loads the mods in `run/mods`
(Sodium, Iris, Distant Horizons). On `main` (26.4) it runs in `run-26.4/` and loads 26.4 builds of
mods from `run-26.4/mods` (for example Sodium 0.9.4). Mod Menu and Controlify are left
out of the 26.4 dev client until they have 26.4 builds.

Every push to `main` and every pull request is built on GitHub Actions. The jar is attached to
each run.

## Releasing

1. Set `mod_version` in `gradle.properties` (for example `1.0.0-beta.13`) and commit it.
2. Tag the commit with the version and its Minecraft version, and push the tag. The same mod version
   ships for both 26.4 (`main`) and 26.3 (the `26.3` branch), so tag each branch:

   ```bash
   git tag v1.0.0-beta.13+mc26.4   # on main
   git push origin v1.0.0-beta.13+mc26.4
   git tag v1.0.0-beta.13+mc26.3   # on the 26.3 branch
   git push origin v1.0.0-beta.13+mc26.3
   ```

The **Release** workflow checks that the tag matches `mod_version`, builds the mod, and publishes a
GitHub Release with the jar and the version's section of `CHANGELOG.md` as its notes (changes to the mod
itself, so keep repo-only changes such as README, CI and templates out of it), then uploads the jar to CurseForge. A tag
with a suffix (`-beta.1`) is marked as a pre-release.

## Contributing

Bug reports and testing on other setups are the most helpful. See [CONTRIBUTING.md](CONTRIBUTING.md).
Changes are listed in [CHANGELOG.md](CHANGELOG.md).

## License

VFrameGen is open source under the [Mozilla Public License 2.0](LICENSE) (MPL-2.0). The short
version, which is not legal advice (the [LICENSE](LICENSE) text is what counts):

- **Free to use.** Play with it, put it in your streams, videos, servers and modpacks.
- **Open to developers.** You can read, fork, change and learn from the source, and share builds
  of it, including your own changed ones.
- **Share changes to VFrameGen's own files.** If you share a version where you changed VFrameGen's
  files, those changed files stay under MPL-2.0 and their source must be available. You can still
  combine VFrameGen with your own code under any license, as long as your own files are separate.
- **Credit stays.** Keep the copyright notices and the license text with the code.

**Older versions.** Up to and including 1.0.0-beta.14 VFrameGen was published under the MIT License
(text in [LICENSE-MIT-1.0.0-beta.14.txt](LICENSE-MIT-1.0.0-beta.14.txt)), and 1.0.0-beta.15 under the
VFrameGen Community License (text in
[LICENSE-Community-1.0.0-beta.15.txt](LICENSE-Community-1.0.0-beta.15.txt)). Those releases stay
under the license they came with, for everyone who already has them. The next release after
1.0.0-beta.15 uses MPL-2.0.

### Official downloads

- [GitHub Releases](https://github.com/JMLambo/vframegen/releases)
- [CurseForge](https://www.curseforge.com/minecraft/mc-mods/vframegen)

These are the places the author publishes builds to; builds from elsewhere are not made by the author.

### Third-party parts

The edge-adaptive upscaler is based on AMD FidelityFX Super Resolution 1.0
(MIT, © Advanced Micro Devices, Inc.); its notice is in the shader files. SMAA is the reference
implementation by Jorge Jimenez, Jose I. Echevarria, Belen Masia, Fernando Navarro and Diego
Gutierrez (MIT); its notice is in `shaders/include/smaa.glsl`. Those parts keep their own licenses.
