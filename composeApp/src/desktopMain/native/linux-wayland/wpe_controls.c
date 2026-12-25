/*
 * The player controls page for the native Wayland mode (see WAYLAND.md).
 *
 * The page is the same controls.html every desktop bridge shows. It runs in
 * WPE WebKit on a small WPEPlatform implementation of our own: a display, a
 * toplevel and a view whose only job is to hand each rendered frame (a
 * dma-buf) to the host, which presents it on a subsurface above the window,
 * and to take the host's input. WPEPlatform's documented way to embed WebKit.
 *
 * WebKit and these objects live on one thread running a GLib main loop; the
 * public functions below may be called from any thread and are dispatched to
 * it.
 */
#define _GNU_SOURCE
#include <glib.h>
#include <glib-object.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <wpe/webkit.h>
#include <wpe/wpe-platform.h>

/* -- Callbacks into the host ------------------------------------------------ */

typedef void (*NuvioBufferCallback)(void *ctx, void *buffer, int fd, uint32_t fourcc, uint64_t modifier,
                                    uint32_t offset, uint32_t stride, int width, int height, int fence);
typedef void (*NuvioMessageCallback)(void *ctx, const char *type, double value);
typedef void (*NuvioCursorCallback)(void *ctx, const char *name);
typedef void (*NuvioLoadedCallback)(void *ctx, int ok);
typedef void (*NuvioBuffersCallback)(void *ctx, void **buffers, int count);

typedef struct {
    NuvioBufferCallback buffer;
    NuvioBuffersCallback buffers;
    NuvioMessageCallback message;
    NuvioCursorCallback cursor;
    NuvioLoadedCallback loaded;
    void *ctx;
} NuvioCallbacks;

/* -- The display ------------------------------------------------------------ */

typedef struct {
    WPEDisplay parent;
    WPEDRMDevice *device;
    WPEBufferFormats *formats;
    WPEKeymap *keymap;
} NuvioDisplay;
typedef struct { WPEDisplayClass parent; } NuvioDisplayClass;

typedef struct {
    WPEToplevel parent;
} NuvioToplevel;
typedef struct { WPEToplevelClass parent; } NuvioToplevelClass;

typedef struct {
    WPEView parent;
    NuvioCallbacks callbacks;
} NuvioView;
typedef struct { WPEViewClass parent; } NuvioViewClass;

static GType nuvio_display_get_type(void);
static GType nuvio_toplevel_get_type(void);
static GType nuvio_view_get_type(void);

G_DEFINE_TYPE(NuvioDisplay, nuvio_display, WPE_TYPE_DISPLAY)
G_DEFINE_TYPE(NuvioToplevel, nuvio_toplevel, WPE_TYPE_TOPLEVEL)
G_DEFINE_TYPE(NuvioView, nuvio_view, WPE_TYPE_VIEW)

static gboolean display_connect(WPEDisplay *display, GError **error)
{
    (void)display;
    (void)error;
    return TRUE;
}

static WPEView *display_create_view(WPEDisplay *display)
{
    return g_object_new(nuvio_view_get_type(), "display", display, NULL);
}

static WPEDRMDevice *display_get_drm_device(WPEDisplay *display)
{
    return ((NuvioDisplay *)display)->device;
}

static WPEBufferFormats *display_get_preferred_buffer_formats(WPEDisplay *display)
{
    NuvioDisplay *self = (NuvioDisplay *)display;
    return self->formats ? g_object_ref(self->formats) : NULL;
}

static WPEKeymap *display_get_keymap(WPEDisplay *display)
{
    return ((NuvioDisplay *)display)->keymap;
}

/* Each frame comes with a fence for its rendering: not every driver orders
 * dma-buf access implicitly (NVIDIA does not), and the host waits on it. */
static gboolean display_use_explicit_sync(WPEDisplay *display)
{
    (void)display;
    return TRUE;
}

static void nuvio_display_finalize(GObject *object)
{
    NuvioDisplay *self = (NuvioDisplay *)object;
    g_clear_pointer(&self->device, wpe_drm_device_unref);
    g_clear_object(&self->formats);
    g_clear_object(&self->keymap);
    G_OBJECT_CLASS(nuvio_display_parent_class)->finalize(object);
}

