# Native Wayland mode

Nuvio Desktop on Linux runs through XWayland today: the window is an AWT
`SwingWindow`, the player is the X11 bridge (`native/linux/player_bridge.cpp`)
embedding mpv by window id, with the controls page drawn by WebKitGTK and
copied into mpv. This mode runs the same application natively on Wayland,
as an option next to it.

Status and progress are tracked at the end of this file.

## Requirements

- Selectable: XWayland stays the default; Wayland is opted into.
- The same app: `App()`, the same player controller and the same HTML
  controls page as every other desktop OS. No Wayland-only UI.
- Merges from upstream without conflicts: new files in their own package,
  and a handful of clearly marked hook lines in upstream files.
- For everyone: any compositor with the standard protocols, any Vulkan GPU,
  mpv configured with the other desktop bridges' options, and the user's own
  mpv.conf on top, as Linux users expect of an mpv-based player. Nothing
  tailored to one machine, no debug scaffolding in the product.
- libmpv with the Vulkan render API of mpv-player/mpv#18952.

## Architecture

```
 xdg_toplevel (GLFW)        the app: Compose scene, Skia Ganesh on Vulkan
   └─ wl_subsurface above    the player's host: black, then the video
        └─ wl_subsurface above   the player controls page (WPE WebKit, dmabuf)
```

### One Vulkan device, owned by the host

The window exists for the whole run; upstream creates an mpv instance per
playback and disposes it after. So the host creates the device at startup
and every mpv imports it (`MPV_RENDER_PARAM_VULKAN_IMPORT_PARAMS`). The
device is created with `mpv_vulkan_required_features()`, the dmabuf
extensions for the controls page, and, when the GPU has a video decode
family, every queue of it (mpv's extra queues), the video decode extensions
and their features, as mpv sets up its own devices. Freeing a render context
then never touches the device, so playback starts and stops cleanly.

Measured against mpv creating its own device per playback (`INIT_PARAMS`,
4K HEVC, RTX 3070): rendering costs the same, but the own device adds about
0.7 s before each first frame, 0.25 s to each teardown and 50 MiB.

`hwdec=vulkan` on an imported device also needs libplacebo after 7.387:
before haasn/libplacebo@81629ff0 it reports no extensions for an imported
device, so FFmpeg turns the decoder down and mpv decodes in software.
`hwdec=auto` picks nvdec or vaapi, which work either way.

Queues: the host submits on its own queue where the graphics family has
two; mpv gets the first. Every queue operation of anyone goes through the
lock callbacks given to mpv, and only queue operations: never a fence wait
or an image acquire.

### The window and the scene

GLFW (LWJGL) owns the toplevel: xdg-shell, decorations (libdecor), input,
text input, cursors, clipboard and output scale come with it. The Compose
scene is driven directly (`CanvasLayersComposeScene`) on the AWT event
thread, so `Dispatchers.Main` and everything in the app that relies on it
are unchanged. Skia renders into Vulkan images on the shared device, and the
window presents the newest one.

The app's desktop code assumes AWT in places: keyboard shortcuts are AWT
`KeyEventDispatcher`s, foreground tracking watches `KeyboardFocusManager`'s
active window. The host keeps that working through AWT's public focus API
(`KeyboardFocusManager.setCurrentKeyboardFocusManager`) instead of changing
those files: key events reach the registered dispatchers, and the active
window follows the Wayland window's focus.

### The player

The desktop player is `NativePlayerController` over the `NativePlayerBridge`
JNI contract, which each desktop OS implements natively. The Wayland mode is
another implementation of that contract, so the controller, its features and
the controls page are reused as they are. The bridge's native library is a
thin JNI shim into Kotlin (`wayland/player`), because the player shares the
host's Vulkan device, queue locks and surfaces.

- The player's host: what upstream's AWT `NativePlayerHost` is, a surface
  above the window over the player's area, opaque black from the slot's
  first placement (a 1x1 shm buffer stretched by its viewport), covering what
  the app draws there as the heavyweight AWT host does. The video renders
  into it and gives it back black.
- mpv: render API, Vulkan, imported device, rendering into the host surface,
  so only the video ever leaves sRGB: HDR video is
  described to the compositor with `wp_color_management_v1`, decided as
  standalone mpv decides it for its window (`target-colorspace-hint`, its
  mode, and the user's `target-prim`/`target-trc`/`target-peak`, re-decided
  when a profile changes them).
- mpv.conf: the user's (`$MPV_HOME`, `$XDG_CONFIG_HOME/mpv`, `~/.mpv`) is
  loaded over the app's defaults with `mpv_load_config_file`, profiles
  included. Then the embedding's needs are set again (`vo=libmpv`, input and
  on-screen controls are the app's, no resume or watch-later of mpv's own),
  and the playback's own (start, pause, headers, the decoder setting when not
  the default).
- Controls: the controls page in WPE WebKit (headless WPEPlatform), whose
  dmabuf frames are imported into Vulkan and presented on a subsurface above
  the window. Input over the controls goes to the page.

## Lessons kept from the earlier host

