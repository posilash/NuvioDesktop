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
// Vulkan device, so its implementation lives on the JVM side with it. Each of
// NativePlayerBridge's externals forwards to the static method of the same
// name and descriptor on WaylandPlayerBridge; the C is generated from the
// compiled classes, so it follows upstream's contract by itself.
val waylandBridgeSource = layout.buildDirectory.file("generated/wayland/player_bridge.c")
val waylandBridgeOutput = layout.buildDirectory.file("native/linux/libplayer_bridge_wayland.so")
val waylandBridgeJavaHome = providers.systemProperty("java.home").get()
val waylandClasses = layout.buildDirectory.dir("classes/kotlin/desktop/main")

val generateLinuxWaylandPlayerBridge = tasks.register("generateLinuxWaylandPlayerBridge") {
    enabled = waylandIsLinuxHost
    dependsOn("compileKotlinDesktop")
    val contract = waylandClasses.map { it.file("com/nuvio/app/features/player/desktop/NativePlayerBridge.class") }
    val implementation = waylandClasses.map { it.file("com/nuvio/app/wayland/player/WaylandPlayerBridge.class") }
    val javap = "$waylandBridgeJavaHome/bin/javap"
    val target = waylandBridgeSource.get().asFile
    inputs.files(contract, implementation)
    outputs.file(target)
    doLast {
        // (name, descriptor) of the methods javap lists with the given modifier.
        fun methods(classFile: File, modifier: String): List<Pair<String, String>> {
            val process = ProcessBuilder(javap, "-s", "-p", classFile.absolutePath).redirectErrorStream(true).start()
            val out = process.inputStream.bufferedReader().readText().lines()
            check(process.waitFor() == 0) { "javap failed on $classFile: ${out.joinToString("\n")}" }
            return out.indices.filter { " $modifier " in out[it] && "(" in out[it] }.map { i ->
                out[i].substringBefore('(').substringAfterLast(' ') to out[i + 1].trim().removePrefix("descriptor: ")
            }
        }
        val natives = methods(contract.get().asFile, "native")
        val statics = methods(implementation.get().asFile, "static").toSet()
        val missing = natives.filter { it !in statics }
        check(missing.isEmpty()) {
            "WaylandPlayerBridge lacks static methods for NativePlayerBridge's externals: " +
                missing.joinToString { (n, d) -> "$n$d" }
        }

        // One JNI type per descriptor element.
        fun split(descriptor: String): List<String> {
            val types = mutableListOf<String>()
            var i = 0
            while (i < descriptor.length) {
                val start = i
                while (descriptor[i] == '[') i++
                if (descriptor[i] == 'L') i = descriptor.indexOf(';', i)
                types += descriptor.substring(start, ++i)
            }
            return types
        }
        val primitives = mapOf(
            "Z" to "boolean", "B" to "byte", "C" to "char", "S" to "short",
            "I" to "int", "J" to "long", "F" to "float", "D" to "double",
        )
        fun cType(t: String) = when {
            t == "V" -> "void"
            t in primitives -> "j" + primitives.getValue(t)
            t == "Ljava/lang/String;" -> "jstring"
            t.length == 2 && t[0] == '[' && t.substring(1) in primitives -> "j" + primitives.getValue(t.substring(1)) + "Array"
            t[0] == '[' -> "jobjectArray"
            else -> "jobject"
        }
        fun mangle(s: String) = buildString {
            for (c in s) append(
                when (c) {
                    '/' -> "_"; '_' -> "_1"; ';' -> "_2"; '[' -> "_3"
                    else -> if (c.isLetterOrDigit() && c.code < 128) "$c" else "_0%04x".format(c.code)
                }
            )
        }

        val overloaded = natives.groupingBy { it.first }.eachCount().filterValues { it > 1 }.keys
        val functions = natives.joinToString("\n") { (name, descriptor) ->
            val args = split(descriptor.substring(1, descriptor.indexOf(')')))
            val ret = descriptor.substringAfter(')')
            val retType = cType(ret)
            val symbol = "Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_" + mangle(name) +
                if (name in overloaded) "__" + mangle(descriptor.substring(1, descriptor.indexOf(')'))) else ""
            val params = args.mapIndexed { i, t -> ", ${cType(t)} a$i" }.joinToString("")
            val callArgs = args.indices.joinToString("") { ", a$it" }
            val call = when {
                ret == "V" -> "Void"
                ret in primitives -> primitives.getValue(ret).replaceFirstChar(Char::uppercase)
                else -> "Object"
            }
            val cast = if (call == "Object") "($retType)" else ""
            val fallback = when (retType) {
                "void" -> ""; "jboolean" -> " JNI_FALSE"; in primitives.values.map { "j$it" } -> " 0"; else -> " NULL"
            }
            val invoke = "(*env)->CallStatic${call}Method(env, cls, mid$callArgs)"
            """
            |JNIEXPORT $retType JNICALL $symbol(JNIEnv *env, jobject self$params)
            |{
            |    static jmethodID cache;
            |    (void)self;
            |    jclass cls = bridge_class(env);
            |    jmethodID mid = cls ? bridge_method(env, cls, &cache, "$name", "$descriptor") : NULL;
            |    if (!mid)
            |        return$fallback;
            |    ${if (retType == "void") "$invoke;" else "return $cast$invoke;"}
            |}
            |""".trimMargin()
        }
        val header = """
            |/* Generated by wayland.gradle.kts from NativePlayerBridge's externals. */
            |#include <jni.h>
            |
            |#define BRIDGE "com/nuvio/app/wayland/player/WaylandPlayerBridge"
            |
            |static jclass bridge_class(JNIEnv *env)
            |{
            |    static jclass cls;
            |    if (!cls) {
            |        jclass local = (*env)->FindClass(env, BRIDGE);
            |        if (!local)
            |            return NULL;
            |        cls = (*env)->NewGlobalRef(env, local);
            |        (*env)->DeleteLocalRef(env, local);
            |    }
            |    return cls;
            |}
            |
            |static jmethodID bridge_method(JNIEnv *env, jclass cls, jmethodID *cache, const char *name, const char *sig)
            |{
            |    if (!*cache)
            |        *cache = (*env)->GetStaticMethodID(env, cls, name, sig);
            |    return *cache;
            |}
            |""".trimMargin()
        target.parentFile.mkdirs()
        target.writeText("$header\n$functions")
    }
}

val buildLinuxWaylandPlayerBridge = tasks.register<Exec>("buildLinuxWaylandPlayerBridge") {
    enabled = waylandIsLinuxHost
    dependsOn(generateLinuxWaylandPlayerBridge)
    val src = waylandBridgeSource.get().asFile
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