static void nuvio_display_class_init(NuvioDisplayClass *klass)
{
    WPEDisplayClass *display = WPE_DISPLAY_CLASS(klass);
    display->connect = display_connect;
    display->create_view = display_create_view;
    display->get_drm_device = display_get_drm_device;
    display->get_preferred_buffer_formats = display_get_preferred_buffer_formats;
    display->get_keymap = display_get_keymap;
    display->use_explicit_sync = display_use_explicit_sync;
    G_OBJECT_CLASS(klass)->finalize = nuvio_display_finalize;
}

static void nuvio_display_init(NuvioDisplay *self)
{
    self->keymap = wpe_keymap_xkb_new();
}

static void nuvio_toplevel_class_init(NuvioToplevelClass *klass)
{
    (void)klass;
}

static void nuvio_toplevel_init(NuvioToplevel *self)
{
    (void)self;
}

/* -- The view: frames out ----------------------------------------------------- */

static gboolean view_render_buffer(WPEView *view, WPEBuffer *buffer, const WPERectangle *damage, guint n_damage, GError **error)
{
    (void)damage;
    (void)n_damage;
    (void)error;
    NuvioView *self = (NuvioView *)view;
    /* WebKit logs error->message on FALSE without checking it, and the host
     * shows the previous frame on a failed import anyway: always TRUE. */
    if (!WPE_IS_BUFFER_DMA_BUF(buffer) || !self->callbacks.buffer) {
        wpe_view_buffer_rendered(view, buffer);
        wpe_view_buffer_released(view, buffer);
        return TRUE;
    }
    WPEBufferDMABuf *dmabuf = WPE_BUFFER_DMA_BUF(buffer);
    /* The host holds the buffer until it releases it: WebKit frees its
     * buffers on a resize, and a freed buffer's address is reused. */
    g_object_ref(buffer);
    self->callbacks.buffer(self->callbacks.ctx, buffer,
                           wpe_buffer_dma_buf_get_fd(dmabuf, 0),
                           wpe_buffer_dma_buf_get_format(dmabuf),
                           wpe_buffer_dma_buf_get_modifier(dmabuf),
                           wpe_buffer_dma_buf_get_offset(dmabuf, 0),
                           wpe_buffer_dma_buf_get_stride(dmabuf, 0),
                           wpe_buffer_get_width(buffer),
                           wpe_buffer_get_height(buffer),
                           /* Signalled when WebKit's GPU work on it is done; ours from here. */
                           wpe_buffer_take_rendering_fence(buffer));
    return TRUE;
}

/* WebKit replaced its set of buffers (a resize): imports of the others can go. */
static void view_buffers_changed(WPEView *view, WPEBuffer **buffers, guint count)
{
    NuvioView *self = (NuvioView *)view;
    if (self->callbacks.buffers)
        self->callbacks.buffers(self->callbacks.ctx, (void **)buffers, (int)count);
}

static void view_set_cursor_from_name(WPEView *view, const char *name)
{
    NuvioView *self = (NuvioView *)view;
    if (self->callbacks.cursor)
        self->callbacks.cursor(self->callbacks.ctx, name);
}

static gboolean view_can_be_mapped(WPEView *view)
{
    (void)view;
    return TRUE;
}

static void nuvio_view_class_init(NuvioViewClass *klass)
{
    WPEViewClass *view = WPE_VIEW_CLASS(klass);
    view->buffers_changed = view_buffers_changed;
    view->render_buffer = view_render_buffer;
    view->set_cursor_from_name = view_set_cursor_from_name;
    view->can_be_mapped = view_can_be_mapped;
}

static void nuvio_view_init(NuvioView *self)
{
    (void)self;
}

/* -- The WebKit thread ---------------------------------------------------------- */

