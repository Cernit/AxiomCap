package dev.axiomcap

internal data class OpenSourceProject(
    val section: String,
    val name: String,
    val purpose: String,
    val authors: String,
    val site: String,
    val license: String,
    val notice: String,
    val modules: List<String>,
    val version: String,
) {
    fun matches(query: String) = listOf(section, name, purpose, authors, site, license, version)
        .any { it.contains(query, ignoreCase = true) } || modules.any { it.contains(query, ignoreCase = true) }
}

// Keep the attribution and purpose here. Versions come from the runtime inventory
// or, for vendored projects, the original notice filename.
internal fun openSourceProjects(notices: List<String>, modules: List<String>) = buildList {
    val files = notices.associateBy { it.removeSuffix(".txt").substringBefore('@') }
    val remaining = modules.toMutableList()
    fun project(
        section: String, name: String, purpose: String, authors: String, site: String,
        license: String = "Apache-2.0", file: String = "Apache-2.0", prefix: String = "", version: String = "",
    ) {
        // Match specific families (Material 3, Compose, Activity) before the rest of AndroidX.
        val included = if (prefix.isEmpty()) emptyList() else remaining.filter { it.startsWith(prefix) }
        if (prefix.isNotEmpty() && included.isEmpty()) return
        remaining.removeAll(included)
        val notice = files[file] ?: "$file.txt"
        val resolved = included.map { it.substringAfterLast(':') }.distinct().singleOrNull()
            ?: notice.substringAfter('@', version).removeSuffix(".txt")
        add(OpenSourceProject(section, name, purpose, authors, site, license, notice, included, resolved))
    }
    fun githubModule(
        section: String, name: String, purpose: String, authors: String, repository: String,
        license: String, file: String = repository.substringAfterLast('/'),
    ) {
        val site = "github.com/$repository"
        project(section, name, purpose, authors, site, license, file, "$site:")
    }

    val ui = uiText(R.string.interface_and_design)
    val android = "Android Open Source Project"
    val androidx = "github.com/androidx/androidx"
    project(ui, "Lucide", uiText(R.string.interface_icons_some_derived_from_feather), "Lucide Icons and Contributors · Cole Bemis",
        "lucide.dev", "ISC · MIT", "Lucide")
    project(ui, "JetBrains Mono", uiText(R.string.monospaced_font_for_code_and_exchanges),
        uiText(R.string.type_design_philipp_nurullin_konstantin_bulenkov),
        "github.com/JetBrains/JetBrainsMono", "OFL-1.1", "JetBrainsMono", version = "2.304")
    project(ui, "COUI", uiText(R.string.buttons_menus_dialogs_and_other_controls), "suqi8 · compose-coui-ui contributors",
        "github.com/suqi8/coui", prefix = "io.github.suqi8.coui.kmp:")
    project(ui, "MaterialKolor", uiText(R.string.theme_palette_utilities), "Jordon de Hoog · Google",
        "github.com/jordond/materialkolor", "MIT · Apache-2.0", "MaterialKolor", prefix = "com.materialkolor:")
    project(ui, "Material 3", uiText(R.string.buttons_menus_dialogs_and_other_controls), android,
        "$androidx/tree/androidx-main/compose/material3", prefix = "androidx.compose.material3:")
    project(ui, "Jetpack Compose", uiText(R.string.layout_rendering_and_interaction), android,
        "$androidx/tree/androidx-main/compose", prefix = "androidx.compose.")
    project(ui, "AndroidX Activity", uiText(R.string.app_windows_and_back_navigation), android,
        "$androidx/tree/androidx-main/activity", prefix = "androidx.activity:")

    val network = uiText(R.string.networking_and_protocols)
    project(network, "gVisor", uiText(R.string.user_space_tcp_ip_stack_for), "The gVisor Authors",
        "github.com/google/gvisor", "Apache-2.0 · MIT · BSD-3-Clause", "gVisor", "gvisor.dev/gvisor:")
    githubModule(network, "quic-go", uiText(R.string.quic_and_http_support), "The quic-go authors & Google, Inc.",
        "quic-go/quic-go", "MIT")
    githubModule(network, "qpack", uiText(R.string.http_header_compression_and_decompression), "Marten Seemann", "quic-go/qpack", "MIT")
    githubModule(network, "Gorilla WebSocket", uiText(R.string.websocket_messaging), "The Gorilla WebSocket Authors",
        "gorilla/websocket", "BSD-2-Clause")
    githubModule(network, "uTLS", uiText(R.string.client_tls_handshake_profile_mirroring), "The Go Authors · Refraction Networking",
        "refraction-networking/utls", "BSD-3-Clause")

    val data = uiText(R.string.data_parsing_and_scripting)
    githubModule(data, "Brotli", uiText(R.string.brotli_body_decompression), "The Brotli Authors · Andy Balholm",
        "andybalholm/brotli", "MIT")
    githubModule(data, "klauspost/compress", uiText(R.string.zstandard_body_decompression),
        "Klaus Post · The Go Authors · The Snappy-Go Authors · The filepathx Authors",
        "klauspost/compress", "BSD-3-Clause · Apache-2.0 · MIT")
    project(data, "Protobuf for Go", uiText(R.string.protocol_buffers_parsing_and_display), "The Go Authors",
        "github.com/protocolbuffers/protobuf-go", "BSD-3-Clause", "protobuf", "google.golang.org/protobuf:")
    githubModule(data, "Protocompile", uiText(R.string.compilation_of_imported_proto_definitions), "Buf Technologies, Inc.",
        "bufbuild/protocompile", "Apache-2.0")
    project(data, "QuickJS-NG", uiText(R.string.javascript_and_plugin_execution),
        "Fabrice Bellard · Charlie Gordon · Ben Noordhuis · Saúl Ibarra Corretgé",
        "github.com/quickjs-ng/quickjs", "MIT", "quickjs-ng")
    githubModule(data, "quickjs-go", uiText(R.string.go_engine_and_javascript_runtime_bridge),
        "Brian Wang · Kenta Iwasaki · Fabrice Bellard · Charlie Gordon",
        "buke/quickjs-go", "MIT")

    val desktop = uiText(R.string.desktop_client)
    githubModule(desktop, "MCP Go SDK", uiText(R.string.mcp_tools_for_ai_clients), uiText(R.string.model_context_protocol_contributors),
        "modelcontextprotocol/go-sdk", "Apache-2.0 · MIT", "mcp-go-sdk")
    githubModule(desktop, "JSON Schema Go", uiText(R.string.mcp_tool_parameter_definitions), "JSON Schema Go Project Authors",
        "google/jsonschema-go", "MIT")
    githubModule(desktop, "flock", uiText(R.string.concurrent_access_to_desktop_pairing_files), "The Gofrs · Tim Heckman",
        "gofrs/flock", "BSD-3-Clause")
    githubModule(desktop, "zeroconf", uiText(R.string.paired_device_discovery_on_lan), "Stefan Smarzly · Oleksandr Lobunets",
        "libp2p/zeroconf/v2", "MIT", "zeroconf")
    githubModule(desktop, "DNS", uiText(R.string.lan_discovery_message_parsing), "The Go Authors · Miek Gieben",
        "miekg/dns", "BSD-3-Clause")
    githubModule(desktop, "Segment Encoding", uiText(R.string.json_input_and_output), "Segment.io, Inc.", "segmentio/encoding", "MIT")
    githubModule(desktop, "Segment ASM", uiText(R.string.optimized_byte_operations), "Segment", "segmentio/asm", "MIT")
    githubModule(desktop, "URI Template", uiText(R.string.uri_template_parsing), "Kohei YOSHIDA",
        "yosida95/uritemplate/v3", "BSD-3-Clause", "uritemplate")

    val go = uiText(R.string.go_runtime_and_libraries)
    project(go, "Go", uiText(R.string.core_engine_runtime_and_standard_library), "The Go Authors", "go.dev", "BSD-3-Clause", "Go", "Go:")
    fun goLibrary(name: String, purpose: String) {
        project(go, "golang.org/x/$name", purpose, "The Go Authors", "github.com/golang/$name",
            "BSD-3-Clause", "golang-x-$name", "golang.org/x/$name:")
    }
    goLibrary("net", uiText(R.string.http_dns_and_network_addresses))
    goLibrary("text", uiText(R.string.character_encodings_and_unicode_text))
    goLibrary("sys", uiText(R.string.system_calls_and_platform_apis))
    goLibrary("crypto", uiText(R.string.cryptography_for_network_protocols))
    goLibrary("sync", uiText(R.string.concurrent_task_synchronization))
    goLibrary("oauth2", uiText(R.string.oauth_library_for_mcp_sdk))
    goLibrary("time", uiText(R.string.rate_limiting))
    goLibrary("exp", uiText(R.string.generic_type_constraints))
    githubModule(go, "Google B-tree", uiText(R.string.ordered_data_indexing), "Google Inc.", "google/btree", "Apache-2.0", "google-btree")

    val platform = uiText(R.string.android_and_kotlin_libraries)
    project(platform, "AndroidX", uiText(R.string.lifecycle_state_restoration_and_compatibility), android, androidx, prefix = "androidx.")
    project(platform, uiText(R.string.kotlin_standard_library), uiText(R.string.android_client_data_types_and_utilities), uiText(R.string.jetbrains_and_kotlin_contributors),
        "github.com/JetBrains/kotlin", prefix = "org.jetbrains.kotlin:kotlin-stdlib:")
    project(platform, "kotlinx.coroutines", uiText(R.string.async_tasks_and_coroutine_scheduling), uiText(R.string.jetbrains_and_kotlin_contributors),
        "github.com/Kotlin/kotlinx.coroutines", prefix = "org.jetbrains.kotlinx:kotlinx-coroutines-")
    project(platform, "kotlinx.serialization", uiText(R.string.serialization), uiText(R.string.jetbrains_and_kotlin_contributors),
        "github.com/Kotlin/kotlinx.serialization", prefix = "org.jetbrains.kotlinx:kotlinx-serialization-")
    project(platform, "Poko", uiText(R.string.kotlin_data_class_annotations), "Drew Hamilton",
        "github.com/drewhamilton/Poko", prefix = "dev.drewhamilton.poko:")
    project(platform, "JetBrains Annotations", uiText(R.string.java_and_kotlin_type_annotations), "JetBrains",
        "github.com/JetBrains/java-annotations", prefix = "org.jetbrains:annotations:")
    project(platform, "Guava ListenableFuture", uiText(R.string.async_result_notifications), uiText(R.string.google_and_guava_contributors),
        "github.com/google/guava", prefix = "com.google.guava:listenablefuture:")
    project(platform, "JSpecify", uiText(R.string.java_nullability_annotations), uiText(R.string.jspecify_contributors),
        "github.com/jspecify/jspecify", prefix = "org.jspecify:jspecify:")

    val native = uiText(R.string.native_components)
    project(native, "xDL", uiText(R.string.dynamic_library_loading_and_symbol_lookup), "HexHacking Team",
        "github.com/hexhacking/xDL", "MIT", "xDL")
    project(native, "Zygisk API", uiText(R.string.zygisk_module_api_headers), "John “topjohnwu” Wu",
        "github.com/topjohnwu/zygisk-module-sample", "0BSD", "zygisk-api")
    project(native, "LLVM libc++", uiText(R.string.c_standard_library_for_native_modules), uiText(R.string.llvm_project_contributors),
        "libcxx.llvm.org", "Apache-2.0 WITH LLVM-exception", "libc++")
    project(uiText(R.string.optional_tools), "eCapture", uiText(R.string.data_source_for_passive_ebpf_installed), uiText(R.string.gojue_and_ecapture_contributors),
        "github.com/gojue/ecapture")
}
