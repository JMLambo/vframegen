# Changelog

## Unreleased

- **Extra frames no longer stop when something new shows up**: the first time new things came on screen, like mobs, particles or water, the extra frames could stop for up to a minute while everything for them was being prepared. Now what's already prepared keeps them going until the rest is done. With Vulkan, they also start almost right away when you join a world. For the first moments, small details can look a little less clean.
- **Blurred block edges stay in one piece**: with a shader pack that blurs things out of focus (depth of field), the soft, coloured edge of a block could break up or leave lines in the sky when you walked right up to it. In Interpolated mode, that soft edge now moves along with the block.
- **Fewer thin lines next to block edges**: when you moved or turned fast, a block's edge could leave a thin, slightly coloured line in the sky a few steps away from it. The sky now ignores the block's edge colour.
- **Less block colour where the background shows**: when a block moved over a spot, the extra frames could fill the gap with the block's colour instead of what was really behind it. They now use the background.
- **No more holes in blocks right next to you**: when you moved fast past a tree or a pillar close by, the extra frames could show holes in it, with the world behind showing through. Blocks close to you now stay whole.
- **No more dark dots around mobs**: up close, a mob's edge could show a row of tiny black dots in the extra frames. Those are gone.
- **Close blocks keep their shape when you rush past them**: moving fast right next to a tree or a pillar could cut a piece out of its top or side in the extra frames. The whole block is there now.
- **Cleaner edges against the sky**: when you moved fast, the grass at the edge of a hill could leave loose lines or slits of sky next to it, and a post close to you could lose its top corner. Those are fixed.
- **Cleaner spot where a near block meets something far away**: a wall far behind a pillar could look doubled or torn where the two meet, and with a shader pack a thin pale line could show between them. Both are gone.
- **Extra frames are much cheaper**: finding other mods' labels in the world ("Move any mod's world labels", on by default) was slowing down every extra frame, even with no labels on screen. That work is now done in a much lighter way, so you should get more frames per second, with or without a shader pack. The labels themselves move just like before.
- **No more "shield" around mobs far away**: with something detailed behind a mob, like the houses of a village, the extra frames could show a flickering, see-through ring around it. The background next to mobs now stays as it is.
- **Clean outlines around moving animals**: a thin line of the old background could stick to the outline of an animal while it walked. That line is gone, with and without a shader pack.
- **The world behind animals looks right**: when an animal walked past, the spot it left could show a wrong patch for a moment. The extra frames now remember what was there before.
- **Dropped items next to animals**: an item lying by an animal's legs could be cut in two, disappear for a moment, or leave red scraps on the leg. It now stays whole.
- **The world moves smoothly behind the chat box and other dark see-through overlays**: things behind them used to stand still in the extra frames, so you could see them twice at the edge of the overlay. Now they move like everything else. A big overlay costs a little more graphics power; without one, nothing changes.
- **No more double block edges in Low latency mode**: when you moved fast, the edge of a close block could show up twice. That is gone.
- **No more smear at the edge of the screen in Low latency mode**: when you turned fast, the side of the screen you turned towards was a blurry smear in the extra frames. The ground, walls and sky now carry on there, nice and sharp.
- **Waypoint names stay clean**: names from Xaero's Minimap could show up two or three times, or change size a little while you moved. There is now one of each, in its real size.
- **Fences, chains and iron bars right in front of you stay whole**: when you rushed past thin things close by, they could split in two or lose pieces in the extra frames. Now they stay in one piece, in both modes.
- **No more stripes at the screen edge**: turning very fast next to an animal could leave stretched stripes at the side of the screen. The scenery now carries on there instead.
- **Fewer ghost outlines in the sky**: a post or chain could leave a faint outline of itself in the sky when you moved fast. There are fewer of those now, and they are fainter.
- **Smoother background next to posts and chains**: when you moved fast, the wall or horizon right beside a post could jump up or down a little, or show a scrap of the post itself. It now lines up much better.
- **Text on top of the minimap stays straight**: other text or boxes lying over Xaero's turning minimap could tilt along with the map. Only the map turns now.
- **No more outline of your held item on ice, glass and water**: with a shader pack, turning or walking over ice could show the shape of whatever you were holding next to it, in both modes. The ice now simply carries on there.
- **Cleaner ice and glass with a shader pack**: ice could show thin lines where the ground below it changes, the top edge of a glass pane close to you could go missing, and the sky behind glass could cut pieces out of the wall next to it. All three are fixed, and so are the dark strips that could show next to glass.
- **Glass looks right against the sky with a shader pack**: when you moved fast, the thin frame of a glass block could break into dashes and leave a pale copy of itself in the sky, and clouds seen through tinted glass could look torn. Glass now stays in one piece.
- **Clean particles and mobs on ice with a shader pack**: flames, sparkles and other particles in front of ice could get black edges or turn completely black, and mobs standing on ice could have a thin dark line around them. Both now look the way they should.
- **Particles stay whole and move smoothly**: flames, sparkles, leaves and other solid particles could fray, lose pieces or leave scraps behind when they moved fast, most of all in front of a mob's legs. In Interpolated mode, the extra frames now draw each one right where it belongs. This is part of "Follow mobs turning", and costs a little more graphics power when there's a lot going on at once.
- **Tidier edges behind tinted glass, and around mobs on ice**: with a shader pack, the horizon behind tinted glass could look ragged, and mobs on ice could have a dotted line next to them. Both are mostly gone.
- **No more item outline with a lower render scale**: with a shader pack and a render scale below 100%, the shape of your held item could still show up on ice and glass. That's fixed.
- **Clean dives and jumps out of the water**: for a moment, the extra frames could show the view from above and below the water at the same time, with torn strips and a pale outline around your held item. Now you see one or the other.
- **Water no longer looks torn up close**: with a shader pack, the bottom of a pool, the shore or a reflection could show up twice or in pieces while you swam or moved along the water. It now holds together, also around your held item. The tiny bubbles and specks under water no longer leave little squares on it either.
- **Better glass, ice, slime and honey in fast turns**: with a shader pack, turning quickly next to these blocks could show a pale or grey patch beside your held item, cut a strip off a block right next to you, or leave dark dashes and specks along edges and in the white frame of glass. Reflections on ice could also leave a dark patch or a thin bright line at the side of the screen. Most of that is gone.
- **Much cheaper extra frames, most of all with a shader pack**: floors, walls, water and other flat surfaces are now moved as one piece instead of pixel by pixel. In our tests with a shader pack, an extra frame cost about a third less while swimming, and about half as much right next to a wall. That leaves more graphics power for the game itself.
- **No pale outline around a held sword**: with a shader pack, something dark behind your sword or block, like an animal, could leave a thin white line along the item's edge next to ice, glass or water. The item now keeps its normal soft edge there, and the extra frames cost a little less next to those blocks when there are animals around.
- **Water around your held items looks right**: swimming at the surface could show a flat, blurry patch with a dark outline next to whatever you were holding, and a smeared band at the bottom of the screen. Those are gone, and so are the thin strip right beside a held block and the bright curved line that could show under water.
- **Walls right next to your face stay in one piece**: with a shader pack, a wall very close to you could be cut along a straight line, with one half standing still for a moment. The whole wall moves now. Your own shadow glides over it instead of fading from one place to the next, and there are no more bright patches beside or under your sword.
- **Clean block outline**: with a shader pack, the thin outline around the block you look at could look frayed in the extra frames. It's a clean line again.
- **Your held item keeps its soft edge**: shader packs with depth of field give your held item a soft, slightly coloured edge. It was missing in the extra frames, so it could flicker while you turned. Now it's there all the time.
- **No more flashes of sky when you come up out of the water**: right at the surface, the extra frames could show bright or black patches of sky for a moment with a shader pack. Those are gone.
- **Smooth edges where hills, walls and glass meet the sky**: while you moved, the top of a hill or wall could get jagged, dashed or doubled lines along the sky in the extra frames, and some clouds right behind it got small white dashes. The edge is now as smooth as in normal frames. In fast turns with a shader pack, there's also no more dark line along a wall or a tinted glass block where new sky comes into view, and no more thin pale lines across tinted glass.
- **Cleaner spots right beside your held item**: with a shader pack, turning very fast could leave pale or bluish bits along your sword or block, a dark patch at the corner of a totem, or a bright strip next to a glass block in your hand. Those are gone or much softer now.
- **No more pale stripes next to dark glass, slime and honey**: with a shader pack, a pale stripe could show in the extra frames right beside one of these blocks in a dark place. The spot now stays as dark as it should be.
- **Water right in front of you looks right in Low latency mode**: while you moved over water with a shader pack, the water closest to you could come out much too bright in the extra frames, with a dark shape around whatever you were holding. It now matches the water in normal frames much better.
- **Cleaner legs on moving mobs**: when a mob's legs crossed, thin orange or white lines could show up between them in the extra frames. Those are gone.
- **Glass and ice look right beside what you're holding**: when you turned fast, bright holes or blotches could appear in glass and ice next to your held item.
- **No more faint stains in the sky**: with a shader pack, turning fast could leave pale or dark smudges in the sky of the extra frames. Those are gone.
- **No more long freeze while the mod gets ready**: the first time you played with the mod, and again when you changed the render scale, the game could stand still for half a minute or more. The mod now gets ready in the background while you play. You only see normal frames until it's done, then the extra frames start by themselves. On OpenGL, a few short hitches are still possible the first time. Loading a shader pack can still take a while, because that part isn't the mod.
- **A likely fix for the crash on RTX 50 cards**: with an NVIDIA RTX 50 card and Vulkan, the game could crash soon after you loaded a world with frame generation on. It looks like a problem in NVIDIA's driver, and VFrameGen now avoids the thing that seems to set it off.

