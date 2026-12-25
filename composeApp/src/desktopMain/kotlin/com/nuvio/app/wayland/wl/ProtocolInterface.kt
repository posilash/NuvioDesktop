package com.nuvio.app.wayland.wl

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT

/**
 * A wl_interface for a protocol libwayland-client does not ship (staging and
 * extension protocols), laid out as wayland-scanner generates it:
 *
 *   struct wl_message { const char *name, *signature; const struct wl_interface **types; };
 *   struct wl_interface { const char *name; int version;
 *                         int method_count; const struct wl_message *methods;
 *                         int event_count; const struct wl_message *events; };
 *
 * A message's types hold one entry per argument: the interface of an object
 * or new_id argument, NULL otherwise.
 */
internal class ProtocolInterface(val name: String, val version: Int) {
    class Message(val name: String, val signature: String, val types: List<() -> MemorySegment?>)

    val segment: MemorySegment = Arena.global().allocate(40)
    private var defined = false

    fun define(methods: List<Message>, events: List<Message>): ProtocolInterface {
        check(!defined)
        defined = true
        val a = Arena.global()
        fun messages(list: List<Message>): MemorySegment {
            if (list.isEmpty()) return MemorySegment.NULL
            val array = a.allocate(24L * list.size)
            list.forEachIndexed { i, m ->
                val types = a.allocate(ADDRESS, maxOf(1, m.types.size).toLong())
                m.types.forEachIndexed { t, type -> types.setAtIndex(ADDRESS, t.toLong(), type() ?: MemorySegment.NULL) }
                array.set(ADDRESS, i * 24L, a.allocateFrom(m.name))
                array.set(ADDRESS, i * 24L + 8, a.allocateFrom(m.signature))
                array.set(ADDRESS, i * 24L + 16, types)
            }
            return array
        }
        segment.set(ADDRESS, 0, a.allocateFrom(name))
        segment.set(JAVA_INT, 8, version)
        segment.set(JAVA_INT, 12, methods.size)
        segment.set(ADDRESS, 16, messages(methods))
        segment.set(JAVA_INT, 24, events.size)
        segment.set(ADDRESS, 32, messages(events))
        return this
    }

    companion object {
        private val none: () -> MemorySegment? = { null }
        fun of(iface: ProtocolInterface): () -> MemorySegment? = { iface.segment }
        fun core(name: String): () -> MemorySegment? = { WaylandClient.iface(name) }
        fun untyped(count: Int) = List(count) { none }

        // viewporter (stable): crop and scale a surface's buffer.
        val viewport = ProtocolInterface("wp_viewport", 1)
        val viewporter = ProtocolInterface("wp_viewporter", 1)

        // color-management-v1 (staging), version 1: describing a surface's colours.
        val imageDescription = ProtocolInterface("wp_image_description_v1", 1)
        val imageDescriptionCreatorParams = ProtocolInterface("wp_image_description_creator_params_v1", 1)
        val colorManagementSurface = ProtocolInterface("wp_color_management_surface_v1", 1)
        val colorManager = ProtocolInterface("wp_color_manager_v1", 1)

        init {
            viewport.define(
                methods = listOf(
                    Message("destroy", "", emptyList()),
                    Message("set_source", "ffff", untyped(4)),
                    Message("set_destination", "ii", untyped(2)),
                ),
                events = emptyList(),
            )
            viewporter.define(
                methods = listOf(
                    Message("destroy", "", emptyList()),
                    Message("get_viewport", "no", listOf(of(viewport), core("wl_surface"))),
                ),
                events = emptyList(),
            )
            imageDescription.define(
                methods = listOf(
                    Message("destroy", "", emptyList()),
                    Message("get_information", "n", untyped(1)),
                ),
                events = listOf(
                    Message("failed", "us", untyped(2)),
                    Message("ready", "u", untyped(1)),
                ),
            )
            imageDescriptionCreatorParams.define(
                methods = listOf(
                    Message("create", "n", listOf(of(imageDescription))),
                    Message("set_tf_named", "u", untyped(1)),
                    Message("set_tf_power", "u", untyped(1)),
                    Message("set_primaries_named", "u", untyped(1)),
                    Message("set_primaries", "iiiiiiii", untyped(8)),
                    Message("set_luminances", "uuu", untyped(3)),
                    Message("set_mastering_display_primaries", "iiiiiiii", untyped(8)),
                    Message("set_mastering_luminance", "uu", untyped(2)),
                    Message("set_max_cll", "u", untyped(1)),
                    Message("set_max_fall", "u", untyped(1)),
                ),
                events = emptyList(),
            )
            colorManagementSurface.define(
                methods = listOf(
                    Message("destroy", "", emptyList()),
                    Message("set_image_description", "ou", listOf(of(imageDescription), none)),
                    Message("unset_image_description", "", emptyList()),
                ),
                events = emptyList(),
            )
            colorManager.define(
                methods = listOf(
                    Message("destroy", "", emptyList()),
                    Message("get_output", "no", untyped(2)),
                    Message("get_surface", "no", listOf(of(colorManagementSurface), core("wl_surface"))),
                    Message("get_surface_feedback", "no", untyped(2)),
                    Message("create_icc_creator", "n", untyped(1)),
                    Message("create_parametric_creator", "n", listOf(of(imageDescriptionCreatorParams))),
                    Message("create_windows_scrgb", "n", listOf(of(imageDescription))),
                ),
                events = listOf(
                    Message("supported_intent", "u", untyped(1)),
                    Message("supported_feature", "u", untyped(1)),
                    Message("supported_tf_named", "u", untyped(1)),
                    Message("supported_primaries_named", "u", untyped(1)),
                    Message("done", "", emptyList()),
                ),
            )
        }
    }
}
