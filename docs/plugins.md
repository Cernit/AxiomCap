# AxiomCap 插件 API 1

[安装与使用](../README.md#插件) · [随应用提供的示例](../plugins) · [验收记录](validation.md#插件)

[远程分析](design/CORE-TOOLS.md#插件动作与标签)由手机另行授权。独立工具、编解码、详情分析和会话动作可以读取自己的设置。远程调用使用空白临时存储，无法读取本机持久存储，写入也不会保留。清单、启用状态或授权发生变化时，客户端需要重新获取动作引用。

## 可选示例

以下示例仅供插件开发和测试，不随应用分发。

- [被动安全检查](../examples/plugins/passive)演示只读检查。
- [Mock 响应](../examples/plugins/mock)替换服务器返回的 JSON，请求仍会发往服务器。需要在手机上直接返回测试响应时，使用内置的[本地 Mock](#本地应答)。
- [会话报告](../examples/plugins/session-report)演示如何按域名汇总请求并导出 Markdown 表格。

在仓库根目录运行 `./gradlew :app:examplePluginCatalog`，将 `app/build/generated/exampleAssets/examples/` 下需要的 `.axplugin` 文件复制到手机，从「工具 → 导入插件」安装。安装检查插件后，可从「工具箱 → 被动检查」查看结果。卸载后，已有检查结果仍可从会话记录列表打开。

## 一个可运行的插件

在电脑上准备两个 UTF-8 文件。将两个文件直接放进 ZIP 根目录，将后缀改为 `.axplugin`。在手机上点「工具 → 插件库」，从右上角「导入插件」打开文件，确认安装，核对权限后启用。列表会在匹配的 HTTP 记录上显示「慢请求」或「正常」。点标签筛选同类记录，点记录里的「插件分析」查看具体耗时。

`manifest.json`

```json
{
  "id": "dev.example.timing",
  "name": "接口耗时",
  "version": "1.0.0",
  "apiVersion": 1,
  "author": "Example",
  "description": "按耗时显示标签并检查 HTTP 状态。",
  "entry": "main.js",
  "scope": { "method": "GET" },
  "permissions": [],
  "settings": [
    { "id": "threshold", "type": "select", "title": "慢请求阈值（毫秒）", "options": ["200", "500", "1000"] }
  ],
  "contributes": {
    "annotations": [{ "id": "speed", "title": "耗时标签" }],
    "inspectors": [{ "id": "info", "title": "接口耗时" }]
  }
}
```

`main.js`

```js
axiom.registerAnnotation("speed", ctx => {
    if (!ctx.status) return null;
    const slow = ctx.duration >= Number(axiom.settings.get("threshold"));
    return {text: slow ? "慢请求" : "正常", color: slow ? "orange" : "green"};
});

axiom.registerInspector("info", ctx => ({
    sections: [{
        title: ctx.host,
        rows: [
            ["方法", ctx.method],
            ["状态码", ctx.status ? String(ctx.status) : "暂无"],
            ["耗时", ctx.duration + " ms"]
        ]
    }]
}));
```

## 包和生命周期

- 每个 AxiomCap 实例最多安装 16 个插件，按 `id` 区分。`id` 使用分点小写标识符，至少两段，每段以字母开头，允许数字、下划线和连字符。版本格式为 `1.0.0` 或 `1.0.0-beta.1`。`entry` 默认为 `main.js`。
- ZIP 文件和解压后总大小各不超过 256 KiB，最多 32 项，包含目录。只放入 `manifest.json`、`.js`、可选的 `settings.json`、`README.md`、`icon.png`。图标最多 256 × 256 像素和 32 KiB。文件名使用 ASCII 字母、数字、点、下划线和连字符，目录用 `/` 分隔，不含隐藏文件、重复路径、父目录、绝对路径、加密文件或符号链接。
- 包内模块使用相对**包根目录**的完整路径，例如 `const parse = require("lib/query.js")`，子模块通过 `module.exports` 或 `exports` 导出。模块缓存只在本次调用内有效。参见 [GraphQL 助手](../plugins/graphql)。
- 导入和安装时只校验文件、清单和语法。启用时加载入口，检查每个声明是否恰好注册一次。网络模拟在用户打开开关时先执行一次，仅生成待确认的参数。入口顶层只做注册、读取设置和加载包内模块，报文与存储在回调内访问。每次调用加载全新的 QuickJS 运行时，仅支持同步代码。自动检查的一次调用可以批量处理多条记录。不要把跨请求数据放在全局变量。
- 配置或修改范围后自动停用。相同 ID 的新包需要确认替换，上一份包可回退。替换与回退保留用户选择的范围，但不继承设置、私有数据或启用状态。卸载删除包及配置。导出直接复制原始 ZIP 字节，包含源码与包内默认值，请勿将密钥写进包。
- 在应用进程内执行，JS 堆上限 8 MiB，单次 JS 执行上限 150 ms。没有文件系统、定时器、网络客户端、Android 反射或外部模块加载接口。仅使用可信来源的代码，尤其是可以改写流量或保存数据的插件。

## 扩展点

`contributes` 每组为数组，每项有 `id` 和可选的 `title`。同组 ID 唯一，首位为英文字母，随后可用字母、数字、下划线和连字符，总长最多 48 个字符。一个包可声明 1 至 16 项。用 `axiom.register…(id, callback)` 注册。

| 分组 | 注册函数 | 调用与返回值 |
| --- | --- | --- |
| `inspectors` | `registerInspector` | 用户打开记录的「插件分析」时接收 `ctx`，返回面板或 `null` |
| `annotations` | `registerAnnotation` | 按需异步计算[列表标签](#列表标签)。接收 `ctx`，返回 `{text, color}` 或 `null`。文字最多 48 字，颜色可选 `blue`、`green`、`red`、`orange`、`gold`、`gray` |
| `decoders` | `registerDecoder` | 用户点解码操作后接收 `(text, ctx)`，返回字符串或 `{base64: "..."}` |
| `encoders` | `registerEncoder` | 同上，出现在编码页。两者可和内置步骤串联及撤销 |
| `tools` | `registerTool` | 独立工具，接收 `ctx.params` 所在的上下文对象，返回面板 |
| `analyzers` | `registerAnalyzer` | 需 `session.read`，接收含 `rows` 的上下文，返回面板 |
| `exporters` | `registerExporter` | 需 `session.read`，接收含 `rows` 的上下文，返回 UTF-8 文本。用户预览后选择保存位置。扩展项的 `extension` 可选 `txt`、`json`、`csv`、`md`、`xml` 或 `yaml` |
| `passive` | `registerPassive` | 需 `passive.run`。收到单条记录的只读视图，返回清单中的风险规则 ID 数组。本组最多一项 |
| `networkProfiles` | `registerNetworkProfile` | 需 `network.shape`。在启用时返回一组 HTTP 模拟参数，单独成包，最多一项 |
| `responders` | `registerResponder` | 需 `response.provide`。在请求转发前提供本地响应，本组最多一项 |
| `request` | `registerRequest` | 需 `request.write`，修改 `ctx.request`。本组最多一项 |
| `response` | `registerResponse` | 需 `response.write`，修改 `ctx.response`。本组最多一项 |

### 列表标签

已启用插件返回的标签自动参与筛选、统计和搜索，无需声明其他扩展点或申请会话读取权限。原有的记录范围和字段权限仍然生效。

- 用户可以点标签筛选、在「筛选记录 → 插件标签」多选，或按标签文字和插件名称搜索。「分析 → 分析工具 → 标签统计」按**插件 ID 和完整标签文字**分组。单条记录中同一插件返回的相同文字只算一次，颜色不影响分组，不同插件的同名标签各自统计。
- 建议用稳定的文字表示类别，把每次不同的耗时、订单号等细节留在详情面板。标签可能显示在列表、搜索结果和本机保存的筛选预设中，请避免包含敏感信息。
- 浏览时按可见行计算。筛选、搜索或统计需要时，核心批量处理当前会话中尚未浏览的已加载记录。内存结果按记录和标签插件版本失效。手机另行授权[远程标签分析](design/CORE-EXTENSIONS.md)后，网页和 MCP 也可触发扫描并读取标签。回调应避免依赖调用次数、执行顺序或写入存储。
- 返回 `null` 表示没有标签。回调失败时，已成功生成的标签仍可用。失败记录不计入「无插件标签」，按标签排除匹配项时也会跳过。标签不改变 HTTP 状态或用户的标记与备注。

### 记录与权限

`scope` 可包含 `app`（包名）、`host`（精确主机或 IP，无端口）、`method`（HTTP 方法）、`path`（以 `/` 开头的编码路径，不含查询串）。按原始请求匹配，多个条件需同时满足。清单给出初始值，用户可在设置中调整。此范围对详情、标签、会话摘要、自动检查、网络模拟、本地应答和实时改写生效。默认留空表示不限。本地应答要求非空主机，[网络模拟](#网络模拟)要求单个应用或精确主机，并会沿用当前单应用抓包目标。手动提交的编解码输入、独立工具表单与会话范围无关。

记录回调的 `ctx` 和会话分析、导出的 `ctx.rows[]` 都有摘要字段 `app`、`host`、`protocol`、`method`、`path`、`status`、`duration`（毫秒）、`size`、`at`（Unix 毫秒）、`partial`。`path` 去掉查询串。`status` 是原始上游状态，未取得响应时为 0。`rows` 取当前会话已加载、符合插件范围的全部记录摘要，包含连接记录，不套用界面筛选，不附加头部或正文。

详情、标签、被动检查、本地应答、请求和响应回调还可访问 `ctx.request` 和 `ctx.response`。没有对应报文时为 `null`。使用原始请求和上游响应，包含 `method` 或 `status`，分析视图还包含 `partial`。附加字段必须在 `permissions` 中声明。引擎按允许的字段构造输入，写权限不附赠读取权限。

| 权限 | 允许的操作 |
| --- | --- |
| `request.url.read` | 读取 `request.url`，含查询参数 |
| `request.headers.read`、`response.headers.read` | 读取对应 `headers`。头名小写，单值为字符串，多值为字符串数组。Cookie、Authorization 等常见敏感头和传输字段由引擎保留 |
| `request.body.read`、`response.body.read` | 读取对应 `body`。完整 UTF-8 文本可读，压缩响应尝试解压，二进制、压缩请求、不完整或超限正文为 `null`。详情分析另有完整原始字节的 `bodyBase64` |
| `request.write`、`response.write` | 在相应回调中改写方法或状态码。完整 URL、头部、文本正文的改写另需对应读取权限 |
| `passive.run` | 对符合范围的原始 HTTP 交换自动执行只读检查。URL、头部和正文仍由各自的权限控制 |
| `headers.metadata` | 读取 `message.metadata.present` 中非空敏感头的名称及 `message.metadata.cookies` 的属性布尔值。不会提供 Cookie 的名、值、路径或域 |
| `network.shape` | 为匹配的 HTTP 交换设置延迟、抖动、逐流限速和发送前中断。插件只读取自身设置 |
| `response.provide` | 直接生成本地响应，不向上游发送该 HTTP 请求 |
| `session.read` | 在会话分析和导出时查看匹配范围内的摘要列表 |
| `storage` | 使用 `axiom.storage`。插件私有数据可跨重启保留，只能在独立工具、会话分析和详情分析中写入 |
| `session.storage` | 在当前抓包会话中使用 `axiom.session`。实时改写可以写入，属于该会话的分析回调可以读取。停用、切换会话或停止抓包时清空 |

编解码操作只接收当前输入。第一个参数和 `ctx.text` 是 UTF-8 文本，无法解码时为 `null`，`ctx.base64` 始终提供原始字节的标准 Base64。单步输入输出各最多 256 KiB。会话文本导出上限也是 256 KiB。源码、参数、上下文与数据编码后的总 VM 输入及输出各有 1 MiB 上限。

### 被动检查

[被动安全检查示例](../examples/plugins/passive)实现了抓包时的自动检查。交互参考 [Burp 的实时被动任务](https://portswigger.net/burp/documentation/desktop/running-scans/live-tasks)。可对照 OWASP 的[查询字符串信息暴露](https://community.owasp.org/vulnerabilities/Information_exposure_through_query_strings_in_url)和[会话管理指南](https://cheatsheetseries.owasp.org/cheatsheets/Session_Management_Cheat_Sheet.html)核实 URL 与 Cookie 线索。

下面的清单片段声明一项只需要摘要信息的检查。规则和识别逻辑都随插件安装，卸载不改变引擎的网络行为。

```json
{
  "permissions": ["passive.run"],
  "contributes": {
    "passive": [{
      "id": "transport",
      "title": "检查传输协议",
      "issues": [{
        "id": "plain",
        "title": "明文 HTTP",
        "severity": "low",
        "confidence": "certain",
        "location": "request.url",
        "evidence": "原始请求地址使用 HTTP。",
        "advice": "核对环境，在生产服务使用 HTTPS。"
      }]
    }]
  }
}
```

```js
axiom.registerPassive("transport", ctx => ctx.scheme === "http" ? ["plain"] : []);
```

- `ctx.scheme` 从原始请求的 HTTP 地址提取。发出请求时可能尚无响应，后续到达的响应会触发更新。每次返回这条记录**当前完整的发现列表**。同一规则重复返回会去重。规则条数 1 至 32，标题、静态证据、建议分别不超过 64、200、240 个字符。
- `severity` 取 `high`、`medium`、`low`、`info`。`confidence` 取 `certain`、`firm`、`tentative`。`location` 取 `request.url`、`request.headers`、`request.body`、`response.headers` 或 `response.body`。引擎仅接受已声明的 ID，不允许把动态字段原值拼进证据、通知或标签。单条记录合并各插件的发现，按级别保留前 24 项。
- `headers.metadata` 独立授权。每侧最多提供 64 组有效 Set-Cookie 属性，字段为 `secure`、`httpOnly`、`sameSite`、`sameSiteNone`。常见敏感头的原值仍由宿主保管。正文与 URL 可能含敏感信息，启用前请核对作用范围。
- 检查线程与实时修改、手动工具分开。最多排队 512 个任务，按记录 ID 合并阶段更新，合并相同会话和插件集合的一批记录，每批最多 12 条，按约 128 KiB 的记录成本分批，压缩正文在受限解压后按实际大小再分组，大记录单独执行。网络路径无需等待检查完成。载入较多插件、超时或超过队列时，界面会标明未完成。抓包时最多额外保留 8 MiB 已移出列表的待检查记录，完成后将结果写回对应的本机会话。
- 自动检查仅用于新抓到的 HTTP 交换，包括旁路已还原的明文。日常防护、加载存档、导入和独立重放不会触发。手动重查只处理会话已加载、符合范围的原始记录。停用插件会停止新任务并丢弃未发布的结果，已记录的发现仍可查看。

### 网络模拟

[弱网模拟](../plugins/weak-network)通过插件设置定义五个预设和自定义场景。下面的清单片段和入口代码可为一个测试主机增加请求延迟和下行限速。

```json
{
  "scope": {"host":"api.example.test"},
  "permissions": ["network.shape"],
  "settings": [{"id":"delay","type":"integer","title":"请求延迟（ms）","max":30000,"default":400}],
  "contributes": {"networkProfiles":[{"id":"slow","title":"模拟慢网"}]}
}
```

```js
axiom.registerNetworkProfile("slow", () => ({
    delayMs: axiom.settings.get("delay"),
    jitterMs: 100,
    downKiB: 128
}));
```

- 每个网络模拟包只声明 `network.shape` 和一个 `networkProfiles` 扩展，一次最多启用一个包。打开开关时，宿主调用一次无参数回调。插件仅读取自身设置，不接收请求、响应、会话或存储。宿主校验并预览实际参数和范围，用户确认后使用同一份结果。请求到达时无需执行 JS。
- 回调返回一个对象。所有字段可省略，缺省为 0。仅接受下表字段和范围内的整数，至少一项模拟条件非零。抖动按每次请求独立随机计算，等待时长最低为 0。仅在命中中断时追加额外等待。

| 字段 | 范围 | 含义 |
| --- | --- | --- |
| `delayMs` | 0–30000 | 请求等待毫秒数 |
| `jitterMs` | 0–10000 | 等待毫秒数的随机增减上限 |
| `upKiB`、`downKiB` | 0–65536 | 每条流的上行、下行 KiB/s，0 表示不限 |
| `dropPercent` | 0–100 | 上游发送前中断的概率百分比 |
| `stallMs` | 0–60000 | 中断前额外等待毫秒数，仅在 `dropPercent` 大于 0 时可非零 |

- 作用范围由宿主管理。单应用抓包时，插件范围的应用留空会沿用目标应用，填写时必须与目标一致。多选、排除或全部应用抓包时，至少指定一个范围内的应用包名或精确主机。更改抓包范围会使原授权失效。支持原始方法及编码路径。仅本地 VPN、Root 透明代理已解析的 HTTP 请求生效，跳过升级连接、透传、旁路、日常防护和独立重放。
- 阻断优先。延迟和中断在本地应答、断点、改写与上游转发前执行。上行限速作用于发往上游的请求正文，下行限速作用于交付客户端的响应正文，包括本地应答。客户端可能重试。
- 在抓包期间启用或关闭只影响后续请求。提前启用时授权绑定下一次相同方式和目标的抓包。停止抓包、切换方式或目标、重启应用会解除授权，保留设置与范围。模拟结果随记录保存，卸载插件不影响历史展示。

### 本地应答

[本地 Mock 示例](../plugins/local-mock) 在插件内实现固定返回、顺序、循环、查询参数匹配以及模板校验。宿主根据已授权范围选择首个应答插件，为每次匹配分配从 1 开始的会话内 `ctx.sequence`。序号按匹配顺序分配，弱网中断和取消也占用序号。

```json
{
  "scope": {"host": "api.example.test", "method": "GET", "path": "/items"},
  "permissions": ["response.provide"],
  "contributes": {"responders": [{"id": "example", "title": "本地返回测试数据"}]}
}
```

```js
axiom.registerResponder("example", ctx => ({
  status: 200,
  headers: {"Content-Type": "application/json", "Cache-Control": "no-store"},
  body: JSON.stringify({attempt: ctx.sequence}),
  delayMs: 200
}));
```

- 支持 200 至 599 的状态码，暂不支持 206。204、205、304 必须没有正文，HEAD 不交付正文。最多 64 个单值响应头，禁止传输控制头和保留的敏感头。正文为 UTF-8 文本，最多 64 KiB。延迟 0 至 30000 毫秒，由宿主在 JS 返回后执行。
- 精确匹配原始请求的应用、主机、方法、编码路径。空路径覆盖主机所有接口。阻断先执行。本地应答命中后不进入请求或响应断点、改写、上游转发或备用插件。插件繁忙、返回格式不合法或执行失败会返回本地错误，客户端取消则结束交付。清单授权只对可控代理中的可解析 HTTP 生效。
- 选「从记录填入设置」后用户需明确确认。设置中的 `sample` 可填 `response.status`、`response.body` 或 `response.headers`，只支持文本字段。正文需为完整可读文本且不超过 4 KiB。头部只复制 Content-Type，另设 Cache-Control 为 no-store。匹配路径移除查询串。导出的插件包不含个人设置。

### 实时改写

仅在本地 VPN 或 Root 透明代理的可控调试抓包中执行。阻断、同阶段手动断点优先，快速改包、按规则改写、脚本和插件共用[扩展中心](../README.md#扩展中心)的改写顺序。请求和响应独立排序，各选第一个已启用的命中项。无修改、跳过、失败或超时都不会改跑下一项。流式、大于 64 KiB 的正文及协议升级遵守[脚本限制](../README.md#javascript-脚本)。日常防护、eBPF 旁路和独立重放不执行实时改写。

```js
axiom.registerRequest("page", ctx => {
    ctx.request.url = ctx.request.url.replace("page=1", "page=2");
    axiom.session.set("requests", (axiom.session.get("requests") || 0) + 1);
});
```

上面需要在 `contributes.request` 声明 `{"id":"page"}`，并授予 `request.write`、`request.url.read` 和 `session.storage`。只能改写同协议、主机和端口下的目标。改头部使用 `ctx.response.headers["x-debug"] = "demo"`，删除单个头用 `delete`，不要删除整个 `headers`。不可写入未授权字段、受保护的头部或为 `null` 的正文。Go 会重新检查结果。响应改写发生在收到上游响应之后，原请求仍会发送。参见 [可选示例 Mock 响应](../examples/plugins/mock)。

### 设置、输入和持久化

`settings` 可以写在清单中，也可单独放在根目录 `settings.json`，二选一。独立工具、分析、导出扩展项可另带 `fields` 数组。两种表单共用格式。

```json
[
  {"id":"visible","title":"显示变量","type":"boolean","default":true},
  {"id":"count","title":"数量","type":"integer","max":100,"default":10},
  {"id":"field","title":"字段名","type":"text","default":"code"},
  {"id":"content","title":"输入","type":"multiline"},
  {"id":"mode","title":"模式","type":"select","options":["完整","简要"]}
]
```

字段可用 `"visibleWhen":{"field":"mode","values":["完整"]}` 限定显示条件。只能引用表单中前置、无条件的下拉列表和已声明选项。隐藏时保留用户设置，插件应自行按模式读取。

每组最多 16 项。文本每项最多 4 KiB，下拉列表 1 至 16 项。`integer` 须声明 1 至 2147483647 的 `max`，值为 0 至 `max` 的整数，回调中为 JS 数字。省略 `default` 时分别采用 `false`、0、空字符串或首个选项。设置通过 `axiom.settings.get("field")` 获取，本次表单通过 `ctx.params.content` 获取。带输入的工具在用户点「运行」后执行，没有输入的工具在打开时执行。

`axiom.storage` 和 `axiom.session` 均提供 `get(key)`、`set(key, value)` 和 `remove(key)`。键为 1 至 64 个 JS 字符，值应能用 JSON 表示。每个存储区上限 128 项、16 KiB。仅在结果校验成功且插件仍有效时提交写入。并发写入冲突时放弃过期的结果。避免保存敏感信息，用户可从插件详情清除私有数据。

### 原生面板

```js
return {
    sections: [
        {title: "状态", badge: "已解析", text: "找到 2 项"},
        {title: "提示", warning: "正文不完整"},
        {title: "字段", rows: [["名称", "值"], ["page", "2"]]},
        {title: "变量", json: {page: 2, limit: 10}},
        {title: "查询", code: "query Items { items }", collapsed: true}
    ]
};
```

宿主负责折叠、复制、表格翻页、JSON 层级浏览和文本渲染。`sections` 必须是数组，最多 32 节。表格合计最多 500 行，每行包含 1 至 8 个字符串单元格。每个单元格或提示最多 4 KiB，单节正文最多 16 KiB，标题与标签各最多 256 字节。`code` 和 `json` 选一种。整个面板返回值上限 128 KiB，跨边界 JSON 嵌套最多 32 层。没有匹配内容时可返回 `null`。

## 签名订阅源

用户可在插件库添加最多 8 个来源。每个来源需要 HTTPS 目录文件地址和从可信渠道获得的 Base64 Ed25519 原始公钥（32 字节）。只在添加、手动刷新或点下载时访问网络。地址不能含身份信息、查询串或片段。不跟随重定向。目录缓存留在本机，移除订阅不卸载已安装插件。

目录文件是最多 128 KiB 的 UTF-8 JSON。`index` 是下述索引原始 UTF-8 字节的标准 Base64，`signature` 是对这些原始字节计算的 Ed25519 签名的标准 Base64。外层只有这两个字段。下方的摘要是格式占位值。

```json
{
  "name": "Example",
  "revision": 1,
  "packages": [{
    "id": "dev.example.timing",
    "name": "接口耗时",
    "version": "1.0.0",
    "description": "检查 HTTP 响应时间",
    "file": "packages/timing.axplugin",
    "sha256": "0000000000000000000000000000000000000000000000000000000000000000"
  }]
}
```

索引最多 64 个包，`revision` 为递增正整数，内容改变时必须增加。`file` 为同一目录下的相对路径。验证签名后再解析目录，下载时核对包的 SHA-256、ID、名称和版本。校验成功仍需用户确认安装和授权。目录签名证明索引和包与指定公钥匹配，插件行为仍需用户自行判断。本地导入的包不要求签名。
