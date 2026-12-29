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

    val ui = "界面与设计"
    val android = "Android Open Source Project"
    val androidx = "github.com/androidx/androidx"
    project(ui, "Lucide", "界面图标，部分源自 Feather", "Lucide Icons and Contributors · Cole Bemis",
        "lucide.dev", "ISC · MIT", "Lucide")
    project(ui, "JetBrains Mono", "代码和报文使用的等宽字体",
        "字体设计 · Philipp Nurullin、Konstantin Bulenkov",
        "github.com/JetBrains/JetBrainsMono", "OFL-1.1", "JetBrainsMono", version = "2.304")
    project(ui, "Material 3", "按钮、菜单和对话框等界面组件", android,
        "$androidx/tree/androidx-main/compose/material3", prefix = "androidx.compose.material3:")
    project(ui, "Jetpack Compose", "界面布局、绘制和交互", android,
        "$androidx/tree/androidx-main/compose", prefix = "androidx.compose.")
    project(ui, "AndroidX Activity", "应用窗口和返回导航", android,
        "$androidx/tree/androidx-main/activity", prefix = "androidx.activity:")

    val network = "网络与协议"
    project(network, "gVisor", "本地 VPN 使用的用户态 TCP/IP 协议栈", "The gVisor Authors",
        "github.com/google/gvisor", "Apache-2.0 · MIT · BSD-3-Clause", "gVisor", "gvisor.dev/gvisor:")
    githubModule(network, "quic-go", "QUIC 和 HTTP/3 协议支持", "The quic-go authors & Google, Inc.",
        "quic-go/quic-go", "MIT")
    githubModule(network, "qpack", "HTTP/3 头部压缩与解压", "Marten Seemann", "quic-go/qpack", "MIT")
    githubModule(network, "Gorilla WebSocket", "WebSocket 消息收发", "The Gorilla WebSocket Authors",
        "gorilla/websocket", "BSD-2-Clause")
    githubModule(network, "uTLS", "镜像客户端 TLS 握手特征", "The Go Authors · Refraction Networking",
        "refraction-networking/utls", "BSD-3-Clause")

    val data = "数据解析与脚本"
    githubModule(data, "Brotli", "解压 Brotli 编码的报文正文", "The Brotli Authors · Andy Balholm",
        "andybalholm/brotli", "MIT")
    githubModule(data, "klauspost/compress", "解压 Zstandard 编码的报文正文",
        "Klaus Post · The Go Authors · The Snappy-Go Authors · The filepathx Authors",
        "klauspost/compress", "BSD-3-Clause · Apache-2.0 · MIT")
    project(data, "Protobuf for Go", "解析和展示 Protocol Buffers 消息", "The Go Authors",
        "github.com/protocolbuffers/protobuf-go", "BSD-3-Clause", "protobuf", "google.golang.org/protobuf:")
    githubModule(data, "Protocompile", "编译导入的 .proto 类型定义", "Buf Technologies, Inc.",
        "bufbuild/protocompile", "Apache-2.0")
    project(data, "QuickJS-NG", "执行 JavaScript 脚本和插件",
        "Fabrice Bellard · Charlie Gordon · Ben Noordhuis · Saúl Ibarra Corretgé",
        "github.com/quickjs-ng/quickjs", "MIT", "quickjs-ng")
    githubModule(data, "quickjs-go", "连接 Go 引擎与 JavaScript 运行时",
        "Brian Wang · Kenta Iwasaki · Fabrice Bellard · Charlie Gordon",
        "buke/quickjs-go", "MIT")

    val desktop = "电脑连接程序"
    githubModule(desktop, "MCP Go SDK", "向 AI 客户端提供 MCP 工具", "Model Context Protocol 贡献者",
        "modelcontextprotocol/go-sdk", "Apache-2.0 · MIT", "mcp-go-sdk")
    githubModule(desktop, "JSON Schema Go", "描述 MCP 工具参数", "JSON Schema Go Project Authors",
        "google/jsonschema-go", "MIT")
    githubModule(desktop, "flock", "协调电脑端配对文件的并发访问", "The Gofrs · Tim Heckman",
        "gofrs/flock", "BSD-3-Clause")
    githubModule(desktop, "zeroconf", "查找局域网中已配对的手机", "Stefan Smarzly · Oleksandr Lobunets",
        "libp2p/zeroconf/v2", "MIT", "zeroconf")
    githubModule(desktop, "DNS", "解析局域网发现消息", "The Go Authors · Miek Gieben",
        "miekg/dns", "BSD-3-Clause")
    githubModule(desktop, "Segment Encoding", "读写 JSON 数据", "Segment.io, Inc.", "segmentio/encoding", "MIT")
    githubModule(desktop, "Segment ASM", "加速字节处理", "Segment", "segmentio/asm", "MIT")
    githubModule(desktop, "URI Template", "解析 URI 模板", "Kohei YOSHIDA",
        "yosida95/uritemplate/v3", "BSD-3-Clause", "uritemplate")

    val go = "Go 运行时与基础库"
    project(go, "Go", "核心引擎的运行时和标准库", "The Go Authors", "go.dev", "BSD-3-Clause", "Go", "Go:")
    fun goLibrary(name: String, purpose: String) {
        project(go, "golang.org/x/$name", purpose, "The Go Authors", "github.com/golang/$name",
            "BSD-3-Clause", "golang-x-$name", "golang.org/x/$name:")
    }
    goLibrary("net", "HTTP/2、DNS 和网络地址处理")
    goLibrary("text", "字符编码和 Unicode 文本处理")
    goLibrary("sys", "系统调用与平台接口")
    goLibrary("crypto", "网络协议使用的加密算法")
    goLibrary("sync", "并发任务同步")
    goLibrary("oauth2", "MCP SDK 使用的 OAuth 2.0 库")
    goLibrary("time", "速率限制")
    goLibrary("exp", "泛型类型约束")
    githubModule(go, "Google B-tree", "有序数据索引", "Google Inc.", "google/btree", "Apache-2.0", "google-btree")

    val platform = "Android 与 Kotlin 基础库"
    project(platform, "AndroidX", "生命周期、状态保存和系统兼容支持", android, androidx, prefix = "androidx.")
    project(platform, "Kotlin 标准库", "Android 客户端的基础数据类型和常用函数", "JetBrains 和 Kotlin 贡献者",
        "github.com/JetBrains/kotlin", prefix = "org.jetbrains.kotlin:kotlin-stdlib:")
    project(platform, "kotlinx.coroutines", "异步任务和协程调度", "JetBrains 和 Kotlin 贡献者",
        "github.com/Kotlin/kotlinx.coroutines", prefix = "org.jetbrains.kotlinx:kotlinx-coroutines-")
    project(platform, "kotlinx.serialization", "数据序列化支持", "JetBrains 和 Kotlin 贡献者",
        "github.com/Kotlin/kotlinx.serialization", prefix = "org.jetbrains.kotlinx:kotlinx-serialization-")
    project(platform, "JetBrains Annotations", "Java 与 Kotlin 的类型注解", "JetBrains",
        "github.com/JetBrains/java-annotations", prefix = "org.jetbrains:annotations:")
    project(platform, "Guava ListenableFuture", "异步任务结果通知", "Google 和 Guava 贡献者",
        "github.com/google/guava", prefix = "com.google.guava:listenablefuture:")
    project(platform, "JSpecify", "Java 空值类型注解", "JSpecify 贡献者",
        "github.com/jspecify/jspecify", prefix = "org.jspecify:jspecify:")

    val native = "原生组件"
    project(native, "xDL", "动态库加载与符号查找", "HexHacking Team",
        "github.com/hexhacking/xDL", "MIT", "xDL")
    project(native, "Zygisk API", "Zygisk 模块接口头文件", "John “topjohnwu” Wu",
        "github.com/topjohnwu/zygisk-module-sample", "0BSD", "zygisk-api")
    project(native, "LLVM libc++", "原生模块使用的 C++ 标准库", "LLVM Project 贡献者",
        "libcxx.llvm.org", "Apache-2.0 WITH LLVM-exception", "libc++")
    project("可选工具", "eCapture", "为 eBPF 旁路提供数据，需另行安装", "gojue 和 eCapture 贡献者",
        "github.com/gojue/ecapture")
}