static GMainContext *wpe_context;
static NuvioDisplay *wpe_display;
/* Our own, rather than WebKit's process-wide defaults: those are released by
 * static destructors at exit, on whichever thread exits, which WebKit aborts
 * on. These are released on this thread by nuvio_wpe_shutdown(). */
static WebKitWebContext *web_context;
static WebKitNetworkSession *network_session;
static GMutex init_lock;
static GCond init_cond;
static gboolean init_done;

static gpointer wpe_thread(gpointer data)
{
    (void)data;
    g_main_context_push_thread_default(wpe_context);
    g_mutex_lock(&init_lock);
    init_done = TRUE;
    g_cond_broadcast(&init_cond);
    g_mutex_unlock(&init_lock);
    GMainLoop *loop = g_main_loop_new(wpe_context, FALSE);
    g_main_loop_run(loop);
    return NULL;
}

/* Runs [fn] on the WebKit thread and waits for it. */
typedef struct {
    GSourceFunc fn;
    gpointer data;
    gboolean done;
} SyncCall;

static GMutex sync_lock;
static GCond sync_cond;

static gboolean sync_trampoline(gpointer data)
{
    SyncCall *call = data;
    call->fn(call->data);
    g_mutex_lock(&sync_lock);
    call->done = TRUE;
    g_cond_broadcast(&sync_cond);
    g_mutex_unlock(&sync_lock);
    return G_SOURCE_REMOVE;
}

static void run_sync(GSourceFunc fn, gpointer data)
{
    if (g_main_context_is_owner(wpe_context)) {
        fn(data);
        return;
    }
    SyncCall call = { fn, data, FALSE };
    g_main_context_invoke(wpe_context, sync_trampoline, &call);
    g_mutex_lock(&sync_lock);
    while (!call.done)
        g_cond_wait(&sync_cond, &sync_lock);
    g_mutex_unlock(&sync_lock);
}

typedef struct {
    const char *primary_node;
    const char *render_node;
    const uint32_t *fourccs;
    const uint64_t *modifiers;
    int count;
    int result;
} InitArgs;

static gboolean do_init(gpointer data)
{
    InitArgs *args = data;
    NuvioDisplay *display = g_object_new(nuvio_display_get_type(), NULL);
    display->device = wpe_drm_device_new(args->primary_node, args->render_node);
    WPEBufferFormatsBuilder *builder = wpe_buffer_formats_builder_new(display->device);
    wpe_buffer_formats_builder_append_group(builder, display->device, WPE_BUFFER_FORMAT_USAGE_RENDERING);
    for (int i = 0; i < args->count; i++)
        wpe_buffer_formats_builder_append_format(builder, args->fourccs[i], args->modifiers[i]);
    display->formats = wpe_buffer_formats_builder_end(builder);
    GError *error = NULL;
    if (!wpe_display_connect(WPE_DISPLAY(display), &error)) {
        g_warning("WPE display: %s", error ? error->message : "connect failed");
        g_clear_error(&error);
        g_object_unref(display);
        args->result = -1;
        return G_SOURCE_REMOVE;
    }
    wpe_display = display;
    web_context = webkit_web_context_new();
    network_session = webkit_network_session_new_ephemeral();
    args->result = 0;
    return G_SOURCE_REMOVE;
}

static gboolean do_shutdown(gpointer data)
{
    (void)data;
    g_clear_object(&network_session);
    g_clear_object(&web_context);
    g_clear_object(&wpe_display);
    return G_SOURCE_REMOVE;
}

/* Releases WebKit's objects on its thread; call after the last page is freed. */
void nuvio_wpe_shutdown(void)
{
    if (wpe_context)
        run_sync(do_shutdown, NULL);
}

/*
 * Starts the WebKit thread with a display on the GPU of [primary_node] and [render_node],
 * offering WebKit the [count] format/modifier pairs the host can import.
 * Returns 0 on success. Call once.
 */