## 1.0.0-beta.17.1

This small update cleans up how mobs look while you walk around them. You can see it with and without a shader pack.

- **Cleaner mobs while you walk around them**: the extra frames could show tiny see-through dots in a mob that stands still, a thin line of light around it, or small gaps where its legs cross or two mobs overlap. It was easiest to spot on sheep. Mobs now look much closer to the real frames.
- **Mobs no longer break up with Polydium**: if you use Polydium, mobs without a custom model (from a pack like Fresh Animations) could show dots and torn edges in the extra frames. They now stay in one piece like all other mobs.
- **Background blur stays with the mob**: shader packs with depth of field leave a soft, slightly coloured edge around mobs. In the extra frames that edge could slide off the mob when you moved the camera. It now moves along with the mob.
- **No more faint outline against the sky**: dark mobs could leave a thin shadow of themselves on the sky next to them. That's gone.
- **Waypoint names and lyrics move smoothly near mobs again**: in beta.17, names from Xaero's Minimap and lines from Kangetsu Lyrics could go back to jumping between real frames whenever a moving mob was nearby.

Good to know: drawing mobs this cleanly takes a little more graphics power than in beta.17 when mobs are near. If you'd rather have the extra speed, you can turn off "Follow mobs turning" in the settings.

## 1.0.0-beta.17

