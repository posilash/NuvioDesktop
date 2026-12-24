# Wayland host (AWT-free Compose)

Runs Compose natively on Wayland, without AWT.

## Why this exists

Compose Desktop renders into an AWT Canvas and Skiko takes that canvas's native
surface through JAWT. **No JDK implements JAWT for AWT's Wayland toolkit** —
not upstream Wakefield, and not JetBrains Runtime, whose `libawt_wlawt.so`
exports zero JAWT symbols against `libawt_xawt.so`'s six. So Compose cannot
start under `-Dawt.toolkit.name=WLToolkit`; it dies in `SkiaLayer.addNotify()`
with `Can't lock DrawingSurface`, and the app silently runs on XWayland instead.

IntelliJ runs on Wayland because Swing draws through Java2D, which never calls
JAWT. That does not carry over to Compose.

Skiko's X11 dependency, however, is in its *AWT windowing layer*, not in its
Skia binding. So driving `ComposeScene` ourselves, against a GLFW window and
Skia's Vulkan (Graphite) backend on a device we create, avoids AWT entirely.

## Run

    ./gradlew :waylandHost:run -Pnuvio.wayland.libmpv=/path/to/fork/libmpv.so.2

renders `com.nuvio.app.App()`. Other properties: `media` (a file to load at
start), `hwdec`, `mpvExtra` (`k=v;k=v` set on mpv), `videoLog`, `displayFps`,
`vkFormat` and `exitAfterMs`, each as `-Pnuvio.wayland.<name>=`.

## Layout

One VkDevice is shared by everything (`VkPresenter`):

  - **Video**: mpv renders through the fork's `vulkan` render API
    (`VideoPipelineVk`) on its own thread, into images on the shared device,
    with zero-copy nvdec. The frames go to their own `wl_subsurface` below the
    window (`VideoSubsurface`), the only surface that ever goes HDR; the
    window is sRGB with a transparent hole over the video.
  - **UI**: Compose rasterizes on the `nuvio-ui` thread (`UiPipeline`) into
    Graphite buffers; the presenting thread draws only the newest one.
  - **Player controls**: WPE WebKit renders the upstream web overlay on the GPU
    and its dmabuf is imported as a VkImage (`ChromeLayer`).

libmpv is bound with FFM (java.lang.foreign), so it needs no native build.
mpv_create() returns NULL unless LC_NUMERIC is "C"; the JVM sets a locale from
the environment, so setlocale() is called first.

### Threading

GLFW requires the real main thread for event polling, so the main thread only
polls and forwards input, and the EDT presents. Compose's lifecycle insists on
running on `Dispatchers.Main`, so the UI thread is installed as
`Dispatchers.Main` (`NuvioMainDispatcher`) and as Skiko's `MainUIDispatcher`
(a hook in the local Skiko build): Compose posts RectList maintenance there,
and run on the EDT it races the scene.

This is AWT the event loop, not AWT the window system. There is no Canvas and
no JAWT, so nothing drags the process back onto X11.

### Input

`Input.kt` routes GLFW callbacks into the scene: pointer move/press/release,
scroll, enter/exit, keys and text. Two wrinkles worth knowing:

  - Compose's desktop `Key` values are defined in terms of AWT virtual-key
    constants, so GLFW key codes need translating. Only the constants are used;
    no AWT event is constructed.
  - Pointer positions arrive in window coordinates but the scene works in
    framebuffer pixels, which differ under fractional scaling.

GLFW is asked for `GLFW_PLATFORM_WAYLAND` explicitly, so falling back to
XWayland would be a visible failure rather than a silent one.