int nuvio_wpe_init(const char *primary_node, const char *render_node, const uint32_t *fourccs, const uint64_t *modifiers, int count)
{
    /* WebKit 2.54 can deadlock its main thread on the compositor when the
     * memory pressure monitor fires (LayerTreeHost::releaseMemory); the page
     * is small and short-lived, so do without it. */
    setenv("WEBKIT_DISABLE_MEMORY_PRESSURE_MONITOR", "1", 0);
    wpe_context = g_main_context_new();
    g_thread_new("nuvio-wpe", wpe_thread, NULL);
    g_mutex_lock(&init_lock);
    while (!init_done)
        g_cond_wait(&init_cond, &init_lock);
    g_mutex_unlock(&init_lock);
    InitArgs args = { primary_node, render_node, fourccs, modifiers, count, -1 };
    run_sync(do_init, &args);
    return args.result;
}

/* -- A controls page -------------------------------------------------------------- */

typedef struct {
    WebKitWebView *web_view;
    WPEView *view;
    WPEToplevel *toplevel;
    NuvioCallbacks callbacks;
    guint pressed;
    gboolean failed;
} NuvioControls;

static void on_message(WebKitUserContentManager *manager, JSCValue *message, gpointer data)
{
    (void)manager;
    NuvioControls *controls = data;
    if (!jsc_value_is_object(message) || !controls->callbacks.message)
        return;
    JSCValue *type = jsc_value_object_get_property(message, "type");
    JSCValue *value = jsc_value_object_get_property(message, "value");
    char *name = type && !jsc_value_is_undefined(type) ? jsc_value_to_string(type) : NULL;
    double number = value && jsc_value_is_number(value) ? jsc_value_to_double(value) : 0.0;
    if (name)
        controls->callbacks.message(controls->callbacks.ctx, name, number);
    g_free(name);
    g_clear_object(&type);
    g_clear_object(&value);
}

/* No WebKit menu on right-click: the other platforms' player pages show none. */
static gboolean on_context_menu(WebKitWebView *web_view, WebKitContextMenu *menu, WebKitHitTestResult *hit, gpointer data)
{
    (void)web_view;
    (void)menu;
    (void)hit;
    (void)data;
    return TRUE;
}

static void on_web_process_terminated(WebKitWebView *web_view, WebKitWebProcessTerminationReason reason, gpointer data)
{
    (void)web_view;
    (void)data;
    g_warning("controls page: web process terminated (%s)",
              reason == WEBKIT_WEB_PROCESS_CRASHED ? "crashed" :
              reason == WEBKIT_WEB_PROCESS_EXCEEDED_MEMORY_LIMIT ? "memory limit" : "terminated by API");
}

/* No error page in its place: the host goes on without controls. */
static gboolean on_load_failed(WebKitWebView *web_view, WebKitLoadEvent event, const char *uri, GError *error, gpointer data)
{
    (void)web_view;
    (void)event;
    NuvioControls *controls = data;
    g_warning("controls page: %s failed to load: %s", uri, error ? error->message : "unknown error");
    controls->failed = TRUE;
    if (controls->callbacks.loaded)
        controls->callbacks.loaded(controls->callbacks.ctx, 0);
    return TRUE;
}

static void on_load_changed(WebKitWebView *web_view, WebKitLoadEvent event, gpointer data)
{
    (void)web_view;
    NuvioControls *controls = data;
    if (event == WEBKIT_LOAD_FINISHED && !controls->failed && controls->callbacks.loaded)
        controls->callbacks.loaded(controls->callbacks.ctx, 1);
}

typedef struct {
    const char *url;
    const char *script;
    NuvioCallbacks callbacks;
    NuvioControls *result;
} NewArgs;