This update is about how the extra frames look. Glass, held items, screen edges and mobs all stay in one piece much better now, with or without a shader pack.

- **Glass, ice and water no longer break up**: when you moved, glass, stained glass, ice and other see-through blocks could get torn edges and little speckles on the extra frames. VFrameGen now moves the see-through block and the world behind it separately, so both stay in one piece. It works with shader packs too (through Iris), in Interpolated and Low latency mode. It costs a little more graphics power per extra frame. With the Temporal upscaler on, these blocks still work the old way for now.
- **Cleaner edges around your hands with shaders**: with a shader pack that blurs or splits colors (depth of field with chromatic aberration, for example), the extra frames could leave ragged outlines and bits of color peeling off your hand or the item you hold while you turn. They now stay much closer to the real frames. Your shader settings are left as they are.
- **No more "wall" at the side of the screen when you turn**: turning quickly could show a straight vertical line near the left or right edge, further in the faster you turned. The extra frames now fade smoothly across that spot.
- **No more ghost of your held item with shaders**: next to that line you could see a faint copy of the item's outline. VFrameGen now remembers what was behind your hand a moment ago and shows that instead. If you turn very fast towards something you haven't seen yet, it still has to guess, so that small spot can look a bit soft.
- **Darker screen corners stay where they belong**: many shader packs make the sides of the picture a little darker. On extra frames that dark area moved along with the view, which could leave a faint jagged outline of your held item in the sky. The extra frames now keep it in place. VFrameGen works out how strong it is while you look around, so right after joining a world it can take a few turns.
- **Low latency mode looks cleaner with shaders too**: turning could leave stripes at the side of the screen and a jagged copy of whatever was next to your held item. Those spots are now filled with what was there a moment ago, or with a soft guess if you haven't seen it yet.
- **Mobs at the edge of the screen**: a mob right at the side of the screen could turn into stripes while you turned. The extra frames now show the mob instead.
- **"Follow mobs turning" looks much better, and is now on by default**: the extra frames now redraw nearby mobs piece by piece, so legs and heads keep their shape better while a mob walks or turns, and the ground around them stays cleaner. It works with shader packs (through Iris) and with Fresh Animations too. Mobs also stay in one piece when you flick the camera, strafe or jump around them, even if they were just off the screen a moment ago. Feet can still look a little rough where two legs cross. It only works in Interpolated mode. If you already had VFrameGen, this update turns the setting on once. If you'd rather not use it, switch it off in the VFrameGen settings and it stays off.

## 1.0.0-beta.16

This update is mostly about speed. If you use frame generation on OpenGL (the default on Minecraft 26.3), or with a shader pack, you should get a lot more frames per second than in beta.15.

- **Much faster on OpenGL**: in beta.15, turning frame generation on could cut your real frame rate in half or more. The extra frames were far too costly to make (about 15 times more than before on an RTX 4050). They are cheap again, about the same as in beta.14, and still much cheaper than in beta.15 with "Move any mod's world labels" on.
- **Low latency mode on OpenGL works properly again**: Adaptive mode could barely add any extra frames, for example about 100 shown instead of 230. It was counting the time the game spends waiting for your graphics card as a cost of each extra frame. That wait happens anyway, so it is not counted any more.
- **Better with heavy shader packs**: Adaptive mode could drag your real frame rate down to about half. It asked for too many extra frames because it forgot the short pauses used to space them out evenly. It counts them now, so your real frame rate stays close to what you get with frame generation off.
- **A little faster with many mobs**: the game no longer spends about half a millisecond on every frame checking the blocks around each nearby mob. Mobs that stand still reuse the answer for half a second. It helps most with lots of mobs around and a slower processor.
- **New license**: I changed my mind about the license. The VFrameGen Community License from 1.0.0-beta.15 is gone, and VFrameGen is now properly open source under the Mozilla Public License 2.0 (MPL-2.0). Playing with it, making your own changes and sharing them is all fine, and the old rule about only downloading from the official pages no longer applies. If you share a changed version, the files you changed stay open under the same license. Earlier versions keep the license they were released with.

## 1.0.0-beta.15