Not its code; these are facts about the platform it established.

- Skia Ganesh wraps a VkImage only with COLOR_ATTACHMENT, TRANSFER_SRC and
  TRANSFER_DST usage.
- Render targets mpv writes must be shared (CONCURRENT) with all of its
  queue families; a GPU-side wait orders one queue only, so the consumer's
  "done reading" is retired on the CPU before mpv writes again.
- mpv's render-done signal is a timeline semaphore: a failed render may or
  may not signal, and a timeline value makes that harmless.
- Never `vkDeviceWaitIdle` on a shared device; idle your own queue.
- The instance needs VK_KHR_get_surface_capabilities2 and
  VK_KHR/EXT_surface_maintenance1 for mpv's swapchain needs, and
  VK_EXT_swapchain_colorspace for the pass-through video swapchain.
- `config=no` (libmpv's default) leaves mpv no cache directory, which turns
  the shader cache off; give it one (here, in the app's cache).
- An HDR decision must wait for `video-params` to be readable: across a
  decoder reinit the observed values are ahead of the core.
- WebKit chooses a dmabuf modifier from what it is offered: offer only the
  ones Vulkan can import and blit.
- WebKit's frames need explicit sync: NVIDIA orders no dma-buf access
  implicitly, so the display asks for it (`use_explicit_sync`) and each blit
  waits on the frame's rendering fence. Without it the controls flicker.
- WebKit frees and reallocates its buffers on a resize, and a new buffer can
  get a freed one's address: an import is reused only for the same dma-buf
  (inode) and layout, or an old frame stays on screen at its old size. And
  the host holds a reference on every buffer it was handed until it releases
  it: releasing one WebKit already freed crashes in wpe_view_buffer_released.
- Parity means reproducing upstream's platform pieces exactly, not designing
  alternatives: a see-through hole over video below the window made the
  window vanish before the video came, where upstream has a black host
  above. Audited piece by piece (window, host, bridge, page) on 2026-12-25:
  fullscreen follows the compositor (the window filling a monitor), the hand
  cursor over clickables (upstream's ClickableHandCursor rules), the page
  warm-up adopted by the next player, thumb buttons seek, upstream's WebKit
  settings and no context menu.
- Fullscreen is requested once the window is on screen (its first frame):
  asked for before GLFW (with libdecor) has mapped it, the window may never
  map, or map without going fullscreen.
- Subsurface positions and sizes are logical, player areas are in pixels: a
  scale change places every player again, even when its pixels stay the same
  (fullscreen), or the video and controls keep the old logical size.
- LWJGL's GLFW (3.5) speaks text-input-v3 itself (GLFW_IME, the preedit
  callback, finished text as characters): no protocol code of our own, and
  no second text-input object competing for the seat.
- One thread waiting on its own Wayland queue must return as soon as queued
  events are dispatched; polling after that sleeps through the wait with
  the event in hand (it held every UI frame up to 250 ms).
- Never render the scene on the present thread.
- On a cold JVM the first frames of a new screen are slow; the startup
  splash freezing for ~1.4s is upstream behaviour (measured), not the host.

## Running

    ./gradlew :composeApp:run -Pnuvio.display=wayland -Pnuvio.libmpv=/path/to/libmpv.so.2

`nuvio.display` (or `NUVIO_DISPLAY`) is `x11` (default) or `wayland`; it only
takes effect inside a Wayland session. libmpv must have the Vulkan render API
of mpv-player/mpv#18952; point `nuvio.libmpv` (or `NUVIO_LIBMPV`) at one if
the system's does not. `nuvio.vulkan.device` (or `NUVIO_VULKAN_DEVICE`) picks
a GPU by name; otherwise a discrete one is preferred.

Runtime: libwayland-client, a Vulkan driver, libmpv with #18952, and for the
player controls WPE WebKit 2.44+ (`wpewebkit`). Without WPE the player has
video and no controls. Building the controls needs its development files
(`pkg-config wpe-webkit-2.0`).

## Files

Everything is new except four hook lines (marked by the `wayland` package
name in them):

- `composeApp/build.gradle.kts`: applies `wayland.gradle.kts`.
- `Main.kt`: hands over to `runWaylandApplication()` before `application {}`.
- `NativePlayerBridge.kt`: loads `libplayer_bridge_wayland.so` in this mode.
- `PlayerEngine.desktop.kt`: the controller's host view, and the slot in
  place of `SwingPanel`.

New:

- `composeApp/wayland.gradle.kts`: LWJGL, the two native libraries. The
  bridge's JNI entry points are generated from `NativePlayerBridge`'s compiled
  externals, each forwarded to `WaylandPlayerBridge`; the build fails if one
  has no counterpart there.
- `native/linux-wayland/wpe_controls.c`: the WPEPlatform display, toplevel and
  view, and the controls page on WebKit's thread.
- `wayland/`: the host. `WaylandApplication` (startup, the window's events,
  teardown), `gpu/` (the device, images, dma-buf import), `window/` (GLFW),
  `render/` (the window's presenter), `scene/` (the Compose scene),
  `input/` (keys, the AWT focus stand-in), `wl/` (libwayland: subsurfaces,
  frame callbacks, colour management), `mpv/` (libmpv), `player/` (the bridge,
  the player, its video and its controls).

## Progress

Verified from logs with the Vulkan validation layers on. Nothing here has
been checked by eye or by hand yet.

- [x] Mode switch, build wiring, this document
- [x] Window, Vulkan device, Compose scene running `App()`: first frame ~2 s
      after launch
- [x] Player: mpv rendering into the player's host surface. 1080p SDR (nvdec): 0 drops;
      4K HDR10 HEVC (nvdec, p010, zero-copy): 60/60 fps, 0 drops after the
      first second
- [x] Controls page on its subsurface: loads, frames shown, page protocol and
      messages as on macOS, input routed to it
- [x] HDR: the source as it is, described with color-management-v1 on a
      10-bit pass-through swapchain; SDR untouched
- [x] Teardown: clean on window close and on SIGINT/SIGTERM (under 0.5 s),
      players disposed before the device, WebKit released on its thread
- [x] Validation layers: no messages in any run
- [x] mpv.conf with profiles; HDR from the user's target options (4K HDR10
      under a profile with `target-prim=display-p3`, `target-peak=300`:
      described as such, 60 fps looped, 0 drops)
- [x] First hand tests (2026-12-25): browsing, playback with the controls,
      hover, fullscreen toggles, leaving the player; the issues they found
      are fixed (see the lessons above), each reproduced and re-checked here
      with the validation layers on
- [x] Scrolling in the page (by hand); fractional scales 1.25 and 1.6,
      including switching while playing in fullscreen; starting in fullscreen
      (traced: placements and sizes as expected)
- [x] Text input methods (IME): a focused text field's input session turns
      GLFW's IME on (text-input-v3); composition shows in the field, the
      candidate window sits at the caret (fcitx5 with Mozc, by hand)
- [x] Fallback: when the mode cannot start (no Vulkan GPU, GLFW without
      Wayland), it says why and the app runs through XWayland as by default
- [x] Packaging: both libraries and LWJGL's natives ship in the desktop jar and
      so in every package format (checked in the built app image); the user
      enables the mode with `NUVIO_DISPLAY=wayland` and, without a libmpv that
      has #18952 on the system, points `NUVIO_LIBMPV` at one

Matching upstream's Linux build as it is: no picture-in-picture and no close
to tray (upstream offers both only on other systems), and file dialogs go
through AWT (XWayland).

## Possible follow-ups

Not built; scoped so they can be picked up later.

- **Picture-in-picture.** Upstream's PiP is Windows/macOS only: its
  `DesktopPlayerPictureInPicture` builds an always-on-top AWT dialog and has
  the native bridge reparent the video into it. In this mode, without
  changing upstream files: a second GLFW toplevel (borderless, resizable,
  kept to the video's aspect ratio, titled "Picture-in-Picture" so existing
  compositor float/pin rules match it), the video and controls outputs moved
  into it and back (mpv's render context and the WebKit page stay, only
  their subsurfaces and swapchains are rebuilt), the controls state given
  `pipLabel` and `isInPip`, the page's `pip` message taken, and
  `toggleFullscreen` exiting PiP as upstream does. Upstream's controller
  keeps its part: `NativePlayerController.setPictureInPictureActive` (its
  resize mode). Wayland lets no client place itself or stay on top; that is
  the compositor's (rules). About 450-550 lines.
- **Close to tray.** Upstream offers it on Windows only (AWT's tray, which
  most Linux trays do not show). A StatusNotifierItem over D-Bus (dbus-java
  is already a dependency) with Open/Quit, the window hidden on close; the
  setting appears only if `DesktopTraySettings.isSupported` allows it (an
  upstream hook line).
- **File dialogs.** Upstream's two `FileDialog`s (external player, subtitle
  font) open through XWayland on a stock JDK, whose AWT has only the X11
  toolkit: not attached to the window, possibly soft at fractional scales.
  Options: the XDG desktop portal's file chooser (native, attached; needs
  hooks at the two call sites), or a Wakefield JDK's Wayland AWT toolkit
  (`-Dawt.toolkit.name=WLToolkit`), untested alongside this mode.

## To check by hand

1. Browse: clicks, hover, scrolling (wheel and touchpad, both directions,
   horizontal rows), text fields, copy and paste.
2. Keys: arrows/Tab navigation, Esc back, F11 fullscreen.
3. Window: maximize, fullscreen and back, resize, close; reopening keeps
   size, maximized and fullscreen state.
4. Play a stream: the controls show over the video, hide after a while with
   the pointer, come back on movement; play/pause, seek, volume, tracks,
   subtitles, fullscreen from the controls, Esc to leave.
5. Scrolling inside the controls (lists) goes the right way.
6. HDR: an HDR stream looks right (not washed out or dim); an SDR stream after
   it looks normal.
7. A fractional scale (1.25, 1.5): sharp UI and video, clicks land where aimed.