static gboolean do_new(gpointer data)
{
    NewArgs *args = data;
    NuvioControls *controls = g_new0(NuvioControls, 1);
    controls->callbacks = args->callbacks;

    WebKitUserContentManager *content = webkit_user_content_manager_new();
    webkit_user_content_manager_register_script_message_handler(content, "player", NULL);
    g_signal_connect(content, "script-message-received::player", G_CALLBACK(on_message), controls);
    /* What the browser around a page would otherwise provide (its tooltips). */
    if (args->script) {
        WebKitUserScript *script = webkit_user_script_new(args->script, WEBKIT_USER_CONTENT_INJECT_TOP_FRAME,
                                                          WEBKIT_USER_SCRIPT_INJECT_AT_DOCUMENT_END, NULL, NULL);
        webkit_user_content_manager_add_script(content, script);
        webkit_user_script_unref(script);
    }

    /* As upstream's Linux bridge sets up its controls page. */
    WebKitSettings *settings = webkit_settings_new();
    webkit_settings_set_enable_developer_extras(settings, TRUE);
    webkit_settings_set_enable_write_console_messages_to_stdout(settings, TRUE);
    webkit_settings_set_javascript_can_access_clipboard(settings, TRUE);
    webkit_settings_set_allow_file_access_from_file_urls(settings, TRUE);
    webkit_settings_set_allow_universal_access_from_file_urls(settings, TRUE);
    controls->web_view = g_object_new(WEBKIT_TYPE_WEB_VIEW,
                                      "display", wpe_display,
                                      "web-context", web_context,
                                      "network-session", network_session,
                                      "user-content-manager", content,
                                      "settings", settings,
                                      NULL);
    g_object_unref(content);
    g_object_unref(settings);
    WebKitColor transparent = { 0, 0, 0, 0 };
    webkit_web_view_set_background_color(controls->web_view, &transparent);

    controls->view = webkit_web_view_get_wpe_view(controls->web_view);
    ((NuvioView *)controls->view)->callbacks = args->callbacks;
    controls->toplevel = g_object_new(nuvio_toplevel_get_type(), "display", wpe_display, "max-views", 1, NULL);
    wpe_view_set_toplevel(controls->view, controls->toplevel);
    wpe_view_map(controls->view);

    g_signal_connect(controls->web_view, "load-changed", G_CALLBACK(on_load_changed), controls);
    g_signal_connect(controls->web_view, "load-failed", G_CALLBACK(on_load_failed), controls);
    g_signal_connect(controls->web_view, "web-process-terminated", G_CALLBACK(on_web_process_terminated), controls);
    g_signal_connect(controls->web_view, "context-menu", G_CALLBACK(on_context_menu), NULL);
    webkit_web_view_load_uri(controls->web_view, args->url);
    args->result = controls;
    return G_SOURCE_REMOVE;
}

/* `script` (may be NULL) is run in the page once it has loaded. */
void *nuvio_controls_new(const char *url, const char *script, NuvioBufferCallback buffer, NuvioBuffersCallback buffers,
                         NuvioMessageCallback message, NuvioCursorCallback cursor, NuvioLoadedCallback loaded, void *ctx)
{
    if (!wpe_display)
        return NULL;
    NewArgs args = { url, script, { buffer, buffers, message, cursor, loaded, ctx }, NULL };
    run_sync(do_new, &args);
    return args.result;
}

typedef struct {
    NuvioControls *controls;
    int width;
    int height;
    double scale;
} ResizeArgs;

static gboolean do_resize(gpointer data)
{
    ResizeArgs *args = data;
    wpe_toplevel_scale_changed(args->controls->toplevel, args->scale);
    wpe_toplevel_resized(args->controls->toplevel, args->width, args->height);
    wpe_view_resized(args->controls->view, args->width, args->height);
    g_free(args);
    return G_SOURCE_REMOVE;
}

/* Logical size and scale of the area the page covers. */
void nuvio_controls_resize(void *handle, int width, int height, double scale)
{
    ResizeArgs *args = g_new(ResizeArgs, 1);
    *args = (ResizeArgs){ handle, width, height, scale };
    g_main_context_invoke(wpe_context, do_resize, args);
}

typedef struct {
    NuvioControls *controls;
    char *script;
} EvalArgs;

static gboolean do_eval(gpointer data)
{
    EvalArgs *args = data;
    webkit_web_view_evaluate_javascript(args->controls->web_view, args->script, -1, NULL, NULL, NULL, NULL, NULL);
    g_free(args->script);
    g_free(args);
    return G_SOURCE_REMOVE;
}