- **New license**: from this release on, VFrameGen uses the VFrameGen Community License instead of MIT. It is short and written in plain words. You can still play with it, read and change the code, make your own fork and reuse parts of it in your own projects. What is new: you must credit the original ("Based on VFrameGen by JMLambo") when you share it or reuse its code, and the mod itself may only be downloaded from the official pages (GitHub Releases and CurseForge), not from other websites. Every version up to 1.0.0-beta.14 was released under MIT and stays MIT for good.

- **New (experimental)**: "Follow mobs turning" is a new setting, off by default. When on, the extra frames move mobs the way they really move: a leg swings from the hip and a head turns on the neck, instead of the whole mob sliding and smearing while you turn the camera. It also ignores sudden jumps, like a mob appearing or being teleported, and works with model mods like Entity Model Features, Entity Texture Features and Fresh Animations. It is experimental, so it may cause odd-looking artifacts, and very fast leg swings can still look a little off. With the setting off, nothing changes.
- **Fix**: on extra frames, the edges of mobs no longer get flecks of the grass or ground behind them. It showed most with several mobs walking past while you turn the camera. A few small flecks can still show on the thinnest parts.

- **New**: "Move any mod's world labels" is now on by default. Some mods draw names, lyrics or markers on your screen at a spot in the world. Normally those only move on real frames, so they look choppy when you turn the camera. VFrameGen now finds them by itself, from any mod, and slides them smoothly with the camera. It adds a small cost while you turn. If you don't like it, switch it off in the VFrameGen settings.
- It can still get things wrong: a message that fades in while you turn fast can smear for a moment, and labels that change every frame, glow faintly over bright scenes, or sit inside some shader packs' effects will just move on real frames like before. Wide text near the edge of the screen, or text with repeated letters, can also come out slightly garbled on generated frames while you turn fast.
- **New**: other HUD mods can now ask VFrameGen to keep their in-world labels moving smoothly with the camera, so they don't smear in generated frames. Kangetsu Lyrics uses this now and looks exactly the same as before. There is a new setting "Move other mods' world labels smoothly" (on by default); it only shows up when another mod uses this.
- **New**: the first time VFrameGen finds a mod it can keep smooth (Kangetsu Lyrics, Xaero's Minimap, or other HUD mods), it turns on that mod's smooth-motion setting for you and shows a small message, once. If you switch one off yourself, it stays off. New setting "Turn on smooth motion for supported mods" (on by default); turn it off if you would rather choose each one yourself. If you already had VFrameGen set up, nothing changes for you.

- **Fix**: with Xaero's Minimap turning smoothly, anything drawn on top of the minimap, like controller button hints, no longer turns around with the map. Only the map itself turns now. With a round minimap, the corners outside the circle and the ring around it stay still too.
- **Fix**: with Xaero's Minimap, waypoint names in the world glide smoothly again when you turn the camera instead of jumping between real frames. The latest Xaero changed how it places those labels, and VFrameGen was looking in the wrong spot.
- **Fix**: the automatic label detection no longer moves Xaero's turned minimap by mistake.

## 1.0.0-beta.14

- **Fix**: in third person, your own character and its name tag no longer smear or show a faint double while you turn the camera fast. Frame generation now keeps your player steady on generated frames, including a held sword. Low latency mode can still show a little ghosting; interpolated mode looks clean.
- **New setting**: "Smart own-player lock in third person" (on by default). When another mob or player stands right next to you, it is left to move normally instead of being held still with you. Turn it off to always use the wide area around your player.

## 1.0.0-beta.13.1

A small fix on top of 1.0.0-beta.13 (hotfix 1).

- **Fix**: frame generation now behaves correctly when the camera ends up inside a block.

## 1.0.0-beta.13

- **New settings screen**: VFrameGen now has its own settings screen, so you no longer need Cloth Config.
  Open it from Mod Menu or from the "All settings" button on the VFrameGen page in Sodium's video settings.
  Your settings carry over as they are. It uses the plain Minecraft look by default; switch to a modern dark
  look with the Style button if you prefer.

- **Brighter bright colours**: sharpening and generated frames no longer cut bright colours down to normal brightness. When
  the game draws in HDR (with a shader pack or mod that uses a high-range picture), very bright spots like
  the sun, lava and light sources keep their full brightness. Normal (non-HDR) play looks exactly the same.

- **HDR support (rrtt217's HDR Mod)**: with the HDR mod on Vulkan, generated frames are now shown on their own
  timing again, as smooth as on a normal screen. Before, VFrameGen turned that off on HDR screens because
  the generated frames came out in the wrong colours; they now get the same HDR colour conversion as the
  real frames. Normal (non-HDR) screens work exactly as before.

## 1.0.0-beta.12

- **Controller buttons (Controlify)**: the VFrameGen buttons show up again with Controlify 4, the newest
  version. If you still have Controlify 3, the game asks you to update it instead of crashing.

- **Gnetum + Xaero's Minimap**: if you use both, VFrameGen now changes the one Gnetum setting that kept the
  minimap and waypoint labels from moving smoothly, so you don't have to. Restart the game once if it
  tells you it changed something.

- This same version is also out for **Minecraft 26.4**: download the `+mc26.4` file if you play on 26.4.

## 1.0.0-beta.11

- **Xaero's Minimap**: the waypoint labels drawn in the world (icon, name and distance) now move smoothly in
  generated frames. They are HUD at the waypoint's place on screen, so they used to stay where the real
  frame drew them and jump on the next one while the world moved on. A setting turns it off (shown only
  with Xaero's Minimap installed). Like the minimap, it needs the HUD to be redrawn every frame:
  with Gnetum's `xaerohud:hud` entry on, the labels keep stepping.

- **Xaero's Minimap**: the map no longer shakes on fast turns. The turn included the map's frame, which
  turned with it, and the corners the turn uncovers showed the unturned picture as slanted seams: the
  turn now covers only the picture, and the corners are filled with the picture mirrored back in. The
  map is also left as it is while debug text (the F3 screen, or the fps line and VFrameGen's line under
  it) is over it, so that text no longer turns with the map. A large square map that Xaero keeps north
  locked (it does not rotate) is no longer turned either: the check used a different size than Xaero's. With mods that cache or space out the HUD
  (Polydium, Gnetum), the map picture in some real frames is older than the camera, so the map is turned
  only while the real frames' pictures are changing every frame (checked with a small read of the map).
  Gnetum's `xaerohud:hud` entry and `numberOfPasses` (and Polydium's `xaeroMinimapHudCache`) decide how
  often the map is redrawn: with them caching it, the map stays still in generated frames.

- **Polydium** (OneClient): frame generation no longer depends on the order the mods load in. Polydium
  skips vanilla's present call when it shows the frame from its own present thread, and VFrameGen's
  hook around that call then never ran in setups where VFrameGen's mixin was applied first, so
  nothing was generated. VFrameGen's hooks around the frame's blit and present now always enclose
  other mods' wrappers.
- The **vignette** (darkened screen edges) no longer flickers with Gnetum (OneClient). Gnetum draws
  the HUD in layers on only some frames, so the vignette was drawn on one frame in a few. The last
  vignette is now kept for half a second after vanilla last drew it.

- **Adaptive mode** no longer stops generating frames until you turn it off and on again. Its GPU
  budget learns what a generated frame costs only while frames are generated, so one spike (joining
  a world, switching mode) could hold generation near 1x for good. The learned cost now starts over
  on a new world or mode switch, single samples are capped, and the estimate fades when nothing is
  measured so frames are tried again.

- **Low latency** generates frames again with Polydium (OneClient) on Vulkan. Polydium acquires the
  screen image only right before the blit, and low latency skipped every frame because it found
  none at the start of the loop. With the present thread on and its queue ready, it no longer needs one.

- **Kangetsu Lyrics**: the lyrics it places in the world now move smoothly in generated frames, with
  the camera and with the lines' own motion, instead of stepping at the real frame rate. Kangetsu draws
  them over the finished frame like the HUD, so generated frames used to keep them where the real frame
  had them. On by default; toggle in the config, shown only with Kangetsu Lyrics installed (tested with
  1.3.0), in interpolated mode. HUD that stays in place (hotbar, minimap) is never moved with them. Only whole lines move: the beat animation of single words still updates on real frames, and the
  motion blur and vignette still treat the text as it was in the real frame.

- **Xaero's Minimap**: generated frames turn the map by the change in the camera's own yaw (the angle
  Xaero draws it with). Before, the turn came from the interpolated view matrix, which made the map
  turn too far when the camera turned a lot between real frames, as at a low base frame rate. The F3
  text over the map no longer turns with it either (the map is left as it is while F3 shows).

## 1.0.0-beta.10

- **Low latency** frame generation no longer halves the real frame rate. It waited on the render
  thread before each real frame to space out its generated frames, which made every loop longer
  and the next wait longer still. On Vulkan the present thread now shows them at their time (as in
  interpolated mode) with no waiting; on OpenGL it only waits as long as the frame limiter would
  have slept anyway. Like interpolated mode, it now caps real frames at refresh rate / multiplier
  when no frame limit is set.

- **First-person Model**: your own body no longer shakes in generated frames. It is kept in place
  like the held item instead of being warped as the ground behind it (tested with First-person
  Model 2.7.3 and Not Enough Animations 1.12.7).

- With **Aetherium** 0.1.4 shader packs, players, slimes and other see-through entities are shaded by
  the pack again while frame generation is on, and the First-person Model body is kept in place
  there too (it was drawn after the pack's lighting and not found by the lock).

- Vulkan present queue: a generated frame waiting while the window is resized is dropped instead of
  being shown on the new swapchain, a failed blit no longer leaves a buffer and swapchain image stuck
  (the swapchain is recreated), and swapchain recreation never proceeds while the present thread is
  still showing a frame.

- The glowing outline (spectral arrows, the glowing effect) no longer flickers with a render scale on:
  generated frames were built from an image taken before the outline was drawn (tested with Iris
  1.12.1 and Complementary Reimagined on Vulkan).

- **Xaero's Minimap**: with its rotating minimap, generated frames now turn the map with the camera, so it
  turns as smoothly as the world (it used to update only on real frames). The map's picture is turned as
  a whole, so icons on it turn with it. It does nothing with the north-locked or enlarged map. There is a
  toggle in the config, shown only with Xaero's Minimap installed (tested with 26.6.2).

- **OneClient**'s pause menu blur covers the whole screen with render scale or dynamic render scale
  on (it only covered the top left part).

- Frame generation works with **Aetherium** shader packs on Vulkan (tested with Aetherium 0.1.3,
  Sodium 0.9.2 and Complementary Reimagined r5.10 on an RTX 4050). Mobs no longer look see-through
  or shake, blocks no longer get a blue outline, the held item stays in place, and the world no
  longer shakes with view bobbing.

## 1.0.0-beta.9

- Frame generation works with **Vitrail** shader packs on Vulkan (tested with Vitrail 0.13.0-beta,
  Sodium 0.9.2 and Complementary Reimagined r5.10 on an RTX 4050). Joining a world no longer crashes
  with "Close the existing render pass before creating a new one", mobs no longer disappear and the
  held item no longer leaves artifacts. Blocks seen through water stay put between generated frames,
  and moving mobs no longer drag the blocks behind them. A pack's own motion blur gets the same
  warning as with Iris.

## 1.0.0-beta.8

- Sharper generated frames with the Temporal upscaler: they read its image with a sharp filter
  instead of a plain blend between pixels, which made them about 5% softer than the real frames
  around them (fine textures such as grass shimmered between sharp and soft while moving). Now they
  match.
- New experimental setting, off by default: **Follow mobs turning** (Mod Menu → VFrameGen →
  Quality). Generated frames also turn moving mobs with their body, not only move them. Uses the
  game's own body rotation, so it works with model mods such as Entity Model Features. No visible
  difference in tests yet.
- On OpenGL (or with the present thread off), when the GPU has no time to spare between frames
  (typical on integrated graphics), generated frames reach the screen late, right before the next
  real frame: motion judders, moving mobs can look torn and the screen can flicker in brightness.
  Vulkan with the present thread on (the default) is not affected. VFrameGen now says so once in the
  game log when it happens, and the README lists it under known issues.
- Debug: with F8 captures and the frame log both on, F8 also saves the next 24 frames in a row.
- Correction to the 1.0.0-beta.7 notes: the optical-flow edge fix applies to both kinds of optical
  flow (NVIDIA hardware and the shader version on other GPUs), not only NVIDIA. It was measured on
  NVIDIA.

## 1.0.0-beta.7

- More real fps with frame generation on a GPU that is already busy. The auto frame cap lowered the
  real frame rate whenever generated frames came out off time, and kept lowering it, down to half,
  even when that didn't help (the GPU, not the cap, was the limit). It now checks each step down,
  goes back up when it didn't help, and waits longer before each new try. On a Radeon 660M at 1080p
  (2x) real fps went from 44 to about 52.
- Motion blur is cheaper with the same look: whether a pixel is GUI or the held item is worked out
  once per real frame instead of again for every blur sample on every shown frame, and short smears
  take fewer samples. Together about 9 more real fps on the 660M with motion blur on.
- Cleaner edges in generated frames with optical flow on (NVIDIA): the edges of nearby blocks, such
  as a tree trunk you walk past, no longer bulge or leave dark streaks. Optical flow is now left out
  right at the edge of a nearby block, where depth already moves it exactly; mobs keep it. No
  measurable cost.

## 1.0.0-beta.6

- Fixed frame generation failing on the first generated frame (and the game then crashing) on OpenGL
  without Sodium. The game's own OpenGL renderer lets a draw read only 12 textures, and a generated
  frame read 14. VFrameGen now checks the limit: without enough slots, optical flow and drawing
  generated frames at the render scale are left off by themselves, and a failure can no longer crash
  the game afterwards. Sodium raises the limit, so nothing changes with Sodium installed, or on
  Vulkan.
- Fixed a crash on joining a world with the official Iris release and shaders off ("Use of a disposed
  LocalRef").

## 1.0.0-beta.5

- Coming up: better compatibility with other mods will be the main focus of the next few betas,
  along with smoothing out the experience on more hardware setups.
- Generated frames are cheaper to make: the second real frame is only searched where it is used,
  and each search stops once it has found its pixel. On a Radeon 660M at 1080p a generated frame
  went from about 9 ms to about 4.3 ms of GPU time, with the same picture.
- Below 100% render scale, generated frames are drawn at the render scale and upscaled like the real
  frames (same upscaler, sharpening and anti-aliasing), with the GUI and held item kept at full
  resolution. With the Temporal upscaler, which generated frames can't use, the new
  "Generated-frame upscaler" setting picks Full resolution, Bicubic or Edge-adaptive.
- Adaptive mode keeps generated frames within a share of the GPU's time. On GPUs where a generated
  frame is expensive (a laptop iGPU at 1080p), asking for more of them to reach the target slowed
  the real frames, which then asked for even more: real fps could fall from 60 to 15.

## 1.0.0-beta.4

- Shader optical flow ignores blocks with almost no texture (sky, fog, plain walls), where its matches were noise.
- Optical flow on every GPU (experimental where there is no optical flow hardware: AMD, Intel, or
  NVIDIA on OpenGL). It is measured with shaders, as a coarse-to-fine block search in the spirit of
  FSR 3's optical flow (draw passes, since the game's renderer has no compute shaders), with a
  median filter against wrong matches. Its measuring resolution follows its GPU time (about 1 ms at
  most), so slower GPUs measure smaller. NVIDIA RTX on Vulkan keeps using its optical flow hardware.
  The setting is now "Optical flow (beta)"; its tooltip says which kind your GPU uses.
- The Quality preset turns optical flow on, and the Low-end preset turns it off (its GPU time goes to
  the real frames instead).

## 1.0.0-beta.3

- Hardware optical flow on NVIDIA RTX (20 series and newer, Vulkan), in beta: the GPU's optical flow unit
  measures how the picture moved between the two real frames, and generated frames follow the part
  depth reprojection cannot see (mob limbs, fire, particles, water, animated textures). Camera and
  whole-entity motion still come from depth; the flow is used only where both directions agree and
  it differs from depth by more than a couple of pixels. On by default where supported (setting
  "Hardware optical flow", greyed out on other GPUs); interpolated mode only. About 0.25 ms of
  render-thread time per real frame. Beta: tested on an RTX 4050 only so far; turn it off if
  generated frames look wrong.
- Screenshots (F2) with render scale below 100% (for example dynamic render scale with a shader
  pack) were the small world image without the GUI. They are the full-size picture again.
- Adaptive frame generation can go up to 8x (fixed multipliers stay at 2x to 6x), for very low
  real frame rates.
- Adaptive mode asks for fewer generated frames whenever some get dropped (drawn, but no swapchain
  image free when due): they cost GPU time and were never shown. The ceiling moves in tenths and
  recovers within seconds once drops stop.
- Fixed input lag and the game slowing down and catching up in waves with the present queue: frames
  could queue two or three real frames deep. The queue is now kept about one real frame deep
  (generated frames beyond that are not drawn), which also gave real frames their GPU time back.

- Generated frames no longer go missing with a GPU-heavy shader pack on Vulkan (NVIDIA): each one
  now takes a swapchain image only when it is due, on a second queue of its own, instead of holding
  one while it waits. Before, with the render thread a frame ahead, the swapchain ran out of images
  and adaptive mode fell well short of its target (for example ~130 of 180 fps). Used only with a
  plain 8-bit sRGB swapchain (not with an HDR mod) and when the GPU has a spare graphics queue;
  otherwise frames go through the swapchain as before.

## 1.0.0-beta.2

- Blocks next to moving entities no longer flicker in generated frames. Only pixels an entity
  actually drew move with it: the depth is kept from before entities are drawn (they get a pass of
  their own), so the floor under a mob and walls beside it stay put. Works with shader packs too
  (with Iris the entities are drawn just before the held item, so depth of field still focuses on
  them). The padded box around each entity also no longer reaches below its feet or into blocks
  beside it.
- Motion blur no longer smears moving entities the camera follows: each entity's own motion since
  the previous shown frame is taken out of the blur on the pixels it drew (interpolated mode).

## 1.0.0-beta.1

First beta: all planned features are in.

- Moving entities in generated frames: mobs, players, boats and minecarts now move with their own
  motion between real frames instead of only the camera's (they used to jump to the next real frame's
  position, a stutter). Root motion of the 32 nearest entities, from their bounding boxes, so it works
  the same with model mods (EMF/ETF, Fresh Animations).
- Temporal upscaling (Upscaler: Temporal): the world renders with a sub-pixel jitter that changes
  every frame, and a full-resolution history accumulates the samples (reprojected with depth, clipped
  to the current frame's colours so changes don't ghost). Cleaner edges than the spatial upscalers,
  and it anti-aliases (FXAA/SMAA are skipped), also at 100% render scale. The terrain sampler gets a
  matching mip bias. Shaders off only for now (edge-adaptive with a pack). The Quality preset uses it.

- An unreadable config file is no longer lost: a copy (vframegen.properties.broken-<time>) is kept
  before settings are first saved over it; if the copy can't be made, that save is skipped.

- First-launch setup: on a fresh install, the first seconds in a world are measured, and a preset
  and target frame rate (the display's refresh rate) are picked and announced in a toast. Existing
  configs are left alone; set firstRunPending=true in the config to run it again.

- Presets (General, on the Sodium page too): Low-end, Balanced and Quality set frame generation,
  render scale, upscaling and anti-aliasing together; changing any of them by hand shows Custom.

- Dynamic render scale (Upscaling, off by default): lowers the render scale (down to 50%) when real
  frames are too slow for the target frame rate, and raises it again when there is room, in 5% steps
  (at most 15% at a time, at most every two seconds). It shares the target frame rate with adaptive
  frame generation, aiming for half of it in real frames while frame generation is on; the render
  scale slider is greyed out while it is on.

## 0.1.0-alpha.9

- Blocks seen through water no longer shake in generated frames (with or without shaders): they were moved by the
  water surface's depth, too far, and snapped back at each real frame. Generated frames now use the
  depth from before water and other translucents are drawn (with Iris, the pack's depthtex1 copy).
- Sodium integration: a VFrameGen page in Sodium's video settings with the main options (frame generation, upscaling, anti-aliasing, motion blur), and a button to the full settings screen.
- Anti-aliasing (Quality, off by default): FXAA or SMAA (the reference SMAA by Jorge Jimenez et al., MIT) on the world, before the GUI, so the HUD stays sharp
  and generated frames are built from the smoothed image. Works with or without frame generation.
- With render scale and shaders off, generated frames used the low-resolution image from before the
  upscaler, so they were softer than real frames: fine textures such as water flickered between
  sharp and soft (very visible with the edge-adaptive upscaler). They now use the upscaled image,
  and the low-resolution one only where the held item was.

## 0.1.0-alpha.8

- No more oval of moving world in a still frame with shaders off: vanilla's vignette (drawn with the
  GUI) was taken for GUI and kept unwarped. With frame generation on it is now drawn on every shown
  frame, under the GUI.

## 0.1.0-alpha.7

- The F3 crosshair (axis gizmo) no longer trails while turning: with frame generation on it is drawn
  on every shown frame, real and generated, for that frame's camera rotation.
- Motion blur (Quality, off by default): camera motion blur on every frame shown, real and
  generated, along that frame's own motion, so its length is right at any multiplier. GUI and the
  held item stay sharp. A toast warns when the shader pack's own motion blur is on (it ghosts).
- With render scale below 1.0, the log no longer fills with "Couldn't preload shader vframegen:…"
  errors during startup: the upscaler now waits until the game has loaded mod shaders.
- Tested with Sodium 0.9.3 and with a shader pack's depth of field (Complementary): no issues.

## 0.1.0-alpha.6

- VSync is turned off while frame generation is on: it made generated frames stutter heavily
  (seen on a tester's Windows PC). Turning it back on in any settings screen (vanilla, Sodium and
  others) shows a prompt after leaving that screen, to keep it on or turn it off.
- Tested on Windows: GTX 1060 3 GB, i7-7700, 8 GB RAM (vanilla renderer, Vulkan).

## 0.1.0-alpha.5

- The swapchain image reserve grows for a generated frame's acquire only past 3 ms (was 1 ms), so
  ordinary 1–2 ms waits no longer make it grow and shrink every few seconds. A real frame's wait
  still counts from 1 ms, while generated frames are queued.

## 0.1.0-alpha.4

- Generated frames no longer hold real frames back: when the estimated number of free swapchain
  images runs out, the rest of a pair's generated frames are skipped instead of waited for. The
  estimate counts queued presents plus a reserve for images the display may still hold, which it
  learns from acquire waits over 1 ms. While it learns (and once after the reserve is given back),
  a frame can still wait briefly. With a large modpack at a high
  adaptive multiplier this doubled the real frame rate (10–16 → 24–35 fps). The swapchain gets
  two pairs' worth of images where the driver allows it.
- Shader packs: blocks right next to the camera are no longer taken for the held item (only
  things nearer than 0.2 blocks are), so they warp instead of jumping between real frames.
- F8 debug captures also save images when the game renders in half float (RGBA16F).

## 0.1.0-alpha.3

- Adaptive frame generation: a toggle and a target frame rate (up to 250 fps). Frames per real
  frame (1 to 6, fractional on average, like 3.3x) follow the real frame rate to reach the target,
  and real frames are capped at it. F3 shows the current multiplier.
- New upscaler option for render scale: Edge-adaptive (FSR 1 style EASU + RCAS), next to the
  existing Bicubic.
- Settings: the multiplier is greyed out while adaptive is on, and the target while it is off.
  Display refresh rate starts at the monitor's detected rate, rounded up (179.96 Hz reads 180),
  and the auto cap uses that rounded rate.

## 0.1.0-alpha.2

- Much higher real frame rate at 3x and above with the present thread: the swapchain now has
  enough images for a real frame and all its generated frames (4x: about 30 → 44 real fps).
- Changing the multiplier in the settings recreates the swapchain.
- Fixed a frozen picture after the swapchain had to be recreated (for example after a failed
  frame generation), while the game kept running.
- Reprojection: no false matches from behind the camera after large turns, steadier depth edges,
  no copies of the held item at the screen edge, and a gap-free held-item mask.
- Auto frame cap rounds down and never exceeds refresh ÷ multiplier.
- Settings: an unreadable file is no longer overwritten, saves are atomic, invalid numbers fall
  back to defaults, and the refresh-rate slider goes to 500 Hz.
- No longer loads on Minecraft 26.4 snapshots.
- Reflex AntiLag works with the present thread and is recommended for lower input lag.

## 0.1.0-alpha.1

First pre-release.

- Interpolated frame generation, 2x to 6x, plus a low-latency (extrapolating) mode.
- Works on the Vulkan renderer and OpenGL, through Minecraft's own renderer abstraction.
- Vulkan present thread: each frame is shown at its exact time, without a frame cap.
- Auto frame cap at display refresh ÷ multiplier, with a manual refresh override.
- Iris shader packs, Sodium and Distant Horizons supported; the held item and GUI are not warped.
- View bobbing interpolated correctly.
- Render scale (50–100%) with bicubic upscaling and contrast-adaptive sharpening; GUI stays sharp.
- Controlify bindings for the toggle and the debug capture.
- Mod Menu / Cloth Config settings, including a Debug category (all off by default).
