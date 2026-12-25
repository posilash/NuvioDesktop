// Native Wayland mode (see WAYLAND.md). Applied from build.gradle.kts.

val waylandIsLinuxHost = System.getProperty("os.name").contains("linux", ignoreCase = true)
val lwjglVersion = "3.3.6"

dependencies {
    // GLFW owns the toplevel; Vulkan is bound to the system loader at runtime.
    "desktopMainImplementation"("org.lwjgl:lwjgl:$lwjglVersion")
    "desktopMainImplementation"("org.lwjgl:lwjgl-glfw:$lwjglVersion")
    "desktopMainImplementation"("org.lwjgl:lwjgl-vulkan:$lwjglVersion")
    if (waylandIsLinuxHost) {
        "desktopMainRuntimeOnly"("org.lwjgl:lwjgl:$lwjglVersion:natives-linux")
        "desktopMainRuntimeOnly"("org.lwjgl:lwjgl-glfw:$lwjglVersion:natives-linux")
    }
}

// The bridge library is a JNI shim into Kotlin: the player shares the host's
// Vulkan device, so its implementation lives on the JVM side with it.
val waylandBridgeSource = layout.projectDirectory.file("src/desktopMain/native/linux-wayland/player_bridge.c")
val waylandBridgeOutput = layout.buildDirectory.file("native/linux/libplayer_bridge_wayland.so")
val waylandBridgeJavaHome = providers.systemProperty("java.home").get()

val buildLinuxWaylandPlayerBridge = tasks.register<Exec>("buildLinuxWaylandPlayerBridge") {
    enabled = waylandIsLinuxHost
    val src = waylandBridgeSource.asFile
    val out = waylandBridgeOutput.get().asFile
    val jni = "$waylandBridgeJavaHome/include"
    inputs.file(src)
    outputs.file(out)
    doFirst { out.parentFile.mkdirs() }
    commandLine(
        "cc", "-std=c11", "-shared", "-fPIC", "-O2", "-Wall", "-Werror",
        "-I$jni", "-I$jni/linux",
        src.absolutePath, "-o", out.absolutePath,
    )
}

// The controls page (WPE WebKit) is a library of its own, loaded when a
// player opens: without WPE installed, video still plays.
val waylandControlsSource = layout.projectDirectory.file("src/desktopMain/native/linux-wayland/wpe_controls.c")
val waylandControlsOutput = layout.buildDirectory.file("native/linux/libnuvio_wayland_controls.so")

val buildLinuxWaylandControls = tasks.register<Exec>("buildLinuxWaylandControls") {
    enabled = waylandIsLinuxHost
    val src = waylandControlsSource.asFile
    val out = waylandControlsOutput.get().asFile
    inputs.file(src)
    outputs.file(out)
    doFirst { out.parentFile.mkdirs() }
    commandLine(
        "bash", "-c",
        "if ! pkg-config --exists wpe-webkit-2.0; then " +
            "echo 'wpe-webkit-2.0 not found: the Wayland mode builds without player controls'; exit 0; fi; " +
            "cc -std=c11 -shared -fPIC -O2 -Wall -Werror $(pkg-config --cflags wpe-webkit-2.0) " +
            "'${src.absolutePath}' -o '${out.absolutePath}' $(pkg-config --libs wpe-webkit-2.0)",
    )
}

tasks.matching { it.name == "desktopJar" }.configureEach {
    if (waylandIsLinuxHost) {
        dependsOn(buildLinuxWaylandPlayerBridge, buildLinuxWaylandControls)
        (this as Jar).from(waylandBridgeOutput) { into("native/linux") }
        (this as Jar).from(waylandControlsOutput) { into("native/linux") }
    }
}

// -Pnuvio.display=wayland and -Pnuvio.libmpv=<path> for the run tasks.
tasks.withType<JavaExec>().configureEach {
    if (waylandIsLinuxHost) dependsOn(buildLinuxWaylandPlayerBridge, buildLinuxWaylandControls)
    providers.gradleProperty("nuvio.display").orNull?.let { systemProperty("nuvio.display", it) }
    providers.gradleProperty("nuvio.libmpv").orNull?.let { systemProperty("nuvio.libmpv", it) }
}