void nuvio_controls_evaluate(void *handle, const char *script)
{
    EvalArgs *args = g_new(EvalArgs, 1);
    *args = (EvalArgs){ handle, g_strdup(script) };
    g_main_context_invoke(wpe_context, do_eval, args);
}

/* -- Input in ----------------------------------------------------------------------- */

enum { NUVIO_POINTER_MOVE, NUVIO_POINTER_DOWN, NUVIO_POINTER_UP, NUVIO_POINTER_ENTER, NUVIO_POINTER_LEAVE };

typedef struct {
    NuvioControls *controls;
    int kind;
    double x, y, dx, dy;
    guint button;
    guint keycode, keyval;
    WPEModifiers modifiers;
    guint32 time;
    gboolean down;
} InputArgs;

static WPEModifiers with_buttons(NuvioControls *controls, WPEModifiers modifiers)
{
    return modifiers | (WPEModifiers)(controls->pressed << 8);
}

static gboolean do_pointer(gpointer data)
{
    InputArgs *a = data;
    NuvioControls *c = a->controls;
    WPEEvent *event = NULL;
    switch (a->kind) {
    case NUVIO_POINTER_DOWN:
        c->pressed |= 1u << (a->button - 1);
        event = wpe_event_pointer_button_new(WPE_EVENT_POINTER_DOWN, c->view, WPE_INPUT_SOURCE_MOUSE, a->time,
                                             with_buttons(c, a->modifiers), a->button, a->x, a->y,
                                             wpe_view_compute_press_count(c->view, a->x, a->y, a->button, a->time));
        break;
    case NUVIO_POINTER_UP:
        c->pressed &= ~(1u << (a->button - 1));
        event = wpe_event_pointer_button_new(WPE_EVENT_POINTER_UP, c->view, WPE_INPUT_SOURCE_MOUSE, a->time,
                                             with_buttons(c, a->modifiers), a->button, a->x, a->y, 0);
        break;
    case NUVIO_POINTER_ENTER:
    case NUVIO_POINTER_LEAVE:
        event = wpe_event_pointer_move_new(a->kind == NUVIO_POINTER_ENTER ? WPE_EVENT_POINTER_ENTER : WPE_EVENT_POINTER_LEAVE,
                                           c->view, WPE_INPUT_SOURCE_MOUSE, a->time, with_buttons(c, a->modifiers),
                                           a->x, a->y, 0, 0);
        break;
    default:
        event = wpe_event_pointer_move_new(WPE_EVENT_POINTER_MOVE, c->view, WPE_INPUT_SOURCE_MOUSE, a->time,
                                           with_buttons(c, a->modifiers), a->x, a->y, a->dx, a->dy);
        break;
    }
    wpe_view_event(c->view, event);
    wpe_event_unref(event);
    g_free(a);
    return G_SOURCE_REMOVE;
}

/* Pointer input in logical coordinates of the page; [button] is 1 left, 2 middle, 3 right. */
void nuvio_controls_pointer(void *handle, int kind, double x, double y, double dx, double dy, int button, int modifiers, uint32_t time)
{
    InputArgs *args = g_new0(InputArgs, 1);
    *args = (InputArgs){ .controls = handle, .kind = kind, .x = x, .y = y, .dx = dx, .dy = dy,
                         .button = (guint)button, .modifiers = (WPEModifiers)modifiers, .time = time };
    g_main_context_invoke(wpe_context, do_pointer, args);
}

static gboolean do_scroll(gpointer data)
{
    InputArgs *a = data;
    WPEEvent *event = wpe_event_scroll_new(a->controls->view, WPE_INPUT_SOURCE_MOUSE, a->time,
                                           with_buttons(a->controls, a->modifiers), a->dx, a->dy, FALSE, FALSE, a->x, a->y);
    wpe_view_event(a->controls->view, event);
    wpe_event_unref(event);
    g_free(a);
    return G_SOURCE_REMOVE;
}

/* A scroll of [dx], [dy] wheel notches at ([x], [y]). */
void nuvio_controls_scroll(void *handle, double x, double y, double dx, double dy, int modifiers, uint32_t time)
{
    InputArgs *args = g_new0(InputArgs, 1);
    *args = (InputArgs){ .controls = handle, .x = x, .y = y, .dx = dx, .dy = dy,
                         .modifiers = (WPEModifiers)modifiers, .time = time };
    g_main_context_invoke(wpe_context, do_scroll, args);
}

static gboolean do_key(gpointer data)
{
    InputArgs *a = data;
    WPEEvent *event = wpe_event_keyboard_new(a->down ? WPE_EVENT_KEYBOARD_KEY_DOWN : WPE_EVENT_KEYBOARD_KEY_UP,
                                             a->controls->view, WPE_INPUT_SOURCE_KEYBOARD, a->time,
                                             a->modifiers, a->keycode, a->keyval);
    wpe_view_event(a->controls->view, event);
    wpe_event_unref(event);
    g_free(a);
    return G_SOURCE_REMOVE;
}

/* A key: [keycode] is the XKB keycode, [keyval] the keysym the layout produces. */
void nuvio_controls_key(void *handle, int down, int keycode, int keyval, int modifiers, uint32_t time)
{
    InputArgs *args = g_new0(InputArgs, 1);
    *args = (InputArgs){ .controls = handle, .down = down != 0, .keycode = (guint)keycode, .keyval = (guint)keyval,
                         .modifiers = (WPEModifiers)modifiers, .time = time };
    g_main_context_invoke(wpe_context, do_key, args);
}

typedef struct {
    NuvioControls *controls;
    gboolean focused;
} FocusArgs;

static gboolean do_focus(gpointer data)
{
    FocusArgs *a = data;
    if (a->focused)
        wpe_view_focus_in(a->controls->view);
    else
        wpe_view_focus_out(a->controls->view);
    g_free(a);
    return G_SOURCE_REMOVE;
}

void nuvio_controls_focus(void *handle, int focused)
{
    FocusArgs *args = g_new(FocusArgs, 1);
    *args = (FocusArgs){ handle, focused != 0 };
    g_main_context_invoke(wpe_context, do_focus, args);
}

/* -- Frame lifecycle ------------------------------------------------------------------ */

typedef struct {
    NuvioControls *controls;
    WPEBuffer *buffer;
    gboolean released;
} BufferArgs;

static gboolean do_buffer(gpointer data)
{
    BufferArgs *a = data;
    if (a->released) {
        wpe_view_buffer_released(a->controls->view, a->buffer);
        g_object_unref(a->buffer);
    } else
        wpe_view_buffer_rendered(a->controls->view, a->buffer);
    g_free(a);
    return G_SOURCE_REMOVE;
}

/* The frame is on screen: WebKit may render the next one. */
void nuvio_controls_buffer_rendered(void *handle, void *buffer)
{
    BufferArgs *args = g_new(BufferArgs, 1);
    *args = (BufferArgs){ handle, buffer, FALSE };
    g_main_context_invoke(wpe_context, do_buffer, args);
}

/* The host no longer reads the buffer: WebKit may render into it again. */
void nuvio_controls_buffer_released(void *handle, void *buffer)
{
    BufferArgs *args = g_new(BufferArgs, 1);
    *args = (BufferArgs){ handle, buffer, TRUE };
    g_main_context_invoke(wpe_context, do_buffer, args);
}

static gboolean do_free(gpointer data)
{
    NuvioControls *controls = data;
    ((NuvioView *)controls->view)->callbacks = (NuvioCallbacks){ 0 };
    controls->callbacks = (NuvioCallbacks){ 0 };
    g_signal_handlers_disconnect_by_data(controls->web_view, controls);
    WebKitUserContentManager *content = webkit_web_view_get_user_content_manager(controls->web_view);
    g_signal_handlers_disconnect_by_data(content, controls);
    webkit_web_view_try_close(controls->web_view);
    g_object_unref(controls->web_view);
    g_object_unref(controls->toplevel);
    g_free(controls);
    return G_SOURCE_REMOVE;
}

/* Closes the page; no callback arrives after this returns. */
void nuvio_controls_free(void *handle)
{
    run_sync(do_free, handle);
}
